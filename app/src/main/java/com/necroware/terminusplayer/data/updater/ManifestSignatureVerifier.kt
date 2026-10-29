package com.necroware.terminusplayer.data.updater

import android.util.Base64
import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec

sealed interface SignatureVerificationResult {
    data object Valid : SignatureVerificationResult
    data object SkippedUnsigned : SignatureVerificationResult
    data class Invalid(val reason: String) : SignatureVerificationResult
}

interface ManifestSignatureVerifier {
    fun verifyManifest(manifest: UpdateManifest): SignatureVerificationResult
}

/**
 * Verifies update manifest authenticity using ECDSA (SHA256withECDSA).
 * When [publicKeyDerBase64] is null or blank, unsigned development manifests are accepted.
 * When a signature is provided, it is cryptographically verified against the public key.
 */
class DefaultManifestSignatureVerifier(
    private val publicKeyDerBase64: String? = null
) : ManifestSignatureVerifier {

    private val publicKey: PublicKey? by lazy {
        publicKeyDerBase64?.takeIf { it.isNotBlank() }?.let { raw ->
            runCatching {
                val decoded = Base64.decode(raw.trim(), Base64.DEFAULT)
                val spec = X509EncodedKeySpec(decoded)
                KeyFactory.getInstance("EC").generatePublic(spec)
            }.getOrNull()
        }
    }

    override fun verifyManifest(manifest: UpdateManifest): SignatureVerificationResult {
        val signatureStr = manifest.signature?.trim()
        val key = publicKey

        if (signatureStr.isNullOrBlank()) {
            return if (key != null) {
                SignatureVerificationResult.Invalid("Manifest must be cryptographically signed by developer key")
            } else {
                SignatureVerificationResult.SkippedUnsigned
            }
        }

        if (key == null) {
            // Manifest has signature, but no developer public key is embedded in this build
            return SignatureVerificationResult.SkippedUnsigned
        }

        return try {
            val signatureBytes = Base64.decode(signatureStr, Base64.DEFAULT)
            val ecdsa = Signature.getInstance("SHA256withECDSA")
            ecdsa.initVerify(key)
            ecdsa.update(manifest.canonicalPayload().toByteArray(Charsets.UTF_8))

            if (ecdsa.verify(signatureBytes)) {
                SignatureVerificationResult.Valid
            } else {
                SignatureVerificationResult.Invalid("Manifest cryptographic signature verification failed")
            }
        } catch (e: Exception) {
            SignatureVerificationResult.Invalid("Malformed manifest signature: ${e.message}")
        }
    }
}
