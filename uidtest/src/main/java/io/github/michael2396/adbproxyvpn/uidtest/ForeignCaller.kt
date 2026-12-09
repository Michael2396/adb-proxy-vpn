package io.github.michael2396.adbproxyvpn.uidtest

import android.app.Activity
import android.app.Instrumentation
import android.content.ContentValues
import android.net.Uri
import android.os.Bundle
import android.os.Process

/**
 * Calls all ControlProvider entry points from a normal app (its own uid, not shell/root)
 * and records how each call ended:
 *   "SecurityException: ..."  - refused (expected for all entry points except getType)
 *   "OK: ..."                 - the provider answered (for call/query/... this is a vulnerability)
 *   "<Other>: ..."            - another error (also FAIL: the uid check was not reached)
 *
 * `am instrument -w` prints the result as INSTRUMENTATION_RESULT: key=value lines.
 */
class ForeignCaller : Instrumentation() {

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        start() // -> onStart() in a separate instrumentation thread
    }

    override fun onStart() {
        val out = Bundle()
        val uri = Uri.parse("content://io.github.michael2396.adbproxyvpn.ctl")
        val cr = context.contentResolver
        out.putInt("uid", Process.myUid())

        // All control provider commands, including the test command debug-hang. For set - a clearly harmless string:
        // if the protection is broken, it at least will not send traffic to a real address.
        for (m in listOf("status", "set", "start", "stop", "remove", "ip",
                         "rotate-url", "rotate-mode", "rotate", "debug-hang", "no-such-method")) {
            val arg = when (m) {
                "set" -> "socks5://x:y@192.0.2.1:1080"   // 192.0.2.0/24 - addresses for documentation
                "rotate-url" -> "http://192.0.2.1/rotate"
                "rotate-mode" -> "proxy"
                else -> null
            }
            out.putString("call.$m", attempt { cr.call(uri, m, arg, null)?.getString("json") })
        }
        out.putString("query", attempt { cr.query(uri, null, null, null, null).use { "cursor=$it" } })
        out.putString("insert", attempt { cr.insert(uri, ContentValues()) })
        out.putString("update", attempt { cr.update(uri, ContentValues(), null, null) })
        out.putString("delete", attempt { cr.delete(uri, null, null) })
        out.putString("openFile", attempt { cr.openFileDescriptor(uri, "r").use { "fd=$it" } })
        // getType is not protected on purpose: the system calls it when it resolves an Intent; it is always null.
        out.putString("getType", attempt { cr.getType(uri) })

        finish(Activity.RESULT_OK, out)
    }

    private fun attempt(block: () -> Any?): String = try {
        "OK: " + block()
    } catch (e: SecurityException) {
        "SecurityException: ${e.message}"
    } catch (e: Exception) {
        "${e.javaClass.simpleName}: ${e.message}"
    }
}
