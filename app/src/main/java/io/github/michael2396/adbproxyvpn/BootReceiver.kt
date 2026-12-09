package io.github.michael2396.adbproxyvpn

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.util.Log

/**
 * After a reboot (BOOT_COMPLETED) and after an APK update (MY_PACKAGE_REPLACED: install -r
 * kills the process and the VPN) it brings the VPN back, if the operator left it on (enabled).
 *
 * Why a foreground service may be started here: both events are exempt from the ban on
 * starting an FGS from the background (developer.android.com, "Exemptions from background
 * start restrictions"). Android 15+ forbids only the types dataSync, camera, mediaPlayback,
 * phoneCall, mediaProjection and microphone from BOOT_COMPLETED; our systemExempted is not listed.
 *
 * BOOT_COMPLETED arrives after the first unlock. By then both SharedPreferences and the
 * Keystore key are available (LOCKED_BOOT_COMPLETED would come earlier, when they are not).
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED &&
            intent.action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) return
        val tag = ProxyVpnService.TAG
        if (!ConfigStore.isEnabled(ctx) || !ConfigStore.hasProxy(ctx)) {
            Log.i(tag, "${intent.action}: the VPN is off by the operator's choice, not starting it")
            return
        }
        if (VpnService.prepare(ctx) != null) {
            VpnState.set(State.NO_CONSENT, Code.NO_CONSENT, "no VPN consent after ${intent.action}")
            return
        }
        Log.i(tag, "${intent.action}: starting the VPN")
        try {
            ctx.startForegroundService(Intent(ctx, ProxyVpnService::class.java))
        } catch (e: Exception) {
            Log.e(tag, "${intent.action}: could not start the service: ${e.javaClass.name}: ${e.message}")
            VpnState.set(State.ERROR, Code.FGS_START_DENIED, "start after ${intent.action} was denied: ${e.javaClass.simpleName}")
        }
    }
}
