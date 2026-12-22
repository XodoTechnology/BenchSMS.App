package au.techbench.benchsms.store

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
 * Device token at rest: AES-256/GCM with a non-exportable AndroidKeyStore key.
 * Replaces the plaintext SharedPreferences value. If the keystore is
 * unavailable or the blob can't be decrypted, reads return null and the
 * device simply looks unpaired -- the user re-pairs.
 */
object TokenStore {

    private const val KEY_ALIAS = "benchsms.device_token"
    private const val PREFS = "benchsms.secure"
    private const val FIELD = "token"
    private const val GCM_IV_LEN = 12
    private const val GCM_TAG_BITS = 128

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    /** @return false when secure storage is unavailable on this device. */
    fun save(ctx: Context, token: String): Boolean = runCatching {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val blob = cipher.iv + cipher.doFinal(token.toByteArray(Charsets.UTF_8))
        prefs(ctx).edit()
            .putString(FIELD, Base64.encodeToString(blob, Base64.NO_WRAP))
            .apply()
        true
    }.getOrDefault(false)

    fun load(ctx: Context): String? {
        val b64 = prefs(ctx).getString(FIELD, null)
        if (b64 != null) {
            return runCatching {
                val blob = Base64.decode(b64, Base64.NO_WRAP)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(
                    Cipher.DECRYPT_MODE, key(),
                    GCMParameterSpec(GCM_TAG_BITS, blob.copyOfRange(0, GCM_IV_LEN))
                )
                String(
                    cipher.doFinal(blob, GCM_IV_LEN, blob.size - GCM_IV_LEN),
                    Charsets.UTF_8
                )
            }.getOrNull()
        }

        // One-time migration off the old plaintext pref.
        val legacy = ctx.getSharedPreferences("benchsms", Context.MODE_PRIVATE)
        val old = legacy.getString("device_token", null)
        if (!old.isNullOrEmpty()) {
            if (save(ctx, old)) {
                legacy.edit().remove("device_token").apply()
            }
            return old
        }
        return null
    }

    fun clear(ctx: Context) {
        prefs(ctx).edit().remove(FIELD).apply()
    }
}
