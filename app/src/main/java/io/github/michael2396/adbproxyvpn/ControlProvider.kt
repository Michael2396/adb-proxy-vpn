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
 * The control provider, driven over ADB:
 *   adb shell content call --uri content://io.github.michael2396.adbproxyvpn.ctl --method status
 *   adb shell content call --uri content://io.github.michael2396.adbproxyvpn.ctl --method set --arg 'socks5://u:p@h:1080'
 *
 * Why a ContentProvider: `content call` from adb shell calls call() synchronously and prints
 * the returned Bundle. That gives "command -> answer" with no UI and no sockets.
 *
 * The provider is exported (otherwise adb could not reach it), so EVERY entry point starts
 * with enforceCaller(): only uid 2000 (shell) and 0 (root) are let in.
 */
class ControlProvider : ContentProvider() {

    private companion object {
        const val TAG = ProxyVpnService.TAG
        const val SHELL_UID = 2000 // adb shell
        const val ROOT_UID = 0     // adb root / su
        /** A restart (up to 5 s) + start + IP check (2 services x 8 s), with a margin. */
        const val START_TIMEOUT_MS = ProxyVpnService.STOP_TIMEOUT_MS + 25_000L
        const val ROTATE_HTTP_TIMEOUT_MS = 15_000
        const val ROTATE_WAIT_MS = 60_000L
        const val ROTATE_POLL_MS = 2_000L
    }

    override fun onCreate() = true

    private fun enforceCaller() {
        val uid = Binder.getCallingUid()
        // uid = userId * 100000 + appId; compare the appId, so that shell works in a second profile too.
        val appId = uid % 100000
        if (appId != SHELL_UID && appId != ROOT_UID) {
            throw SecurityException("uid $uid is not allowed: only shell (2000) or root (0)")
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
                // Test commands exist only in the debug build (see app/src/debug/.../DebugHooks.kt).
                else -> DebugHooks.command(ctx, method)
                    ?: reply(ctx, ok = false, code = Code.UNKNOWN_COMMAND, error = "unknown command: $method")
            }
        } catch (e: Exception) {
            // Only the exception type goes out: a future exception that carries the input string
            // must not bring the password or token into the answer. Details go to the log.
            Log.e(TAG, "call($method) failed: ${e.javaClass.name}")
            reply(ctx, ok = false, code = Code.INTERNAL_ERROR, error = "internal error: ${e.javaClass.simpleName}")
        }
        return Bundle().apply { putString("json", json) }
    }

    // ---------- set / start / stop / remove ----------

    /** set: validate -> save encrypted -> turn the tunnel on or restart it. */
    private fun set(ctx: Context, arg: String?): String {
        val proxy = try {
            ProxyUrl.parse(arg ?: "")
        } catch (e: IllegalArgumentException) {
            // Nothing changes: neither the saved proxy nor a running tunnel.
            return reply(ctx, ok = false, code = Code.INVALID_PROXY_URL, error = "invalid proxy URL: ${e.message}")
        }
        // The process is exiting after an engine hang (up to 1.5 s): change nothing, let them retry.
        if (ProxyVpnService.dying) return dyingReply(ctx)
        ConfigStore.saveProxy(ctx, proxy.raw)
        Log.i(TAG, "set: saved proxy ${proxy.masked}")
        return start(ctx, restart = true)
    }

    private fun start(ctx: Context, restart: Boolean): String {
        // enabled=true in a dying process would report a VPN that is "on" but does not exist.
        if (ProxyVpnService.dying) return dyingReply(ctx)
        if (!ConfigStore.hasProxy(ctx)) {
            return reply(ctx, ok = false, code = Code.NO_PROXY, error = "no proxy is set: run set first")
        }
        // With the VPN off, check that the saved value can be used BEFORE enabled is set: the
        // Keystore may have lost the key (reset, data transfer), the file may be damaged, an
        // update may have made a stored URL invalid. A failed start must not turn the VPN on:
        // the service would keep the phone's traffic blocked (see ProxyVpnService.blockOrStop).
        // With the VPN already on the service decides: it keeps traffic blocked, tries the
        // Keystore again and reports the code.
        if (!ConfigStore.isEnabled(ctx)) {
            val url = loadProxyOrNull(ctx)
            if (url == null) {
                VpnState.set(State.ERROR, Code.PROXY_CORRUPT, ConfigStore.CORRUPT_MSG)
                return reply(ctx, ok = false, code = Code.PROXY_CORRUPT, error = ConfigStore.CORRUPT_MSG)
            }
            try {
                ProxyUrl.parse(url)
            } catch (e: IllegalArgumentException) {
                val msg = "the saved proxy URL is invalid: ${e.message}"
                VpnState.set(State.ERROR, Code.INVALID_PROXY_URL, msg)
                return reply(ctx, ok = false, code = Code.INVALID_PROXY_URL, error = msg)
            }
        }
        // "The operator wants the VPN on": BootReceiver uses this flag to bring the VPN back after
        // a reboot. It is set BEFORE the consent check on purpose: the operator's wish is kept, and
        // as soon as consent appears (appops), start or boot will bring the VPN up.
        ConfigStore.setEnabled(ctx, true)

        // prepare() != null -> there is no VPN consent, a dialog (or appops) is needed.
        if (VpnService.prepare(ctx) != null) {
            VpnState.set(State.NO_CONSENT, Code.NO_CONSENT, "no VPN consent")
            return reply(
                ctx, ok = false, code = Code.NO_CONSENT,
                error = "no VPN consent: run adb shell appops set io.github.michael2396.adbproxyvpn ACTIVATE_VPN allow " +
                    "or adb shell am start -n io.github.michael2396.adbproxyvpn/.ConsentActivity",
            )
        }

        // The number of the current attempt: we wait for the result of the NEXT one (onStartCommand
        // begins it), not for the verdict of the old engine, which may arrive while the command is
        // on its way.
        val gen0 = VpnState.current.gen
        VpnState.set(State.CONNECTING)
        val intent = Intent(ctx, ProxyVpnService::class.java)
        if (restart) intent.action = ProxyVpnService.ACTION_RESTART
        try {
            ctx.startForegroundService(intent)
        } catch (e: IllegalStateException) {
            // Android 12+: ForegroundServiceStartNotAllowedException (a subclass of IllegalStateException).
            VpnState.set(State.ERROR, Code.FGS_START_DENIED, "starting the service from the background was denied")
            return reply(
                ctx, ok = false, code = Code.FGS_START_DENIED,
                error = "${e.javaClass.simpleName}: start from the background was denied; " +
                    "fallback: adb shell am start -n io.github.michael2396.adbproxyvpn/.ConsentActivity",
            )
        }

        // Wait for the result of our own attempt: CONNECTED (the IP came through the proxy) / ERROR / ...
        // STOPPED/NO_CONSENT/ERROR without a new attempt is an answer too (the service refused at once).
        val deadline = SystemClock.elapsedRealtime() + START_TIMEOUT_MS
        while (SystemClock.elapsedRealtime() < deadline) {
            val cur = VpnState.current
            if (cur.gen > gen0 && cur.state != State.CONNECTING) break
            Thread.sleep(100) // a binder thread, not the main one: waiting here is fine
        }
        val snap = VpnState.current
        return when {
            snap.state == State.CONNECTED -> reply(ctx, ok = true)
            // The state explains the failure itself.
            snap.code != null -> reply(ctx, ok = false, code = snap.code, error = snap.error)
            // No verdict yet (for example the engine is still starting): ok=false must still carry a code.
            else -> reply(
                ctx, ok = false, code = Code.NOT_CONNECTED,
                error = "the tunnel is not connected yet (state ${snap.state}): poll status",
            )
        }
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
     * remove: turn the VPN off and delete the proxy and the rotation link.
     * The order matters: first stop (enabled=false, the tun is closed, the phone has direct
     * network again), then delete the data. enabled=false also keeps BootReceiver/START_STICKY
     * from bringing the VPN back.
     */
    private fun remove(ctx: Context): String {
        doStop(ctx)
        ConfigStore.clearAll(ctx)
        VpnState.clearIp()
        val state = VpnState.state
        if (state == State.CONNECTED || state == State.CONNECTING) {
            return reply(
                ctx, ok = false, code = Code.NOT_STOPPED,
                error = "the settings are deleted, but the tunnel did not stop in time (state $state): poll status",
            )
        }
        return reply(ctx, ok = true)
    }

    // ---------- ip ----------

    /** A fresh IP check through the proxy (the request comes from the app, around the tun). */
    private fun ip(ctx: Context): String {
        val proxy = proxyOrNull(ctx) ?: return noProxyReply(ctx)
        // The VPN is running -> the service does the check itself (it also updates CONNECTED/ERROR).
        // Otherwise (the VPN is off) check right here: through the proxy, around the tun.
        val r = ProxyVpnService.instance?.checkIpFromControl(START_TIMEOUT_MS)
            ?: runCatching { IpCheck.check(proxy) }.onSuccess { VpnState.setIp(it.ip, it.ms) }
        val e = r.exceptionOrNull()
        return reply(ctx, ok = r.isSuccess, code = e?.let { IpCheck.code(it) }, error = e?.let { IpCheck.describe(it) })
    }

    // ---------- rotation link ----------

    private fun rotateUrl(ctx: Context, arg: String?): String {
        val s = arg?.trim().orEmpty()
        val u = try { URI(s) } catch (e: Exception) { null }
        if (u == null || u.scheme?.lowercase() !in setOf("http", "https") || u.host.isNullOrEmpty()) {
            // The string itself does not go into the answer: it holds the token.
            return reply(
                ctx, ok = false, code = Code.INVALID_ROTATE_URL,
                error = "invalid rotation link: it must be http:// or https:// with a host",
            )
        }
        ConfigStore.saveRotateUrl(ctx, s)
        Log.i(TAG, "rotate-url saved: ${maskUrl(s)}")
        return reply(ctx, ok = true)
    }

    /** rotate-mode direct|proxy: how to open the rotation link. */
    private fun rotateMode(ctx: Context, arg: String?): String {
        when (arg?.trim()) {
            "direct" -> ConfigStore.setRotateViaProxy(ctx, false)
            "proxy" -> ConfigStore.setRotateViaProxy(ctx, true)
            else -> return reply(
                ctx, ok = false, code = Code.INVALID_ROTATE_MODE,
                error = "expected --arg direct or --arg proxy",
            )
        }
        return reply(ctx, ok = true)
    }

    /**
     * rotate: old IP -> GET the link -> poll the IP every 2 s for up to 60 s.
     * The tunnel is not restarted: the provider changes the exit IP on its side, and tun2proxy
     * opens a new connection to the proxy for every connection an app makes.
     */
    private fun rotate(ctx: Context): String {
        val t0 = SystemClock.elapsedRealtime()
        val link = try {
            ConfigStore.loadRotateUrl(ctx)
        } catch (e: Exception) {
            return reply(
                ctx, ok = false, code = Code.ROTATE_URL_CORRUPT,
                error = "the saved rotation link is damaged: run rotate-url again",
            )
        } ?: return reply(ctx, ok = false, code = Code.NO_ROTATE_URL, error = "no rotation link is set: run rotate-url first")
        val proxy = proxyOrNull(ctx) ?: return noProxyReply(ctx)

        val oldIp = runCatching { IpCheck.check(proxy).ip }.getOrNull()
        val via = if (ConfigStore.isRotateViaProxy(ctx)) proxy else null

        // GET the link. A provider error is returned as the HTTP code and a cut body, without the token.
        val resp = try {
            HttpVia.get(URL(link), via, ROTATE_HTTP_TIMEOUT_MS)
        } catch (e: Exception) {
            return reply(
                ctx, ok = false, code = Code.ROTATE_URL_UNREACHABLE,
                error = "the rotation link is unreachable: ${e.javaClass.simpleName}",
            ) {
                put("old_ip", oldIp ?: JSONObject.NULL)
            }
        }
        if (resp.code !in 200..299) {
            val body = scrub(resp.body, link).replace(Regex("\\s+"), " ").trim().take(200)
            return reply(
                ctx, ok = false, code = Code.ROTATE_HTTP_ERROR,
                error = "the provider answered HTTP ${resp.code}: $body",
            ) {
                put("old_ip", oldIp ?: JSONObject.NULL)
            }
        }

        // Wait for the new IP.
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
        val waitS = ROTATE_WAIT_MS / 1000
        val (code, error) = when {
            changed == true -> null to null
            newIp == null -> Code.ROTATE_NO_IP to "the proxy did not answer for $waitS s after the rotation"
            oldIp == null -> Code.ROTATE_OLD_IP_UNKNOWN to "the old IP is unknown, so the change cannot be confirmed"
            else -> Code.IP_UNCHANGED to "the IP did not change within $waitS s"
        }
        return reply(ctx, ok = changed == true, code = code, error = error) {
            put("old_ip", oldIp ?: JSONObject.NULL)
            put("new_ip", newIp ?: JSONObject.NULL)
            put("changed", changed ?: JSONObject.NULL)
            put("ms", SystemClock.elapsedRealtime() - t0)
        }
    }

    // ---------- helpers ----------

    private fun dyingReply(ctx: Context): String =
        reply(ctx, ok = false, code = Code.PROCESS_EXITING, error = ProxyVpnService.DYING_MSG)

    /** Why proxyOrNull() gave nothing: no proxy, one that cannot be decrypted, or one that fails validation. */
    private fun noProxyReply(ctx: Context): String {
        if (!ConfigStore.hasProxy(ctx)) {
            return reply(ctx, ok = false, code = Code.NO_PROXY, error = "no proxy is set: run set first")
        }
        // Only IllegalArgumentException: its messages come from ProxyUrl.parse. Any other
        // exception could carry the input in its message and must not reach the answer.
        val invalid = loadProxyOrNull(ctx)?.let {
            try { ProxyUrl.parse(it); null } catch (e: IllegalArgumentException) { e } catch (e: Exception) { null }
        }
        return if (invalid != null) {
            // The messages of ProxyUrl.parse are fixed texts: they never contain the URL.
            reply(ctx, ok = false, code = Code.INVALID_PROXY_URL, error = "the saved proxy URL is invalid: ${invalid.message}")
        } else {
            reply(ctx, ok = false, code = Code.PROXY_CORRUPT, error = ConfigStore.CORRUPT_MSG)
        }
    }

    private fun loadProxyOrNull(ctx: Context): String? =
        try { ConfigStore.loadProxy(ctx) } catch (e: Exception) {
            Log.e(TAG, "could not decrypt the proxy: ${e.javaClass.name}")
            null
        }

    private fun proxyOrNull(ctx: Context): ProxyUrl? =
        loadProxyOrNull(ctx)?.let { runCatching { ProxyUrl.parse(it) }.getOrNull() }

    /**
     * https://api.example.com/change?key=SECRET -> https:// + "***.example.com" + a masked path
     * Only the last two labels of the domain stay visible: a token can be in a subdomain too.
     */
    private fun maskUrl(s: String): String = runCatching {
        val u = URI(s)
        val labels = u.host.split('.')
        val host = if (labels.size > 2) "***." + labels.takeLast(2).joinToString(".") else u.host
        "${u.scheme}://$host/***"
    }.getOrDefault("<invalid>")

    /** Cuts out of the text every part of the link that may be a token: path segments and parameter values. */
    private fun scrub(text: String, link: String): String {
        var out = text
        val u = runCatching { URI(link) }.getOrNull() ?: return out
        val secrets = mutableListOf<String>()
        u.rawPath?.split('/')?.let { secrets += it }
        u.rawQuery?.split('&')?.forEach { secrets += it.substringAfter('=') }
        u.rawUserInfo?.let { secrets += it.split(':') }
        u.host?.split('.')?.dropLast(2)?.let { secrets += it } // subdomains (the token may be there)
        secrets.flatMap { listOf(it, runCatching { java.net.URLDecoder.decode(it, "UTF-8") }.getOrDefault(it)) }
            .filter { it.length >= 4 }
            .sortedByDescending { it.length }
            .forEach { out = out.replace(it, "***") }
        return out
    }

    /**
     * {"ok":true,"state":"CONNECTED","ip":"1.2.3.4","code":null,"error":null, ...}
     * code/error: the ones given by the command; if it gives none, the ones of the current
     * state (so `status` shows why the state is ERROR). They are always both set or both null.
     * ip/ip_at/ip_ms: the last successful check (no new request).
     * proxy and rotate_url: only masked.
     */
    private fun reply(
        ctx: Context,
        ok: Boolean,
        code: Code? = null,
        error: String? = null,
        extra: JSONObject.() -> Unit = {},
    ): String {
        val snap = VpnState.current
        val outCode = code ?: snap.code
        val outError = if (code != null) error else snap.error
        val proxyMasked = proxyOrNull(ctx)?.masked
        val rotateMasked = runCatching { ConfigStore.loadRotateUrl(ctx) }.getOrNull()?.let { maskUrl(it) }
        return JSONObject()
            .put("ok", ok)
            .put("state", snap.state.name)
            .put("ip", snap.ip ?: JSONObject.NULL)
            .put("code", outCode?.name ?: JSONObject.NULL)
            .put("error", outError ?: JSONObject.NULL)
            .put("ip_at", if (snap.ipAt > 0) Instant.ofEpochMilli(snap.ipAt).toString() else JSONObject.NULL)
            .put("ip_ms", if (snap.ipAt > 0) snap.ipMs else JSONObject.NULL)
            .put("enabled", ConfigStore.isEnabled(ctx))
            .put("proxy", proxyMasked ?: JSONObject.NULL)
            .put("rotate_url", rotateMasked ?: JSONObject.NULL)
            .put("rotate_mode", if (ConfigStore.isRotateViaProxy(ctx)) "proxy" else "direct")
            .apply(extra)
            .toString()
    }

    // There are no tables and no files. Still, any app can call these methods (the provider is
    // exported), so each one does the same uid check and then returns an empty answer.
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
    // openAssetFile/openTypedAssetFile fall back to openFile by default.
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        enforceCaller(); throw FileNotFoundException("this provider has no files")
    }
    // By Android's contract getType is open to everyone without permissions; it reveals nothing.
    override fun getType(uri: Uri): String? = null
}
