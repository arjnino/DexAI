package com.example.dexai.core.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Minimal encrypted secret storage contract implemented by [KeystoreVault].
 */
interface SecretStore {
    fun putSecret(slotKey: String, plaintext: String)
    fun getSecret(slotKey: String): String?
    fun hasSecret(slotKey: String): Boolean
    fun removeSecret(slotKey: String)
    fun clearAll()
}

/**
 * Hardware/Android Keystore-backed AES-256-GCM vault for API keys and OAuth tokens.
 * Plaintext secrets are never written to Room, logs, or unencrypted preferences.
 */
class KeystoreVault(context: Context) : SecretStore {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val keyStore: KeyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

    init {
        ensureMasterKey()
    }

    private fun ensureMasterKey() {
        if (!keyStore.containsAlias(KEY_ALIAS)) {
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            val spec = KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build()
            generator.init(spec)
            generator.generateKey()
        }
    }

    private fun getMasterKey(): SecretKey {
        ensureMasterKey()
        val entry = keyStore.getEntry(KEY_ALIAS, null) as KeyStore.SecretKeyEntry
        return entry.secretKey
    }

    @Synchronized
    override fun putSecret(slotKey: String, plaintext: String) {
        if (plaintext.isBlank()) {
            removeSecret(slotKey)
            return
        }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getMasterKey())
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        val combined = ByteArray(1 + iv.size + ciphertext.size)
        combined[0] = iv.size.toByte()
        System.arraycopy(iv, 0, combined, 1, iv.size)
        System.arraycopy(ciphertext, 0, combined, 1 + iv.size, ciphertext.size)
        val encoded = Base64.encodeToString(combined, Base64.NO_WRAP)
        prefs.edit().putString(slotKey, encoded).apply()
    }

    @Synchronized
    override fun getSecret(slotKey: String): String? {
        val encoded = prefs.getString(slotKey, null) ?: return null
        return runCatching {
            val combined = Base64.decode(encoded, Base64.NO_WRAP)
            if (combined.size < 2) return null
            val ivSize = combined[0].toInt() and 0xFF
            if (ivSize <= 0 || combined.size <= 1 + ivSize) return null
            val iv = combined.copyOfRange(1, 1 + ivSize)
            val ciphertext = combined.copyOfRange(1 + ivSize, combined.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getMasterKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
            String(cipher.doFinal(ciphertext), Charsets.UTF_8)
        }.getOrNull()
    }

    @Synchronized
    override fun hasSecret(slotKey: String): Boolean = prefs.contains(slotKey)

    @Synchronized
    override fun removeSecret(slotKey: String) {
        prefs.edit().remove(slotKey).apply()
    }

    @Synchronized
    override fun clearAll() {
        prefs.edit().clear().apply()
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "dexai_vault_master_key_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
        private const val PREFS_NAME = "dexai_keystore_vault"

        fun providerApiKeySlot(providerId: String): String = "provider_key_$providerId"
        fun providerApiKeysSlot(providerId: String): String = "provider_keys_$providerId"
        fun providerAccessTokenSlot(providerId: String): String = "provider_access_$providerId"
        fun providerRefreshTokenSlot(providerId: String): String = "provider_refresh_$providerId"
        fun mcpAuthTokenSlot(serverId: String): String = "mcp_token_$serverId"
    }
}
