package com.necroware.terminusplayer.data.updater

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

sealed interface PackageVerificationResult {
    data object Valid : PackageVerificationResult
    data class Invalid(val reason: String) : PackageVerificationResult
}

interface ApkPackageVerifier {
    suspend fun verifyPackage(apkFile: File, expectedVersionCode: Int): PackageVerificationResult
}

@Singleton
class DefaultApkPackageVerifier @Inject constructor(
    @ApplicationContext private val context: Context
) : ApkPackageVerifier {

    override suspend fun verifyPackage(
        apkFile: File,
        expectedVersionCode: Int
    ): PackageVerificationResult = withContext(Dispatchers.IO) {
        if (!apkFile.exists() || !apkFile.isFile || apkFile.length() == 0L) {
            return@withContext PackageVerificationResult.Invalid("APK file does not exist or is empty")
        }

        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            @Suppress("DEPRECATION")
            PackageManager.GET_SIGNATURES
        }

        val archiveInfo = runCatching {
            pm.getPackageArchiveInfo(apkFile.absolutePath, flags)
        }.getOrNull() ?: return@withContext PackageVerificationResult.Invalid(
            "File is not a valid Android application archive"
        )

        // 1. Validate application package name
        val expectedPackageName = context.packageName
        if (archiveInfo.packageName != expectedPackageName) {
            return@withContext PackageVerificationResult.Invalid(
                "Package mismatch: expected $expectedPackageName, but APK is for ${archiveInfo.packageName}"
            )
        }

        // 2. Validate versionCode matches the manifest specification
        val archiveVersionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            archiveInfo.longVersionCode.toInt()
        } else {
            @Suppress("DEPRECATION")
            archiveInfo.versionCode
        }

        if (archiveVersionCode != expectedVersionCode) {
            return@withContext PackageVerificationResult.Invalid(
                "VersionCode mismatch: expected $expectedVersionCode, but APK contains $archiveVersionCode"
            )
        }

        // 3. Validate signing certificate matches current installed application
        val installedPackageInfo = runCatching {
            pm.getPackageInfo(expectedPackageName, flags)
        }.getOrNull()

        if (installedPackageInfo != null) {
            val installedCertDigests = extractCertificateDigests(installedPackageInfo)
            val archiveCertDigests = extractCertificateDigests(archiveInfo)

            if (archiveCertDigests.isEmpty()) {
                return@withContext PackageVerificationResult.Invalid(
                    "APK does not contain valid signing certificates"
                )
            }

            val matching = archiveCertDigests.any { it in installedCertDigests }
            if (!matching) {
                return@withContext PackageVerificationResult.Invalid(
                    "APK signing identity does not match the currently installed app certificate"
                )
            }
        }

        PackageVerificationResult.Valid
    }

    private fun extractCertificateDigests(packageInfo: PackageInfo): Set<String> {
        val digests = mutableSetOf<String>()
        val md = MessageDigest.getInstance("SHA-256")

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val signingInfo = packageInfo.signingInfo
            if (signingInfo != null) {
                val signatures = if (signingInfo.hasMultipleSigners()) {
                    signingInfo.apkContentsSigners
                } else {
                    signingInfo.signingCertificateHistory
                }
                signatures?.forEach { sig ->
                    val hash = md.digest(sig.toByteArray()).joinToString("") { "%02x".format(it) }
                    digests.add(hash)
                }
            }
        } else {
            @Suppress("DEPRECATION")
            packageInfo.signatures?.forEach { sig ->
                val hash = md.digest(sig.toByteArray()).joinToString("") { "%02x".format(it) }
                digests.add(hash)
            }
        }

        return digests
    }
}
