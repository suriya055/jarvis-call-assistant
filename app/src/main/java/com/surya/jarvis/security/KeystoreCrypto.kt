package com.surya.jarvis.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Shared Android Keystore AES-256-GCM encryption helper for preferences, call logs, and audio files.
 */
object KeystoreCrypto {

    private const val TAG = "JarvisKeystoreCrypto"
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val KEY_ALIAS = "jarvis_api_key_aes"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val GCM_TAG_BITS = 128
    private const val PREFIX_ENC_V1 = "enc:v1:"

    @Synchronized
    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        gen.init(spec)
        return gen.generateKey()
    }

    fun encryptBytes(plaintext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plaintext)
        val packed = ByteArray(1 + iv.size + ciphertext.size)
        packed[0] = iv.size.toByte()
        System.arraycopy(iv, 0, packed, 1, iv.size)
        System.arraycopy(ciphertext, 0, packed, 1 + iv.size, ciphertext.size)
        return packed
    }

    fun decryptBytes(packed: ByteArray): ByteArray? {
        if (packed.size < 2) return null
        return try {
            val ivLen = packed[0].toInt() and 0xFF
            if (ivLen <= 0 || 1 + ivLen >= packed.size) return null
            val iv = packed.copyOfRange(1, 1 + ivLen)
            val ciphertext = packed.copyOfRange(1 + ivLen, packed.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.doFinal(ciphertext)
        } catch (e: Exception) {
            Log.e(TAG, "Failed decrypting Keystore payload", e)
            null
        }
    }

    fun encryptBase64(plaintext: String): String =
        Base64.encodeToString(encryptBytes(plaintext.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)

    fun decryptBase64(encoded: String?): String? {
        if (encoded.isNullOrBlank()) return null
        return try {
            val bytes = decryptBytes(Base64.decode(encoded, Base64.NO_WRAP)) ?: return null
            String(bytes, Charsets.UTF_8)
        } catch (e: Exception) {
            Log.e(TAG, "Failed decoding Keystore base64 payload", e)
            null
        }
    }

    fun encryptPrefString(plaintext: String): String =
        PREFIX_ENC_V1 + encryptBase64(plaintext)

    /**
     * Decrypts a pref string written with [encryptPrefString], or falls back to returning
     * legacy plaintext values stored prior to encryption migration.
     */
    fun decryptPrefString(stored: String?): String? {
        if (stored == null) return null
        return if (stored.startsWith(PREFIX_ENC_V1)) {
            decryptBase64(stored.removePrefix(PREFIX_ENC_V1))
        } else {
            stored
        }
    }
}
