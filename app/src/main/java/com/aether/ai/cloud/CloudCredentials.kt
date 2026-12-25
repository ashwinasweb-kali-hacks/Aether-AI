package com.aether.ai.cloud

import android.content.Context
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
 * Cloud API key storage. Every key is encrypted with an AES-GCM key that lives
 * in the Android Keystore, so plaintext never touches disk, the APK or source.
 *
 * Each provider has its own storage slot; the Keystore alias is shared because
 * the same device-bound key encrypts every slot.
 */
class CloudCredentials(context: Context) {
    private companion object {
        const val TAG = "CloudCredentials"
        const val PREFS = "aether_cloud"
        const val ALIAS = "aether_cloud_key"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
        const val TAG_BITS = 128

        /** The NVIDIA slot predates multi-provider support and keeps its key. */
        fun slotFor(provider: CloudProvider): String =
            if (provider == CloudProvider.NVIDIA) "nvidia_key_cipher" else "${provider.id}_key_cipher"
    }

    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun apiKey(provider: CloudProvider): String? {
        val stored = prefs.getString(slotFor(provider), null) ?: return null
        return try {
            decrypt(stored).takeIf { it.isNotBlank() }
        } catch (t: Throwable) {
            // A rotated or invalidated Keystore key makes the stored value unreadable.
            Log.w(TAG, "Stored ${provider.vendor} key cannot be decrypted; clearing it", t)
            clear(provider)
            null
        }
    }

    fun isConfigured(provider: CloudProvider): Boolean = apiKey(provider) != null

    /** Returns true when the key was encrypted and stored. */
    fun save(provider: CloudProvider, apiKey: String): Boolean {
        val trimmed = apiKey.trim()
        if (trimmed.isEmpty()) {
            clear(provider)
            return true
        }
        return try {
            prefs.edit().putString(slotFor(provider), encrypt(trimmed)).apply()
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Could not store ${provider.vendor} key", t)
            false
        }
    }

    fun clear(provider: CloudProvider) {
        prefs.edit().remove(slotFor(provider)).apply()
    }

    private fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val body = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" +
            Base64.encodeToString(body, Base64.NO_WRAP)
    }

    private fun decrypt(stored: String): String {
        val separator = stored.indexOf(':')
        require(separator > 0) { "Malformed stored key" }
        val iv = Base64.decode(stored.substring(0, separator), Base64.NO_WRAP)
        val body = Base64.decode(stored.substring(separator + 1), Base64.NO_WRAP)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(TAG_BITS, iv))
        return String(cipher.doFinal(body), Charsets.UTF_8)
    }

    private fun secretKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return generator.generateKey()
    }
}
