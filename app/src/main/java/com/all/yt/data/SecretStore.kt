package com.all.yt.data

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
 * Token encryption at rest. The AES-256-GCM key lives in Android Keystore and never leaves it.
 * Upstream tokens are stored encrypted in SharedPreferences; only the local gateway API key
 * remains plain text in preferences.
 */
class SecretStore(@Suppress("unused") context: Context) {
    private val alias = "cherry_gateway_master_key_v1"

    @Synchronized
    private fun key(create: Boolean): SecretKey? {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        if (!create) return null
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        val spec = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    /** Encrypts a non-empty token; throws when Keystore is unavailable so callers never overwrite stored ciphertext. */
    fun encrypt(plain: String): String {
        if (plain.isEmpty()) return ""
        val secretKey = key(create = true) ?: throw IllegalStateException("Android Keystore 主密钥不可用")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey)
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return PREFIX + Base64.encodeToString(iv + ciphertext, Base64.NO_WRAP)
    }

    /** Returns null when an encrypted value cannot be decrypted (missing key or corrupted ciphertext). */
    fun decryptOrNull(value: String): String? {
        if (value.isEmpty()) return ""
        if (!value.startsWith(PREFIX)) return value
        return try {
            val secretKey = key(create = false) ?: return null
            val bytes = Base64.decode(value.removePrefix(PREFIX), Base64.NO_WRAP)
            if (bytes.size <= IV_LENGTH) return null
            val iv = bytes.copyOfRange(0, IV_LENGTH)
            val ciphertext = bytes.copyOfRange(IV_LENGTH, bytes.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(128, iv))
            String(cipher.doFinal(ciphertext), Charsets.UTF_8)
        } catch (_: Throwable) {
            null
        }
    }

    fun decrypt(value: String): String = decryptOrNull(value).orEmpty()

    fun clearKey() {
        try {
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            if (store.containsAlias(alias)) store.deleteEntry(alias)
        } catch (_: Throwable) {
        }
    }

    companion object {
        private const val PREFIX = "enc:"
        private const val IV_LENGTH = 12
    }
}
