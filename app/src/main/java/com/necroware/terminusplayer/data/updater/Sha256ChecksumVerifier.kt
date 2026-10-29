package com.necroware.terminusplayer.data.updater

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest

interface Sha256ChecksumVerifier {
    suspend fun verify(file: File, expectedSha256Hex: String): Boolean
    suspend fun computeSha256(file: File): String
}

class DefaultSha256ChecksumVerifier : Sha256ChecksumVerifier {

    override suspend fun computeSha256(file: File): String = withContext(Dispatchers.IO) {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered(BUFFER_SIZE).use { input ->
            val buffer = ByteArray(BUFFER_SIZE)
            var bytesRead = input.read(buffer)
            while (bytesRead != -1) {
                digest.update(buffer, 0, bytesRead)
                bytesRead = input.read(buffer)
            }
        }
        digest.digest().joinToString("") { "%02x".format(it) }
    }

    override suspend fun verify(file: File, expectedSha256Hex: String): Boolean {
        if (!file.exists() || !file.isFile) return false
        val computed = computeSha256(file)
        return computed.equals(expectedSha256Hex.trim(), ignoreCase = true)
    }

    companion object {
        private const val BUFFER_SIZE = 8192
    }
}
