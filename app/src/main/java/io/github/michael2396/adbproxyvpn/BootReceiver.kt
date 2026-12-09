package io.github.michael2396.adbproxyvpn

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.util.Log

/**
 * После перезагрузки (BOOT_COMPLETED) и после обновления APK (MY_PACKAGE_REPLACED — install -r
 * убивает процесс и VPN) поднимает VPN, если оператор оставил его включённым (enabled).
 *
 * Можно ли тут запускать foreground service: оба события — исключения из запрета запуска FGS
 * из фона (developer.android.com, «Exemptions from background start restrictions»).
 * Android 15+ запрещает из BOOT_COMPLETED только типы dataSync, camera, mediaPlayback,
 * phoneCall, mediaProjection, microphone; наш systemExempted в списке нет.
 *
 * BOOT_COMPLETED приходит после первой разблокировки — тогда доступны и SharedPreferences,
 * и ключ Keystore (LOCKED_BOOT_COMPLETED пришёл бы раньше, когда они ещё недоступны).
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED &&
            intent.action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) return
        val tag = ProxyVpnService.TAG
        if (!ConfigStore.isEnabled(ctx) || !ConfigStore.hasProxy(ctx)) {
            Log.i(tag, "${intent.action}: VPN выключен оператором — не поднимаем")
            return
        }
        if (VpnService.prepare(ctx) != null) {
            VpnState.set(State.NO_CONSENT, "нет согласия на VPN после ${intent.action}")
            return
        }
        Log.i(tag, "${intent.action}: поднимаем VPN")
        try {
            ctx.startForegroundService(Intent(ctx, ProxyVpnService::class.java))
        } catch (e: Exception) {
            Log.e(tag, "${intent.action}: не удалось запустить сервис: ${e.javaClass.name}: ${e.message}")
            VpnState.set(State.ERROR, "запуск после ${intent.action} запрещён: ${e.javaClass.simpleName}")
        }
    }
}
