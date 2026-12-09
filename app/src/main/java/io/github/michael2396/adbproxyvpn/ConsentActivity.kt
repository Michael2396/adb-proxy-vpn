package io.github.michael2396.adbproxyvpn

import android.app.Activity
import android.content.Intent
import android.net.VpnService
import android.os.Bundle
import android.util.Log

/**
 * Прозрачная activity без UI: только выдаёт согласие на VPN через системный диалог.
 * VpnService.prepare() возвращает:
 *  - null — согласие уже есть, делать нечего;
 *  - Intent — диалог «Разрешить подключение к VPN?», его может показать только activity.
 *
 * VPN она НЕ запускает и флаг enabled НЕ трогает: activity exported (иначе её не открыть
 * через `adb shell am start`), а значит, её может открыть любое приложение. Включение —
 * только через ControlProvider (start/set), где проверяется uid.
 * Обычно не нужна: `appops set io.github.michael2396.adbproxyvpn ACTIVATE_VPN allow` даёт согласие без диалога.
 */
class ConsentActivity : Activity() {

    private companion object {
        const val REQ_VPN = 1
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) return // пересоздание (поворот) — диалог уже открыт
        val consent = VpnService.prepare(this)
        if (consent == null) {
            Log.i(ProxyVpnService.TAG, "Согласие на VPN уже есть")
            finish()
        } else {
            startActivityForResult(consent, REQ_VPN)
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        val granted = requestCode == REQ_VPN && resultCode == RESULT_OK
        Log.i(ProxyVpnService.TAG, if (granted) "Согласие на VPN получено" else "Согласие на VPN не получено")
        finish()
    }
}
