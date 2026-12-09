package io.github.michael2396.adbproxyvpn.uidtest

import android.app.Activity
import android.app.Instrumentation
import android.content.ContentValues
import android.net.Uri
import android.os.Bundle
import android.os.Process

/**
 * Вызывает все входы ControlProvider из обычного приложения (свой uid, не shell/root)
 * и записывает, чем закончился каждый вызов:
 *   "SecurityException: ..."  — отказ (ожидаем для всех входов, кроме getType)
 *   "OK: ..."                 — провайдер ответил (для call/query/... это уязвимость)
 *   "<Другое>: ..."           — другая ошибка (тоже FAIL: до проверки uid не дошли)
 *
 * Результат печатает `am instrument -w` строками INSTRUMENTATION_RESULT: key=value.
 */
class ForeignCaller : Instrumentation() {

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        start() // -> onStart() в отдельном потоке инструментации
    }

    override fun onStart() {
        val out = Bundle()
        val uri = Uri.parse("content://io.github.michael2396.adbproxyvpn.ctl")
        val cr = context.contentResolver
        out.putInt("uid", Process.myUid())

        // Все команды пульта, включая тестовую debug-hang. Для set — заведомо безобидная строка:
        // если защита сломана, она хотя бы не уведёт трафик на реальный адрес.
        for (m in listOf("status", "set", "start", "stop", "remove", "ip",
                         "rotate-url", "rotate-mode", "rotate", "debug-hang", "no-such-method")) {
            val arg = when (m) {
                "set" -> "socks5://x:y@192.0.2.1:1080"   // 192.0.2.0/24 — адреса для документации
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
        // getType не защищён намеренно: его вызывает система при разборе Intent; он всегда null.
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
