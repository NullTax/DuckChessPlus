package com.duckchess.live.debug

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
 * Stores the ADB host private key encrypted with an Android Keystore AES-GCM key.
 * Pairing codes are never persisted.
 */
internal object WirelessAdbKeyStore {
    private const val PREFS = "wireless_adb_secure"
    private const val KEY_ALIAS = "duckchessplus_wireless_adb_aes"
    private const val ENCRYPTED_KEY = "host_key_ciphertext"
    private const val KEY_IV = "host_key_iv"

    @Synchronized
    fun loadOrCreate(context: Context): ByteArray? {
        load(context)?.let { return it }
        val generated = try {
            com.duckchess.live.chess.RustChessCore.adbGenerateKey()
        } catch (_: Throwable) {
            null
        } ?: return null
        if (!save(context, generated)) {
            generated.fill(0)
            return null
        }
        return generated
    }

    @Synchronized
    fun load(context: Context): ByteArray? {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val encoded = prefs.getString(ENCRYPTED_KEY, null) ?: return null
        val encodedIv = prefs.getString(KEY_IV, null) ?: return null
        return try {
            val iv = Base64.decode(encodedIv, Base64.NO_WRAP)
            val ciphertext = Base64.decode(encoded, Base64.NO_WRAP)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateAesKey(), GCMParameterSpec(128, iv))
            cipher.doFinal(ciphertext)
        } catch (_: Throwable) {
            null
        }
    }

    @Synchronized
    private fun save(context: Context, keyDer: ByteArray): Boolean {
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateAesKey())
            val ciphertext = cipher.doFinal(keyDer)
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(ENCRYPTED_KEY, Base64.encodeToString(ciphertext, Base64.NO_WRAP))
                .putString(KEY_IV, Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
                .commit()
            true
        } catch (_: Throwable) {
            false
        }
    }

    @Synchronized
    fun forget(context: Context) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().remove(ENCRYPTED_KEY).remove(KEY_IV).apply()
        try {
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            if (store.containsAlias(KEY_ALIAS)) store.deleteEntry(KEY_ALIAS)
        } catch (_: Throwable) {
        }
    }

    private fun getOrCreateAesKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .setUserAuthenticationRequired(false)
                .build()
        )
        return generator.generateKey()
    }
}
