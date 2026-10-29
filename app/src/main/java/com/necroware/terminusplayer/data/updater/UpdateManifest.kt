package com.necroware.terminusplayer.data.updater

import androidx.compose.runtime.Immutable
import com.squareup.moshi.Json
import com.squareup.moshi.JsonClass
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

sealed interface ManifestValidationResult {
    data object Valid : ManifestValidationResult
    data class Invalid(val reason: String) : ManifestValidationResult
}

@Immutable
@JsonClass(generateAdapter = true)
data class UpdateManifest(
    @Json(name = "versionCode") val versionCode: Int,
    @Json(name = "versionName") val versionName: String,
    @Json(name = "apkUrl") val apkUrl: String,
    @Json(name = "sha256") val sha256: String,
    @Json(name = "mandatory") val mandatory: Boolean = false,
    @Json(name = "changelog") val changelog: String? = null,
    @Json(name = "signature") val signature: String? = null
) {
    /**
     * An update is strictly available if the remote manifest versionCode exceeds
     * the currently installed versionCode.
     */
    fun isNewerThan(installedVersionCode: Int): Boolean = versionCode > installedVersionCode

    /**
     * Validates all required manifest fields, verifying constraints and URL security.
     */
    fun validate(): ManifestValidationResult {
        if (versionCode <= 0) {
            return ManifestValidationResult.Invalid("versionCode must be a positive integer, got $versionCode")
        }
        if (versionName.isBlank()) {
            return ManifestValidationResult.Invalid("versionName cannot be blank")
        }
        val parsedUrl: HttpUrl? = apkUrl.toHttpUrlOrNull()
        if (parsedUrl == null) {
            return ManifestValidationResult.Invalid("apkUrl '$apkUrl' is not a valid HTTP/HTTPS URL")
        }
        val isLocalhost = parsedUrl.host == "10.0.2.2" ||
            parsedUrl.host == "127.0.0.1" ||
            parsedUrl.host == "localhost"

        if (!parsedUrl.isHttps && !isLocalhost) {
            return ManifestValidationResult.Invalid("apkUrl must use HTTPS: $apkUrl")
        }
        val cleanSha = sha256.trim().lowercase()
        if (!cleanSha.matches(SHA256_REGEX)) {
            return ManifestValidationResult.Invalid("sha256 must be a 64-character hexadecimal string")
        }
        return ManifestValidationResult.Valid
    }

    /**
     * Returns canonical string representation used for cryptographic signature generation and verification.
     */
    fun canonicalPayload(): String = "$versionCode:$sha256:$apkUrl"

    companion object {
        private val SHA256_REGEX = Regex("^[a-f0-9]{64}$")
    }
}
