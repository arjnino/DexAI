package com.example.dexai.core.security

import android.util.Base64
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * RFC 7636 PKCE helper generating cryptographically strong code_verifier,
 * S256 code_challenge, and CSRF state parameter.
 */
data class PkceSession(
    val codeVerifier: String,
    val codeChallenge: String,
    val state: String,
    val codeChallengeMethod: String = "S256"
)

object OAuthPkce {
    private val random = SecureRandom()

    fun createSession(): PkceSession {
        val verifierBytes = ByteArray(48)
        random.nextBytes(verifierBytes)
        val verifier = base64Url(verifierBytes)
        val digest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))
        val challenge = base64Url(digest)

        val stateBytes = ByteArray(24)
        random.nextBytes(stateBytes)
        val state = base64Url(stateBytes)

        return PkceSession(
            codeVerifier = verifier,
            codeChallenge = challenge,
            state = state
        )
    }

    fun verifyState(expected: String, received: String?): Boolean {
        if (received.isNullOrEmpty() || expected.length != received.length) return false
        var diff = 0
        for (i in expected.indices) {
            diff = diff or (expected[i].code xor received[i].code)
        }
        return diff == 0
    }

    private fun base64Url(bytes: ByteArray): String =
        Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
}
