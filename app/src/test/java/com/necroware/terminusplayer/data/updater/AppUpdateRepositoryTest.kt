package com.necroware.terminusplayer.data.updater

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.necroware.terminusplayer.data.prefs.UserPreferencesRepository
import com.squareup.moshi.Moshi
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class AppUpdateRepositoryTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val moshi = Moshi.Builder().build()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private lateinit var mockContext: Context
    private lateinit var prefsRepository: UserPreferencesRepository
    private lateinit var checksumVerifier: Sha256ChecksumVerifier
    private lateinit var packageVerifier: ApkPackageVerifier
    private lateinit var signatureVerifier: ManifestSignatureVerifier

    private var mockResponseHandler: ((String) -> Response)? = null

    private val okHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .addInterceptor { chain ->
                val url = chain.request().url.toString()
                mockResponseHandler?.invoke(url) ?: Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(404)
                    .message("Not Found")
                    .body("{}".toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
    }

    @Before
    fun setUp() {
        val testStore = PreferenceDataStoreFactory.create(scope = scope) {
            tempFolder.newFolder().resolve("test_prefs.preferences_pb")
        }
        prefsRepository = UserPreferencesRepository(testStore)

        val cacheDir = tempFolder.newFolder("cache")
        mockContext = mockk(relaxed = true) {
            every { this@mockk.cacheDir } returns cacheDir
            every { packageName } returns "com.necroware.terminusplayer"
        }

        checksumVerifier = mockk()
        packageVerifier = mockk()
        signatureVerifier = mockk {
            every { verifyManifest(any()) } returns SignatureVerificationResult.Valid
        }
    }

    private fun createRepository(
        currentVersionCode: Int = 10,
        currentVersionName: String = "1.0.0"
    ): DefaultAppUpdateRepository {
        return DefaultAppUpdateRepository(
            context = mockContext,
            okHttpClient = okHttpClient,
            moshi = moshi,
            preferencesRepository = prefsRepository,
            checksumVerifier = checksumVerifier,
            packageVerifier = packageVerifier,
            signatureVerifier = signatureVerifier,
            currentVersionCode = currentVersionCode,
            currentVersionName = currentVersionName
        )
    }

    @Test
    fun checkForUpdate_whenUnconfigured_reportsErrorWithoutNetworkCall() = runBlocking {
        prefsRepository.setUpdateManifestUrl("")
        val repo = createRepository()
        val result = repo.checkForUpdate(manifestUrl = null)

        assertTrue(result is UpdateState.Error)
        val err = result as UpdateState.Error
        assertTrue(err.message.contains("NOT CONFIGURED"))
        assertFalse(err.canRetry)
    }

    @Test
    fun checkForUpdate_whenServerReturns404_reportsNotFound() = runBlocking {
        mockResponseHandler = { url ->
            Response.Builder()
                .request(okhttp3.Request.Builder().url(url).build())
                .protocol(Protocol.HTTP_1_1)
                .code(404)
                .message("Not Found")
                .body("".toResponseBody("text/plain".toMediaType()))
                .build()
        }

        val repo = createRepository()
        val result = repo.checkForUpdate(manifestUrl = "https://example.com/latest.json")

        assertTrue(result is UpdateState.Error)
        val err = result as UpdateState.Error
        assertTrue(err.message.contains("404"))
        assertTrue(err.canRetry)
    }

    @Test
    fun checkForUpdate_whenNewerVersionAvailable_emitsUpdateAvailable() = runBlocking {
        val manifestJson = """
            {
              "versionCode": 20,
              "versionName": "2.0.0",
              "apkUrl": "https://example.com/app.apk",
              "sha256": "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
              "mandatory": true,
              "changelog": "Major overhaul"
            }
        """.trimIndent()

        mockResponseHandler = { url ->
            Response.Builder()
                .request(okhttp3.Request.Builder().url(url).build())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(manifestJson.toResponseBody("application/json".toMediaType()))
                .build()
        }

        val repo = createRepository(currentVersionCode = 10, currentVersionName = "1.0.0")
        val result = repo.checkForUpdate(manifestUrl = "https://example.com/latest.json")

        assertTrue(result is UpdateState.UpdateAvailable)
        val available = result as UpdateState.UpdateAvailable
        assertEquals(20, available.manifest.versionCode)
        assertEquals("2.0.0", available.manifest.versionName)
        assertTrue(available.isMandatory)
    }

    @Test
    fun checkForUpdate_whenEqualOrOlderVersion_emitsUpToDate() = runBlocking {
        val manifestJson = """
            {
              "versionCode": 10,
              "versionName": "1.0.0",
              "apkUrl": "https://example.com/app.apk",
              "sha256": "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
            }
        """.trimIndent()

        mockResponseHandler = { url ->
            Response.Builder()
                .request(okhttp3.Request.Builder().url(url).build())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(manifestJson.toResponseBody("application/json".toMediaType()))
                .build()
        }

        val repo = createRepository(currentVersionCode = 10, currentVersionName = "1.0.0")
        val result = repo.checkForUpdate(manifestUrl = "https://example.com/latest.json")

        assertTrue(result is UpdateState.UpToDate)
        val upToDate = result as UpdateState.UpToDate
        assertEquals(10, upToDate.installedVersionCode)
        assertEquals("1.0.0", upToDate.installedVersionName)
    }

    @Test
    fun startDownload_whenCachedValidFileExists_reusesWithoutDownloading() = runBlocking {
        val repo = createRepository(currentVersionCode = 5)
        val updatesDir = File(mockContext.cacheDir, "updates").apply { mkdirs() }
        val cachedApk = updatesDir.resolve("terminus-v6.apk")
        cachedApk.writeBytes("already_downloaded_apk".toByteArray(Charsets.UTF_8))

        val manifest = UpdateManifest(
            versionCode = 6,
            versionName = "0.6.0",
            apkUrl = "https://example.com/app.apk",
            sha256 = "a".repeat(64)
        )

        coEvery { checksumVerifier.verify(cachedApk, manifest.sha256) } returns true
        coEvery { packageVerifier.verifyPackage(cachedApk, 6) } returns PackageVerificationResult.Valid

        val result = repo.startDownload(manifest)
        assertTrue(result.isSuccess)
        assertEquals(cachedApk, result.getOrNull())
        assertTrue(repo.updateState.value is UpdateState.ReadyToInstall)
    }

    @Test
    fun startDownload_streamDownloadAndVerificationsPass() = runBlocking {
        val repo = createRepository(currentVersionCode = 5)
        val manifest = UpdateManifest(
            versionCode = 7,
            versionName = "0.7.0",
            apkUrl = "https://example.com/release-7.apk",
            sha256 = "b".repeat(64)
        )

        val apkBytes = ByteArray(100_000) { (it % 256).toByte() }
        mockResponseHandler = { url ->
            Response.Builder()
                .request(okhttp3.Request.Builder().url(url).build())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(apkBytes.toResponseBody("application/vnd.android.package-archive".toMediaType()))
                .build()
        }

        coEvery { checksumVerifier.verify(any(), manifest.sha256) } returns true
        coEvery { packageVerifier.verifyPackage(any(), 7) } returns PackageVerificationResult.Valid

        val result = repo.startDownload(manifest)
        assertTrue(result.isSuccess)
        val downloaded = result.getOrNull()
        assertNotNull(downloaded)
        assertTrue(downloaded!!.exists())
        assertEquals("terminus-v7.apk", downloaded.name)
        assertTrue(repo.updateState.value is UpdateState.ReadyToInstall)
    }

    @Test
    fun startDownload_checksumMismatch_deletesApkAndReportsError() = runBlocking {
        val repo = createRepository(currentVersionCode = 5)
        val manifest = UpdateManifest(
            versionCode = 8,
            versionName = "0.8.0",
            apkUrl = "https://example.com/release-8.apk",
            sha256 = "c".repeat(64)
        )

        mockResponseHandler = { url ->
            Response.Builder()
                .request(okhttp3.Request.Builder().url(url).build())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body("corrupted".toResponseBody("application/vnd.android.package-archive".toMediaType()))
                .build()
        }

        coEvery { checksumVerifier.verify(any(), manifest.sha256) } returns false

        val result = repo.startDownload(manifest)
        assertTrue(result.isFailure)
        assertTrue(repo.updateState.value is UpdateState.Error)
        val err = repo.updateState.value as UpdateState.Error
        assertTrue(err.message.contains("SHA-256 does not match"))

        // Confirm damaged file was deleted
        val apkFile = File(mockContext.cacheDir, "updates/terminus-v8.apk")
        assertFalse(apkFile.exists())
    }

    @Test
    fun clearDownloadedApks_onlyRemovesUpdaterFiles() = runBlocking {
        val repo = createRepository()
        val updatesDir = File(mockContext.cacheDir, "updates").apply { mkdirs() }

        val updaterApk = updatesDir.resolve("terminus-v9.apk").apply { writeText("apk") }
        val updaterTmp = updatesDir.resolve("terminus-update-9.tmp").apply { writeText("tmp") }
        val unrelatedFile = updatesDir.resolve("custom_notes.txt").apply { writeText("notes") }

        repo.clearDownloadedApks()

        assertFalse(updaterApk.exists())
        assertFalse(updaterTmp.exists())
        assertTrue(unrelatedFile.exists())
    }
}
