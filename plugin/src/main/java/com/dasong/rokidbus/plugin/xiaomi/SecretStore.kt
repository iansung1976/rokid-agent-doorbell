package com.dasong.rokidbus.plugin.xiaomi

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.time.Instant
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * The HMAC secret, encrypted at rest with a non-exportable AndroidKeyStore AES-256-GCM key.
 * Only the ciphertext and IV sit in app-private preferences (the app has allowBackup=false).
 * The plaintext is handed out once on generation (for the one-time display) and to the signer;
 * it is never logged and never shown again.
 */
internal class SecretStore(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun hasSecret(): Boolean = prefs.contains(KEY_BLOB)

    /** When the current secret was generated (ISO, +08:00), or null. */
    fun createdAt(): String? = prefs.getString(KEY_CREATED_AT, null)

    /**
     * Makes a new secret, replacing (and so invalidating) any old one together with its wrapping
     * key. Returns the plaintext for the single display, or null when the keystore failed.
     */
    @Synchronized
    fun generate(): String? = runCatching {
        deleteKey()
        val secret = CommandEnvelope.newSecret()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, createKey())
        val sealed = cipher.doFinal(secret.toByteArray(Charsets.UTF_8))
        val blob = VERSION + ":" + B64.encodeToString(cipher.iv) + ":" + B64.encodeToString(sealed)
        prefs.edit()
            .putString(KEY_BLOB, blob)
            .putString(KEY_CREATED_AT, QueueCommand.createdAt(Instant.now()))
            .commit()
        secret
    }.getOrNull()

    /** The plaintext for signing, or null when none is set or it can no longer be decrypted. */
    @Synchronized
    fun read(): String? {
        val blob = prefs.getString(KEY_BLOB, null) ?: return null
        return runCatching {
            val parts = blob.split(':')
            require(parts.size == 3 && parts[0] == VERSION)
            val key = keyStore().getKey(ALIAS, null) as SecretKey
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, B64D.decode(parts[1])))
            String(cipher.doFinal(B64D.decode(parts[2])), Charsets.UTF_8)
        }.getOrNull()
    }

    @Synchronized
    fun clear() {
        prefs.edit().remove(KEY_BLOB).remove(KEY_CREATED_AT).commit()
        runCatching { deleteKey() }
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

    private fun deleteKey() {
        val store = keyStore()
        if (store.containsAlias(ALIAS)) store.deleteEntry(ALIAS)
    }

    private fun createKey(): SecretKey {
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build(),
        )
        return generator.generateKey()
    }

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val ALIAS = "xiaomi-hmac-wrap-v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val TAG_BITS = 128
        const val VERSION = "v1"
        const val PREFS = "xiaomi_secret"
        const val KEY_BLOB = "hmac_sealed"
        const val KEY_CREATED_AT = "hmac_created_at"
        val B64: Base64.Encoder = Base64.getEncoder()
        val B64D: Base64.Decoder = Base64.getDecoder()
    }
}
