package io.github.michael2396.adbproxyvpn

import android.util.Log

/**
 * Debug build ONLY (app/src/debug). In a release build app/src/release/.../DebugHooks.kt takes
 * its place: a stub with no commands and no strings, so the hook is physically absent from
 * the release APK.
 *
 * The debug-hang command simulates a hung engine: the next time Tun2proxy.run() returns, the
 * "tun2proxy" thread does not end but sleeps forever. To stopEngine() this looks exactly like
 * a run() that did not return after stop(): the thread is alive and still "holds" the tun fd.
 * Needed for the test: start -> debug-hang -> remove -> the tun must disappear (the process exits).
 *
 * The debug-slow-resolve command makes the next lookup of the proxy host name take 20 s, like
 * a slow DNS on a mobile network. Needed for the test: stop and set during the lookup must
 * work at once and must not end in "the engine hung".
 */
object DebugHooks {
    @Volatile private var hangArmed = false
    @Volatile private var slowArmed = false

    /** Control commands that do not exist in release. null means the command is not ours. */
    fun command(method: String): String? = when (method) {
        "debug-hang" -> {
            hangArmed = true
            Log.w(ProxyVpnService.TAG, "debug-hang: the next return of run() will hang")
            """{"ok":true,"code":null,"debug":"hang armed"}"""
        }
        "debug-slow-resolve" -> {
            slowArmed = true
            Log.w(ProxyVpnService.TAG, "debug-slow-resolve: the next lookup of the proxy host will take 20 s")
            """{"ok":true,"code":null,"debug":"slow resolve armed"}"""
        }
        else -> null
    }

    /** Called on the lookup thread before the proxy host name is resolved. */
    fun beforeResolve() {
        if (!slowArmed) return
        slowArmed = false
        Log.w(ProxyVpnService.TAG, "debug-slow-resolve: the lookup sleeps 20 s (simulated)")
        try { Thread.sleep(20_000) } catch (_: InterruptedException) { }
    }

    /** Called on the engine thread right after run() returns. */
    fun afterEngineRun() {
        if (!hangArmed) return
        hangArmed = false
        Log.w(ProxyVpnService.TAG, "debug-hang: the engine thread hangs (simulated)")
        while (true) {
            try { Thread.sleep(Long.MAX_VALUE) } catch (_: InterruptedException) { }
        }
    }
}
