package io.github.michael2396.adbproxyvpn

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Settings storage.
 *
 * The proxy URL is stored only encrypted: AES-256-GCM, with the key in the Android Keystore.
 * The Keystore keeps the key in protected hardware (TEE/StrongBox): the app can ask it to
 * encrypt or decrypt, but nobody can read the key bytes (not the app, not a backup).
 *
 * SharedPreferences (a plain XML file in /data/data/io.github.michael2396.adbproxyvpn/shared_prefs/) holds:
 *   proxy_enc = base64(iv):base64(ciphertext+tag)   - useless without the key
 *   enabled   = true/false - "the operator wants the VPN on" (for BootReceiver)
 */
object ConfigStore {
    private const val KEYSTORE = "AndroidKeyStore"
    private const val KEY_ALIAS = "adbproxyvpn_aes"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val GCM_TAG_BITS = 128
    private const val PREFS = "config"
    private const val K_PROXY = "proxy_enc"
    private const val K_ENABLED = "enabled"
    private const val K_ROTATE = "rotate_enc"
    private const val K_ROTATE_VIA_PROXY = "rotate_via_proxy"

    /** The answer when the ciphertext cannot be decrypted (the Keystore key is lost, the file is damaged). */
    const val CORRUPT_MSG = "the saved proxy is damaged: run set again"

    private fun prefs(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Takes the key from the Keystore; creates it on the first call. */
    private fun key(): SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as SecretKey?)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        gen.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    @Synchronized
    private fun saveEncrypted(ctx: Context, prefKey: String, plain: String) {
        val c = Cipher.getInstance(TRANSFORMATION)
        c.init(Cipher.ENCRYPT_MODE, key()) // the Keystore generates the IV (12 random bytes) itself
        val ct = c.doFinal(plain.toByteArray(Charsets.UTF_8))
        val value = b64(c.iv) + ":" + b64(ct)
        // commit() writes to disk synchronously (apply() writes in the background and may be too late).
        check(prefs(ctx).edit().putString(prefKey, value).commit()) { "could not write the config" }
    }

    /** null means there is no value. Throws if decryption fails. */
    @Synchronized
    private fun loadEncrypted(ctx: Context, prefKey: String): String? {
        val value = prefs(ctx).getString(prefKey, null) ?: return null
        val iv = unb64(value.substringBefore(':'))
        val ct = unb64(value.substringAfter(':'))
        val c = Cipher.getInstance(TRANSFORMATION)
        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(GCM_TAG_BITS, iv))
        // GCM checks the tag: a replaced or damaged ciphertext gives AEADBadTagException.
        return String(c.doFinal(ct), Charsets.UTF_8)
    }

    fun saveProxy(ctx: Context, url: String) = saveEncrypted(ctx, K_PROXY, url)
    fun loadProxy(ctx: Context): String? = loadEncrypted(ctx, K_PROXY)

    /** The rotation link holds the provider's token, so it is stored encrypted too. */
    fun saveRotateUrl(ctx: Context, url: String) = saveEncrypted(ctx, K_ROTATE, url)
    fun loadRotateUrl(ctx: Context): String? = loadEncrypted(ctx, K_ROTATE)

    /** false (default): open the link directly; true: open it through the proxy. */
    fun isRotateViaProxy(ctx: Context): Boolean = prefs(ctx).getBoolean(K_ROTATE_VIA_PROXY, false)
    fun setRotateViaProxy(ctx: Context, v: Boolean) {
        prefs(ctx).edit().putBoolean(K_ROTATE_VIA_PROXY, v).commit()
    }

    fun hasProxy(ctx: Context): Boolean = prefs(ctx).contains(K_PROXY)

    @Synchronized
    fun clearAll(ctx: Context) {
        prefs(ctx).edit().remove(K_PROXY).remove(K_ROTATE).remove(K_ROTATE_VIA_PROXY).commit()
    }

    fun isEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean(K_ENABLED, false)

    fun setEnabled(ctx: Context, enabled: Boolean) {
        prefs(ctx).edit().putBoolean(K_ENABLED, enabled).commit()
    }

    private fun b64(b: ByteArray) = Base64.encodeToString(b, Base64.NO_WRAP)
    private fun unb64(s: String) = Base64.decode(s, Base64.NO_WRAP)
}
