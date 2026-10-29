package com.necroware.terminusplayer.data.updater

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.necroware.terminusplayer.BuildConfig
import com.necroware.terminusplayer.data.prefs.UserPreferencesRepository
import com.necroware.terminusplayer.data.provider.buildSubsonicToken
import com.necroware.terminusplayer.data.provider.newSubsonicSalt
import com.squareup.moshi.Moshi
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.time.Duration
import javax.inject.Inject
import javax.inject.Singleton

interface AppUpdateRepository {
    val updateState: StateFlow<UpdateState>

    suspend fun checkForUpdate(
        manifestUrl: String? = null,
        force: Boolean = false
    ): UpdateState

    suspend fun startDownload(manifest: UpdateManifest): Result<File>

    fun cancelDownload()

    fun dismissUpdate()

    suspend fun clearDownloadedApks()

    fun getVerifiedApkForVersion(versionCode: Int): File?

    fun canRequestPackageInstalls(): Boolean

    fun createInstallIntent(apkFile: File): Intent

    fun createUnknownAppSourcesIntent(): Intent
}

@Singleton
class DefaultAppUpdateRepository(
    private val context: Context,
    private val okHttpClient: OkHttpClient,
    moshi: Moshi,
    private val preferencesRepository: UserPreferencesRepository,
    private val checksumVerifier: Sha256ChecksumVerifier,
    private val packageVerifier: ApkPackageVerifier,
    private val signatureVerifier: ManifestSignatureVerifier,
    private val currentVersionCode: Int = BuildConfig.VERSION_CODE,
    private val currentVersionName: String = BuildConfig.VERSION_NAME
) : AppUpdateRepository {

    @Inject
    constructor(
        @ApplicationContext context: Context,
        okHttpClient: OkHttpClient,
        moshi: Moshi,
        preferencesRepository: UserPreferencesRepository,
        checksumVerifier: Sha256ChecksumVerifier,
        packageVerifier: ApkPackageVerifier,
        signatureVerifier: ManifestSignatureVerifier
    ) : this(
        context = context,
        okHttpClient = okHttpClient,
        moshi = moshi,
        preferencesRepository = preferencesRepository,
        checksumVerifier = checksumVerifier,
        packageVerifier = packageVerifier,
        signatureVerifier = signatureVerifier,
        currentVersionCode = BuildConfig.VERSION_CODE,
        currentVersionName = BuildConfig.VERSION_NAME
    )

    private val manifestAdapter = moshi.adapter(UpdateManifest::class.java)
    private val checkMutex = Mutex()
    private val downloadMutex = Mutex()
    private var downloadJob: Job? = null

    private val _updateState = MutableStateFlow<UpdateState>(UpdateState.Idle)
    override val updateState: StateFlow<UpdateState> = _updateState.asStateFlow()

    private val updatesDirectory: File
        get() = File(context.cacheDir, "updates").apply { if (!exists()) mkdirs() }

    override suspend fun checkForUpdate(
        manifestUrl: String?,
        force: Boolean
    ): UpdateState = withContext(Dispatchers.IO) {
        val currentState = _updateState.value
        if (!force && currentState is UpdateState.Checking) {
            return@withContext currentState
        }

        checkMutex.withLock {
            val effectiveUrl = manifestUrl?.trim()?.ifBlank { null }
                ?: preferencesRepository.preferences.first().updateManifestUrl.trim().ifBlank { null }

            if (effectiveUrl == null) {
                val err = UpdateState.Error(
                    message = "UPDATE SERVER NOT CONFIGURED // Set manifest URL in Settings to check for updates",
                    canRetry = false
                )
                _updateState.value = err
                return@withContext err
            }

            _updateState.value = UpdateState.Checking

            try {
                val prefs = preferencesRepository.preferences.first()
                val username = prefs.username.trim()
                val password = prefs.password.trim()

                val requestBuilder = Request.Builder()
                    .url(effectiveUrl)
                    .header("User-Agent", "Terminus/$currentVersionName (Android)")

                if (username.isNotEmpty() && password.isNotEmpty()) {
                    requestBuilder.header("Authorization", Credentials.basic(username, password))
                    val salt = newSubsonicSalt()
                    val token = buildSubsonicToken(password, salt)
                    requestBuilder.header("X-Subsonic-User", username)
                    requestBuilder.header("X-Subsonic-Token", token)
                    requestBuilder.header("X-Subsonic-Salt", salt)
                }

                val request = requestBuilder.build()

                // Client with reasonable timeout for fetching manifest JSON
                val client = okHttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(15))
                    .readTimeout(Duration.ofSeconds(15))
                    .build()

                val response = client.newCall(request).execute()
                if (!response.isSuccessful) {
                    val code = response.code
                    response.close()
                    val message = when (code) {
                        401, 403 -> if (username.isBlank() || password.isBlank()) {
                            "AUTHENTICATION REQUIRED // Log in with your Navidrome account in Settings -> SERVER & SYNC to access updates"
                        } else {
                            "AUTHENTICATION REJECTED // Update server rejected credentials for user '$username'"
                        }
                        404 -> "Update manifest not found on server (HTTP 404)"
                        502, 503, 504 -> "Update server currently unreachable (HTTP $code)"
                        else -> "Update check failed with HTTP $code"
                    }
                    val err = UpdateState.Error(message = message, canRetry = true)
                    _updateState.value = err
                    return@withContext err
                }

                val bodyStr = response.body?.string()
                if (bodyStr.isNullOrBlank()) {
                    val err = UpdateState.Error("Server returned an empty update manifest", canRetry = true)
                    _updateState.value = err
                    return@withContext err
                }

                val manifest = runCatching { manifestAdapter.fromJson(bodyStr) }.getOrNull()
                if (manifest == null) {
                    val err = UpdateState.Error("Malformed update manifest JSON", canRetry = false)
                    _updateState.value = err
                    return@withContext err
                }

                when (val validation = manifest.validate()) {
                    is ManifestValidationResult.Invalid -> {
                        val err = UpdateState.Error("Invalid manifest: ${validation.reason}", canRetry = false)
                        _updateState.value = err
                        return@withContext err
                    }
                    ManifestValidationResult.Valid -> Unit
                }

                when (val sigResult = signatureVerifier.verifyManifest(manifest)) {
                    is SignatureVerificationResult.Invalid -> {
                        val err = UpdateState.Error("Security verification failed: ${sigResult.reason}", canRetry = false)
                        _updateState.value = err
                        return@withContext err
                    }
                    SignatureVerificationResult.Valid,
                    SignatureVerificationResult.SkippedUnsigned -> Unit
                }

                preferencesRepository.setLastUpdateCheckTimestamp(System.currentTimeMillis())

                val resultState = if (manifest.isNewerThan(currentVersionCode)) {
                    UpdateState.UpdateAvailable(manifest = manifest, isMandatory = manifest.mandatory)
                } else {
                    UpdateState.UpToDate(
                        installedVersionCode = currentVersionCode,
                        installedVersionName = currentVersionName
                    )
                }

                _updateState.value = resultState
                resultState
            } catch (e: CancellationException) {
                _updateState.value = UpdateState.Idle
                throw e
            } catch (e: IOException) {
                val err = UpdateState.Error(
                    message = "Network error: ${e.message ?: "Could not connect to update server"}",
                    canRetry = true,
                    cause = e
                )
                _updateState.value = err
                err
            } catch (e: Exception) {
                val err = UpdateState.Error(
                    message = "Update check failed: ${e.message ?: "Unknown error"}",
                    canRetry = false,
                    cause = e
                )
                _updateState.value = err
                err
            }
        }
    }

    override suspend fun startDownload(manifest: UpdateManifest): Result<File> = withContext(Dispatchers.IO) {
        val destFile = updatesDirectory.resolve("terminus-v${manifest.versionCode}.apk")
        val tmpFile = updatesDirectory.resolve("terminus-update-${manifest.versionCode}.tmp")

        // 1. Check if verified copy is already cached
        if (destFile.exists() && destFile.isFile && destFile.length() > 0) {
            val isChecksumValid = checksumVerifier.verify(destFile, manifest.sha256)
            if (isChecksumValid) {
                val pkgResult = packageVerifier.verifyPackage(destFile, manifest.versionCode)
                if (pkgResult is PackageVerificationResult.Valid) {
                    _updateState.value = UpdateState.ReadyToInstall(apkFile = destFile, manifest = manifest)
                    return@withContext Result.success(destFile)
                }
            }
            // Invalid cached file; delete it safely
            destFile.delete()
        }

        downloadMutex.withLock {
            try {
                if (tmpFile.exists()) tmpFile.delete()

                val prefs = preferencesRepository.preferences.first()
                val username = prefs.username.trim()
                val password = prefs.password.trim()

                val requestBuilder = Request.Builder()
                    .url(manifest.apkUrl)
                    .header("User-Agent", "Terminus/$currentVersionName (Android)")

                if (username.isNotEmpty() && password.isNotEmpty()) {
                    requestBuilder.header("Authorization", Credentials.basic(username, password))
                    val salt = newSubsonicSalt()
                    val token = buildSubsonicToken(password, salt)
                    requestBuilder.header("X-Subsonic-User", username)
                    requestBuilder.header("X-Subsonic-Token", token)
                    requestBuilder.header("X-Subsonic-Salt", salt)
                }

                val request = requestBuilder.build()

                _updateState.value = UpdateState.Downloading(
                    bytesRead = 0L,
                    totalBytes = null,
                    progressFraction = null
                )

                val response = okHttpClient.newCall(request).execute()
                if (!response.isSuccessful) {
                    val code = response.code
                    response.close()
                    val errorMessage = if (code == 401 || code == 403) {
                        if (username.isBlank() || password.isBlank()) {
                            "AUTHENTICATION REQUIRED // Only logged-in accounts can download updates"
                        } else {
                            "AUTHENTICATION FAILED // Update server rejected credentials for '$username'"
                        }
                    } else {
                        "APK download failed (HTTP $code)"
                    }
                    val err = UpdateState.Error(errorMessage, canRetry = true)
                    _updateState.value = err
                    return@withContext Result.failure(IOException(err.message))
                }

                val body = response.body ?: throw IOException("Empty response body from server")
                val totalBytes = body.contentLength().takeIf { it >= 0L }

                body.byteStream().use { input ->
                    FileOutputStream(tmpFile).use { output ->
                        val buffer = ByteArray(DOWNLOAD_BUFFER_SIZE)
                        var bytesTransferred = 0L
                        var lastReportedTime = System.currentTimeMillis()

                        var read = input.read(buffer)
                        while (read != -1) {
                            output.write(buffer, 0, read)
                            bytesTransferred += read

                            val now = System.currentTimeMillis()
                            if (now - lastReportedTime >= PROGRESS_REPORT_INTERVAL_MS || bytesTransferred == totalBytes) {
                                lastReportedTime = now
                                val fraction = totalBytes?.let { if (it > 0) bytesTransferred.toFloat() / it else null }
                                _updateState.value = UpdateState.Downloading(
                                    bytesRead = bytesTransferred,
                                    totalBytes = totalBytes,
                                    progressFraction = fraction
                                )
                            }
                            read = input.read(buffer)
                        }
                        output.flush()
                    }
                }

                // Download completed, transition to verifying
                _updateState.value = UpdateState.Verifying

                // Rename temp to target APK
                if (destFile.exists()) destFile.delete()
                if (!tmpFile.renameTo(destFile)) {
                    throw IOException("Could not commit downloaded APK file to cache")
                }

                // Verify SHA-256
                val checksumMatch = checksumVerifier.verify(destFile, manifest.sha256)
                if (!checksumMatch) {
                    destFile.delete()
                    val err = UpdateState.Error(
                        message = "Integrity check failed: APK SHA-256 does not match release manifest",
                        canRetry = true
                    )
                    _updateState.value = err
                    return@withContext Result.failure(SecurityException(err.message))
                }

                // Verify Package and Signatures
                val packageCheck = packageVerifier.verifyPackage(destFile, manifest.versionCode)
                if (packageCheck is PackageVerificationResult.Invalid) {
                    destFile.delete()
                    val err = UpdateState.Error(
                        message = "Package security check failed: ${packageCheck.reason}",
                        canRetry = false
                    )
                    _updateState.value = err
                    return@withContext Result.failure(SecurityException(err.message))
                }

                // Safe cleanup: clean older updater-owned APKs (preserving destFile)
                cleanupOlderApks(preserveVersionCode = manifest.versionCode)

                _updateState.value = UpdateState.ReadyToInstall(apkFile = destFile, manifest = manifest)
                Result.success(destFile)
            } catch (e: CancellationException) {
                runCatching { tmpFile.delete() }
                _updateState.value = UpdateState.UpdateAvailable(manifest, manifest.mandatory)
                throw e
            } catch (e: Exception) {
                runCatching { tmpFile.delete() }
                val err = UpdateState.Error(
                    message = "Download error: ${e.message ?: "Failed to download update"}",
                    canRetry = true,
                    cause = e
                )
                _updateState.value = err
                Result.failure(e)
            }
        }
    }

    override fun cancelDownload() {
        downloadJob?.cancel()
        val current = _updateState.value
        if (current is UpdateState.Downloading) {
            _updateState.value = UpdateState.Idle
        }
    }

    override fun dismissUpdate() {
        _updateState.value = UpdateState.Idle
    }

    override suspend fun clearDownloadedApks() = withContext(Dispatchers.IO) {
        // Only clean up updater-owned temporary and release files
        updatesDirectory.listFiles()?.forEach { file ->
            if (file.name.startsWith("terminus-update-") || file.name.endsWith(".tmp") ||
                (file.name.startsWith("terminus-v") && file.name.endsWith(".apk"))
            ) {
                file.delete()
            }
        }
        if (_updateState.value is UpdateState.ReadyToInstall) {
            _updateState.value = UpdateState.Idle
        }
    }

    override fun getVerifiedApkForVersion(versionCode: Int): File? {
        val file = updatesDirectory.resolve("terminus-v$versionCode.apk")
        return if (file.exists() && file.isFile && file.length() > 0) file else null
    }

    override fun canRequestPackageInstalls(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else {
            true
        }
    }

    override fun createInstallIntent(apkFile: File): Intent {
        val apkUri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile
        )
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(apkUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    override fun createUnknownAppSourcesIntent(): Intent {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                data = Uri.parse("package:${context.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        } else {
            Intent(Settings.ACTION_SECURITY_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
    }

    private fun cleanupOlderApks(preserveVersionCode: Int) {
        updatesDirectory.listFiles()?.forEach { file ->
            if (file.name.startsWith("terminus-v") && file.name.endsWith(".apk")) {
                if (file.name != "terminus-v$preserveVersionCode.apk") {
                    file.delete()
                }
            } else if (file.name.endsWith(".tmp")) {
                file.delete()
            }
        }
    }

    companion object {
        private const val DOWNLOAD_BUFFER_SIZE = 8192
        private const val PROGRESS_REPORT_INTERVAL_MS = 100L
    }
}
