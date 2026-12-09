package io.github.michael2396.adbproxyvpn

import android.app.Activity
import android.content.Intent
import android.net.VpnService
import android.os.Bundle
import android.util.Log

/**
 * A transparent activity without UI: it only gets the VPN consent through the system dialog.
 * VpnService.prepare() returns:
 *  - null: consent is already given, nothing to do;
 *  - an Intent: the "Allow VPN connection?" dialog, which only an activity can show.
 *
 * It does NOT start the VPN and does NOT touch the enabled flag: the activity is exported
 * (otherwise `adb shell am start` could not open it), so any app can open it. The VPN is
 * turned on only through ControlProvider (start/set), which checks the uid.
 * Usually not needed: `appops set io.github.michael2396.adbproxyvpn ACTIVATE_VPN allow` gives consent without a dialog.
 */
class ConsentActivity : Activity() {

    private companion object {
        const val REQ_VPN = 1
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) return // recreated (rotation): the dialog is already open
        val consent = VpnService.prepare(this)
        if (consent == null) {
            Log.i(ProxyVpnService.TAG, "VPN consent is already given")
            finish()
        } else {
            startActivityForResult(consent, REQ_VPN)
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        val granted = requestCode == REQ_VPN && resultCode == RESULT_OK
        Log.i(ProxyVpnService.TAG, if (granted) "VPN consent granted" else "VPN consent not granted")
        finish()
    }
}
