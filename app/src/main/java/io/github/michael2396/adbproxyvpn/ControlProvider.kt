package io.github.michael2396.adbproxyvpn

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.net.VpnService
import android.os.Binder
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import java.io.FileNotFoundException
import java.net.URI
import java.net.URL
import java.time.Instant

/**
 * Пульт управления через ADB:
 *   adb shell content call --uri content://io.github.michael2396.adbproxyvpn.ctl --method status
 *   adb shell content call --uri content://io.github.michael2396.adbproxyvpn.ctl --method set --arg 'socks5://u:p@h:1080'
 *
 * Почему ContentProvider: `content call` из adb shell синхронно вызывает метод call()
 * и печатает возвращённый Bundle — получаем «команда → ответ» без UI и без сокетов.
 *
 * Провайдер exported (иначе adb до него не достучится), поэтому КАЖДЫЙ входной метод
 * начинается с enforceCaller(): пускаем только uid 2000 (shell) и 0 (root).
 */
class ControlProvider : ContentProvider() {

    private companion object {
        const val TAG = ProxyVpnService.TAG
        const val SHELL_UID = 2000 // adb shell
        const val ROOT_UID = 0     // adb root / su
        /** Перезапуск (до 5 с) + старт + проверка IP (2 сервиса × 8 с) с запасом. */
        const val START_TIMEOUT_MS = ProxyVpnService.STOP_TIMEOUT_MS + 25_000L
        const val ROTATE_HTTP_TIMEOUT_MS = 15_000
        const val ROTATE_WAIT_MS = 60_000L
        const val ROTATE_POLL_MS = 2_000L
    }

    override fun onCreate() = true

    private fun enforceCaller() {
        val uid = Binder.getCallingUid()
        // uid = userId * 100000 + appId; сравниваем appId, чтобы shell работал и во втором профиле.
        val appId = uid % 100000
        if (appId != SHELL_UID && appId != ROOT_UID) {
            throw SecurityException("uid $uid не допускается: только shell (2000) или root (0)")
        }
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        enforceCaller()
        val ctx = context!!
        val json = try {
            when (method) {
                "status" -> reply(ctx, ok = true)
                "set" -> set(ctx, arg)
                "start" -> start(ctx, restart = false)
                "stop" -> stop(ctx)
                "remove" -> remove(ctx)
                "ip" -> ip(ctx)
                "rotate-url" -> rotateUrl(ctx, arg)
                "rotate-mode" -> rotateMode(ctx, arg)
                "rotate" -> rotate(ctx)
                // Тестовые команды есть только в debug-сборке (см. app/src/debug/.../DebugHooks.kt).
                else -> DebugHooks.command(method)
                    ?: reply(ctx, ok = false, error = "неизвестная команда: $method")
            }
        } catch (e: Exception) {
            // Наружу — только тип исключения: будущее исключение с текстом входной строки
            // не должно вынести пароль/токен в ответ. Подробности — в лог.
            Log.e(TAG, "call($method) упал: ${e.javaClass.name}")
            reply(ctx, ok = false, error = "внутренняя ошибка: ${e.javaClass.simpleName}")
        }
        return Bundle().apply { putString("json", json) }
    }

    // ---------- set / start / stop / remove ----------

    /** set: проверить → сохранить зашифрованно → включить/перезапустить туннель. */
    private fun set(ctx: Context, arg: String?): String {
        val proxy = try {
            ProxyUrl.parse(arg ?: "")
        } catch (e: IllegalArgumentException) {
            // Ничего не меняем: ни сохранённую прокси, ни работающий туннель.
            return reply(ctx, ok = false, error = "невалидная строка прокси: ${e.message}")
        }
        // Процесс завершается после зависания движка (до 1,5 с): ничего не меняем, пусть повторят.
        if (ProxyVpnService.dying) return reply(ctx, ok = false, error = ProxyVpnService.DYING_MSG)
        ConfigStore.saveProxy(ctx, proxy.raw)
        Log.i(TAG, "set: сохранена прокси ${proxy.masked}")
        return start(ctx, restart = true)
    }

    private fun start(ctx: Context, restart: Boolean): String {
        // enabled=true в умирающем процессе дал бы «VPN включён», которого нет.
        if (ProxyVpnService.dying) return reply(ctx, ok = false, error = ProxyVpnService.DYING_MSG)
        if (!ConfigStore.hasProxy(ctx)) {
            return reply(ctx, ok = false, error = "прокси не задана: сначала команда set")
        }
        // Проверяем, что сохранённое расшифровывается, ДО запуска сервиса: Keystore мог
        // потерять ключ (сброс, перенос данных) или файл испорчен. Отвечаем ошибкой, не падаем.
        if (loadProxyOrNull(ctx) == null) {
            VpnState.set(State.ERROR, ConfigStore.CORRUPT_MSG)
            return reply(ctx, ok = false, error = ConfigStore.CORRUPT_MSG)
        }
        // «Пользователь хочет, чтобы VPN был включён» — по этому флагу BootReceiver
        // поднимет VPN после перезагрузки. Ставим ДО проверки согласия намеренно: желание
        // оператора сохраняется, и как только согласие появится (appops), start/boot поднимут VPN.
        ConfigStore.setEnabled(ctx, true)

        // prepare() != null -> согласия на VPN нет, нужен диалог (или appops).
        if (VpnService.prepare(ctx) != null) {
            VpnState.set(State.NO_CONSENT, "нет согласия на VPN")
            return reply(
                ctx, ok = false,
                error = "нет согласия на VPN: adb shell appops set io.github.michael2396.adbproxyvpn ACTIVATE_VPN allow " +
                    "или adb shell am start -n io.github.michael2396.adbproxyvpn/.ConsentActivity",
            )
        }

        // Номер текущей попытки: ждём результат СЛЕДУЮЩЕЙ (её начнёт onStartCommand),
        // а не вердикт старого движка, который может прийти, пока команда в пути.
        val gen0 = VpnState.current.gen
        VpnState.set(State.CONNECTING)
        val intent = Intent(ctx, ProxyVpnService::class.java)
        if (restart) intent.action = ProxyVpnService.ACTION_RESTART
        try {
            ctx.startForegroundService(intent)
        } catch (e: IllegalStateException) {
            // Android 12+: ForegroundServiceStartNotAllowedException (наследник IllegalStateException).
            VpnState.set(State.ERROR, "запуск сервиса из фона запрещён")
            return reply(
                ctx, ok = false,
                error = "${e.javaClass.simpleName}: запуск из фона запрещён; " +
                    "запасной путь: adb shell am start -n io.github.michael2396.adbproxyvpn/.ConsentActivity",
            )
        }

        // Ждём результата своей попытки: CONNECTED (IP через прокси получен) / ERROR / ...
        // Состояния STOPPED/NO_CONSENT/ERROR без новой попытки — тоже ответ (сервис сразу отказал).
        val deadline = SystemClock.elapsedRealtime() + START_TIMEOUT_MS
        while (SystemClock.elapsedRealtime() < deadline) {
            val cur = VpnState.current
            if (cur.gen > gen0 && cur.state != State.CONNECTING) break
            Thread.sleep(100) // binder-поток, не главный — ждать здесь можно
        }
        return reply(ctx, ok = VpnState.state == State.CONNECTED)
    }

    private fun stop(ctx: Context): String {
        doStop(ctx)
        return reply(ctx, ok = true)
    }

    private fun doStop(ctx: Context) {
        ConfigStore.setEnabled(ctx, false)
        val svc = ProxyVpnService.instance
        if (svc != null) svc.stopFromControl() else VpnState.set(State.STOPPED)
    }

    /**
     * remove: выключить VPN и стереть прокси и ссылку смены IP.
     * Порядок важен: сначала stop (enabled=false, tun закрыт — у телефона снова прямая сеть),
     * потом стираем данные. enabled=false заодно не даст BootReceiver/START_STICKY поднять VPN.
     */
    private fun remove(ctx: Context): String {
        doStop(ctx)
        ConfigStore.clearAll(ctx)
        VpnState.clearIp()
        return reply(ctx, ok = VpnState.state != State.CONNECTED && VpnState.state != State.CONNECTING)
    }

    // ---------- ip ----------

    /** Свежая проверка IP через прокси (запрос из приложения, мимо tun). */
    private fun ip(ctx: Context): String {
        val proxy = proxyOrNull(ctx)
            ?: return reply(ctx, ok = false, error = "прокси не задана или повреждена: выполните set")
        // VPN работает -> проверку делает сам сервис (она же обновит CONNECTED/ERROR).
        // Иначе (VPN выключен) проверяем прямо здесь: через прокси, мимо tun.
        val r = ProxyVpnService.instance?.checkIpFromControl(START_TIMEOUT_MS)
            ?: runCatching { IpCheck.check(proxy) }.onSuccess { VpnState.setIp(it.ip, it.ms) }
        return reply(ctx, ok = r.isSuccess, error = r.exceptionOrNull()?.let { IpCheck.describe(it) })
    }

    // ---------- ссылка смены IP ----------

    private fun rotateUrl(ctx: Context, arg: String?): String {
        val s = arg?.trim().orEmpty()
        val u = try { URI(s) } catch (e: Exception) { null }
        if (u == null || u.scheme?.lowercase() !in setOf("http", "https") || u.host.isNullOrEmpty()) {
            // Саму строку в ответ не включаем: в ней токен.
            return reply(ctx, ok = false, error = "невалидная ссылка: нужна http:// или https:// с хостом")
        }
        ConfigStore.saveRotateUrl(ctx, s)
        Log.i(TAG, "rotate-url сохранена: ${maskUrl(s)}")
        return reply(ctx, ok = true)
    }

    /** rotate-mode direct|proxy — как открывать ссылку смены IP. */
    private fun rotateMode(ctx: Context, arg: String?): String {
        when (arg?.trim()) {
            "direct" -> ConfigStore.setRotateViaProxy(ctx, false)
            "proxy" -> ConfigStore.setRotateViaProxy(ctx, true)
            else -> return reply(ctx, ok = false, error = "нужно --arg direct или --arg proxy")
        }
        return reply(ctx, ok = true)
    }

    /**
     * rotate: старый IP → GET по ссылке → опрос IP каждые 2 с до 60 с.
     * Туннель не перезапускаем: выходной IP меняет провайдер у себя, а tun2proxy
     * открывает к прокси новое соединение на каждое соединение приложения.
     */
    private fun rotate(ctx: Context): String {
        val t0 = SystemClock.elapsedRealtime()
        val link = try {
            ConfigStore.loadRotateUrl(ctx)
        } catch (e: Exception) {
            return reply(ctx, ok = false, error = "ссылка повреждена, задайте заново: rotate-url")
        } ?: return reply(ctx, ok = false, error = "ссылка не задана")
        val proxy = proxyOrNull(ctx)
            ?: return reply(ctx, ok = false, error = "прокси не задана или повреждена: выполните set")

        val oldIp = runCatching { IpCheck.check(proxy).ip }.getOrNull()
        val via = if (ConfigStore.isRotateViaProxy(ctx)) proxy else null

        // GET по ссылке. Ошибку провайдера возвращаем кодом и обрезанным телом — без токена.
        val resp = try {
            HttpVia.get(URL(link), via, ROTATE_HTTP_TIMEOUT_MS)
        } catch (e: Exception) {
            return reply(ctx, ok = false, error = "ссылка смены IP недоступна: ${e.javaClass.simpleName}") {
                put("old_ip", oldIp ?: JSONObject.NULL)
            }
        }
        if (resp.code !in 200..299) {
            val body = scrub(resp.body, link).replace(Regex("\\s+"), " ").trim().take(200)
            return reply(ctx, ok = false, error = "провайдер ответил HTTP ${resp.code}: $body") {
                put("old_ip", oldIp ?: JSONObject.NULL)
            }
        }

        // Ждём новый IP.
        var newIp: String? = null
        val deadline = SystemClock.elapsedRealtime() + ROTATE_WAIT_MS
        while (SystemClock.elapsedRealtime() < deadline) {
            val r = runCatching { IpCheck.check(proxy) }.getOrNull()
            if (r != null) {
                newIp = r.ip
                VpnState.setIp(r.ip, r.ms)
                if (oldIp == null || r.ip != oldIp) break
            }
            Thread.sleep(ROTATE_POLL_MS)
        }
        val changed: Boolean? = if (oldIp == null || newIp == null) null else newIp != oldIp
        return reply(
            ctx,
            ok = changed == true,
            error = when {
                changed == true -> null
                newIp == null -> "после смены IP прокси не отвечает 60 с"
                oldIp == null -> "старый IP не удалось узнать — смену подтвердить нельзя"
                else -> "IP не сменился за 60 с"
            },
        ) {
            put("old_ip", oldIp ?: JSONObject.NULL)
            put("new_ip", newIp ?: JSONObject.NULL)
            put("changed", changed ?: JSONObject.NULL)
            put("ms", SystemClock.elapsedRealtime() - t0)
        }
    }

    // ---------- helpers ----------

    private fun loadProxyOrNull(ctx: Context): String? =
        try { ConfigStore.loadProxy(ctx) } catch (e: Exception) {
            Log.e(TAG, "не удалось расшифровать прокси: ${e.javaClass.name}")
            null
        }

    private fun proxyOrNull(ctx: Context): ProxyUrl? =
        loadProxyOrNull(ctx)?.let { runCatching { ProxyUrl.parse(it) }.getOrNull() }

    /**
     * https://api.example.com/change?key=SECRET -> https:// + "***.example.com" + маска пути
     * Видны только две последние метки домена: токен бывает и в поддомене.
     */
    private fun maskUrl(s: String): String = runCatching {
        val u = URI(s)
        val labels = u.host.split('.')
        val host = if (labels.size > 2) "***." + labels.takeLast(2).joinToString(".") else u.host
        "${u.scheme}://$host/***"
    }.getOrDefault("<invalid>")

    /** Вырезает из текста части ссылки, похожие на токен: сегменты пути и значения параметров. */
    private fun scrub(text: String, link: String): String {
        var out = text
        val u = runCatching { URI(link) }.getOrNull() ?: return out
        val secrets = mutableListOf<String>()
        u.rawPath?.split('/')?.let { secrets += it }
        u.rawQuery?.split('&')?.forEach { secrets += it.substringAfter('=') }
        u.rawUserInfo?.let { secrets += it.split(':') }
        u.host?.split('.')?.dropLast(2)?.let { secrets += it } // поддомены (токен может быть там)
        secrets.flatMap { listOf(it, runCatching { java.net.URLDecoder.decode(it, "UTF-8") }.getOrDefault(it)) }
            .filter { it.length >= 4 }
            .sortedByDescending { it.length }
            .forEach { out = out.replace(it, "***") }
        return out
    }

    /**
     * {"ok":true,"state":"CONNECTED","ip":"1.2.3.4","error":null, ...}
     * ip/ip_at/ip_ms — последняя успешная проверка (без нового запроса).
     * proxy и rotate_url — только в маскированном виде.
     */
    private fun reply(
        ctx: Context,
        ok: Boolean,
        error: String? = null,
        extra: JSONObject.() -> Unit = {},
    ): String {
        val snap = VpnState.current
        val proxyMasked = proxyOrNull(ctx)?.masked
        val rotateMasked = runCatching { ConfigStore.loadRotateUrl(ctx) }.getOrNull()?.let { maskUrl(it) }
        return JSONObject()
            .put("ok", ok)
            .put("state", snap.state.name)
            .put("ip", snap.ip ?: JSONObject.NULL)
            .put("error", error ?: snap.error ?: JSONObject.NULL)
            .put("ip_at", if (snap.ipAt > 0) Instant.ofEpochMilli(snap.ipAt).toString() else JSONObject.NULL)
            .put("ip_ms", if (snap.ipAt > 0) snap.ipMs else JSONObject.NULL)
            .put("enabled", ConfigStore.isEnabled(ctx))
            .put("proxy", proxyMasked ?: JSONObject.NULL)
            .put("rotate_url", rotateMasked ?: JSONObject.NULL)
            .put("rotate_mode", if (ConfigStore.isRotateViaProxy(ctx)) "proxy" else "direct")
            .apply(extra)
            .toString()
    }

    // Таблиц и файлов нет. Методы всё равно доступны любому приложению (provider exported),
    // поэтому в каждом — та же проверка uid, а потом пустой ответ.
    override fun query(u: Uri, p: Array<String>?, s: String?, a: Array<String>?, o: String?): Cursor? {
        enforceCaller(); return null
    }
    override fun insert(uri: Uri, values: ContentValues?): Uri? {
        enforceCaller(); return null
    }
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<String>?): Int {
        enforceCaller(); return 0
    }
    override fun delete(uri: Uri, s: String?, a: Array<String>?): Int {
        enforceCaller(); return 0
    }
    // openAssetFile/openTypedAssetFile по умолчанию сводятся к openFile.
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        enforceCaller(); throw FileNotFoundException("файлов нет")
    }
    // getType по контракту Android доступен всем без разрешений; ничего не раскрывает.
    override fun getType(uri: Uri): String? = null
}
