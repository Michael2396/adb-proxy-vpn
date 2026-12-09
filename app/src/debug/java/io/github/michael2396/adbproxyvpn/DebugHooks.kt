package io.github.michael2396.adbproxyvpn

import android.util.Log

/**
 * ТОЛЬКО debug-сборка (app/src/debug). В release на этом месте app/src/release/.../DebugHooks.kt —
 * пустышка без команд и без строк, поэтому крючка в release-APK физически нет.
 *
 * Команда debug-hang имитирует зависший движок: следующий выход Tun2proxy.run() не завершает
 * поток "tun2proxy" — он засыпает навсегда. Для stopEngine() это выглядит ровно как run(),
 * не вышедший после stop(): поток жив, fd tun по-прежнему «занят» движком.
 * Нужна для теста: start -> debug-hang -> remove -> tun должен исчезнуть (процесс завершается).
 */
object DebugHooks {
    @Volatile private var hangArmed = false

    /** Команды пульта, которых нет в release. null — команда не наша. */
    fun command(method: String): String? = when (method) {
        "debug-hang" -> {
            hangArmed = true
            Log.w(ProxyVpnService.TAG, "debug-hang: следующий выход run() зависнет")
            """{"ok":true,"debug":"hang armed"}"""
        }
        else -> null
    }

    /** Вызывается в потоке движка сразу после выхода run(). */
    fun afterEngineRun() {
        if (!hangArmed) return
        hangArmed = false
        Log.w(ProxyVpnService.TAG, "debug-hang: поток движка завис (имитация)")
        while (true) {
            try { Thread.sleep(Long.MAX_VALUE) } catch (_: InterruptedException) { }
        }
    }
}
