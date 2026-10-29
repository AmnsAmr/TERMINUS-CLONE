package com.necroware.terminusplayer.data.updater

import com.squareup.moshi.Moshi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateManifestTest {

    private val moshi = Moshi.Builder().build()
    private val adapter = moshi.adapter(UpdateManifest::class.java)

    @Test
    fun parsesValidJsonCorrectly() {
        val json = """
            {
              "versionCode": 13,
              "versionName": "1.3.0",
              "apkUrl": "https://example.com/terminus/terminus.apk",
              "sha256": "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
              "mandatory": true,
              "changelog": "New in-app update engine",
              "signature": "MEQCIB..."
            }
        """.trimIndent()

        val manifest = adapter.fromJson(json)
        assertNotNull(manifest)
        assertEquals(13, manifest!!.versionCode)
        assertEquals("1.3.0", manifest.versionName)
        assertEquals("https://example.com/terminus/terminus.apk", manifest.apkUrl)
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", manifest.sha256)
        assertTrue(manifest.mandatory)
        assertEquals("New in-app update engine", manifest.changelog)
        assertEquals("MEQCIB...", manifest.signature)

        val validation = manifest.validate()
        assertTrue(validation is ManifestValidationResult.Valid)
    }

    @Test
    fun parsesMinimalJsonWithDefaultValues() {
        val json = """
            {
              "versionCode": 5,
              "versionName": "0.5.0",
              "apkUrl": "https://dreamgambit-music.duckdns.org/terminus/terminus.apk",
              "sha256": "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
            }
        """.trimIndent()

        val manifest = adapter.fromJson(json)
        assertNotNull(manifest)
        assertEquals(5, manifest!!.versionCode)
        assertFalse(manifest.mandatory)
        assertNull(manifest.changelog)
        assertNull(manifest.signature)
        assertTrue(manifest.validate() is ManifestValidationResult.Valid)
    }

    @Test
    fun rejectsNonPositiveVersionCode() {
        val manifestZero = UpdateManifest(
            versionCode = 0,
            versionName = "1.0.0",
            apkUrl = "https://example.com/app.apk",
            sha256 = "a".repeat(64)
        )
        assertTrue(manifestZero.validate() is ManifestValidationResult.Invalid)

        val manifestNegative = manifestZero.copy(versionCode = -3)
        assertTrue(manifestNegative.validate() is ManifestValidationResult.Invalid)
    }

    @Test
    fun rejectsBlankVersionName() {
        val manifest = UpdateManifest(
            versionCode = 3,
            versionName = "   ",
            apkUrl = "https://example.com/app.apk",
            sha256 = "a".repeat(64)
        )
        assertTrue(manifest.validate() is ManifestValidationResult.Invalid)
    }

    @Test
    fun rejectsInvalidOrInsecureUrl() {
        val invalidUrl = UpdateManifest(
            versionCode = 3,
            versionName = "1.0.0",
            apkUrl = "not-a-url",
            sha256 = "a".repeat(64)
        )
        assertTrue(invalidUrl.validate() is ManifestValidationResult.Invalid)

        val httpUrl = UpdateManifest(
            versionCode = 3,
            versionName = "1.0.0",
            apkUrl = "http://insecure.example.com/app.apk",
            sha256 = "a".repeat(64)
        )
        assertTrue(httpUrl.validate() is ManifestValidationResult.Invalid)

        val localhostHttp = UpdateManifest(
            versionCode = 3,
            versionName = "1.0.0",
            apkUrl = "http://10.0.2.2:8080/app.apk",
            sha256 = "a".repeat(64)
        )
        assertTrue(localhostHttp.validate() is ManifestValidationResult.Valid)
    }

    @Test
    fun rejectsMalformedSha256() {
        val shortSha = UpdateManifest(
            versionCode = 3,
            versionName = "1.0.0",
            apkUrl = "https://example.com/app.apk",
            sha256 = "abc123"
        )
        assertTrue(shortSha.validate() is ManifestValidationResult.Invalid)

        val nonHexSha = UpdateManifest(
            versionCode = 3,
            versionName = "1.0.0",
            apkUrl = "https://example.com/app.apk",
            sha256 = "z".repeat(64)
        )
        assertTrue(nonHexSha.validate() is ManifestValidationResult.Invalid)
    }

    @Test
    fun comparesVersionCodeCorrectly() {
        val manifest = UpdateManifest(
            versionCode = 10,
            versionName = "1.0.0",
            apkUrl = "https://example.com/app.apk",
            sha256 = "a".repeat(64)
        )

        // When remote version exceeds installed version: newer
        assertTrue(manifest.isNewerThan(installedVersionCode = 9))
        assertTrue(manifest.isNewerThan(installedVersionCode = 2))

        // When remote version equals installed version: not newer
        assertFalse(manifest.isNewerThan(installedVersionCode = 10))

        // When remote version is older than installed version: not newer
        assertFalse(manifest.isNewerThan(installedVersionCode = 11))
    }

    @Test
    fun formatsCanonicalPayloadCorrectly() {
        val manifest = UpdateManifest(
            versionCode = 4,
            versionName = "0.4.0",
            apkUrl = "https://example.com/app.apk",
            sha256 = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        )
        assertEquals(
            "4:0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef:https://example.com/app.apk",
            manifest.canonicalPayload()
        )
    }
}
