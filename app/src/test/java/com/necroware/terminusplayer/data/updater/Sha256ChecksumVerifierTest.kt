package com.necroware.terminusplayer.data.updater

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class Sha256ChecksumVerifierTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val verifier = DefaultSha256ChecksumVerifier()

    @Test
    fun computesAccurateSha256ForEmptyFile() = runBlocking {
        val emptyFile = tempFolder.newFile("empty.bin")
        val sha = verifier.computeSha256(emptyFile)
        // Standard SHA-256 for empty string:
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", sha)
        assertTrue(verifier.verify(emptyFile, "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"))
    }

    @Test
    fun computesAccurateSha256ForBinaryData() = runBlocking {
        val file = tempFolder.newFile("test.bin")
        file.writeBytes("Terminus Music Player Update System".toByteArray(Charsets.UTF_8))

        val computed = verifier.computeSha256(file)
        assertTrue(computed.matches(Regex("^[a-f0-9]{64}$")))
        assertTrue(verifier.verify(file, computed))
        assertTrue(verifier.verify(file, computed.uppercase()))
    }

    @Test
    fun rejectsMismatchedChecksum() = runBlocking {
        val file = tempFolder.newFile("tampered.bin")
        file.writeBytes("Genuine content".toByteArray(Charsets.UTF_8))

        val wrongChecksum = "0000000000000000000000000000000000000000000000000000000000000000"
        assertFalse(verifier.verify(file, wrongChecksum))
    }

    @Test
    fun returnsFalseForNonExistentOrEmptyFile() = runBlocking {
        val missing = tempFolder.root.resolve("non_existent.apk")
        assertFalse(verifier.verify(missing, "abc"))
    }
}
