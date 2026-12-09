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
 * Хранилище настроек.
 *
 * Строка прокси хранится только зашифрованной: AES-256-GCM, ключ лежит в Android Keystore.
 * Keystore держит ключ в защищённом хранилище (TEE/StrongBox): приложение может попросить
 * «зашифруй/расшифруй», но сами байты ключа достать нельзя (ни нам, ни через бэкап).
 *
 * В SharedPreferences (обычный XML в /data/data/io.github.michael2396.adbproxyvpn/shared_prefs/) лежат:
 *   proxy_enc = base64(iv):base64(шифротекст+тег)   — без ключа бесполезно
 *   enabled   = true/false — «пользователь хотел, чтобы VPN был включён» (для BootReceiver)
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

    /** Ответ, когда шифротекст не расшифровать (ключ Keystore пропал, файл испорчен). */
    const val CORRUPT_MSG = "прокси повреждена, выполните set заново"

    private fun prefs(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Берём ключ из Keystore; при первом вызове — создаём. */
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
        c.init(Cipher.ENCRYPT_MODE, key()) // IV (12 байт) Keystore генерирует сам, случайно
        val ct = c.doFinal(plain.toByteArray(Charsets.UTF_8))
        val value = b64(c.iv) + ":" + b64(ct)
        // commit() — синхронная запись на диск (apply() пишет в фоне и может не успеть).
        check(prefs(ctx).edit().putString(prefKey, value).commit()) { "не удалось записать конфиг" }
    }

    /** null — значения нет. Бросает исключение, если расшифровать не удалось. */
    @Synchronized
    private fun loadEncrypted(ctx: Context, prefKey: String): String? {
        val value = prefs(ctx).getString(prefKey, null) ?: return null
        val iv = unb64(value.substringBefore(':'))
        val ct = unb64(value.substringAfter(':'))
        val c = Cipher.getInstance(TRANSFORMATION)
        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(GCM_TAG_BITS, iv))
        // GCM проверяет тег: если шифротекст подменён/испорчен — AEADBadTagException.
        return String(c.doFinal(ct), Charsets.UTF_8)
    }

    fun saveProxy(ctx: Context, url: String) = saveEncrypted(ctx, K_PROXY, url)
    fun loadProxy(ctx: Context): String? = loadEncrypted(ctx, K_PROXY)

    /** Ссылка смены IP: в ней токен провайдера, поэтому тоже только зашифрованно. */
    fun saveRotateUrl(ctx: Context, url: String) = saveEncrypted(ctx, K_ROTATE, url)
    fun loadRotateUrl(ctx: Context): String? = loadEncrypted(ctx, K_ROTATE)

    /** false (по умолчанию) — открывать ссылку напрямую; true — через прокси. */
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
