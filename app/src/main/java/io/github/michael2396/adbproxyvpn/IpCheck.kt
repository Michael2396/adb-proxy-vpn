package io.github.michael2396.adbproxyvpn

import android.os.SystemClock
import java.io.IOException
import java.net.URL

/** Внешний IP через прокси: api.ipify.org, запасной — ifconfig.me/ip. */
object IpCheck {
    private val SERVICES = listOf("https://api.ipify.org", "https://ifconfig.me/ip")
    private const val TIMEOUT_MS = 8000

    class Result(val ip: String, val ms: Long)

    /** Бросает исключение, если оба сервиса недоступны. Сообщения — без пароля. */
    fun check(proxy: ProxyUrl): Result {
        var last: Exception = IOException("нет сервисов")
        for (u in SERVICES) {
            val t0 = SystemClock.elapsedRealtime()
            try {
                val r = HttpVia.get(URL(u), proxy, TIMEOUT_MS)
                val ip = r.body.trim()
                if (r.code == 200 && looksLikeIp(ip)) return Result(ip, SystemClock.elapsedRealtime() - t0)
                last = IOException("${URL(u).host}: HTTP ${r.code}")
            } catch (e: Exception) {
                last = e
            }
        }
        throw last
    }

    /** Текст ошибки для state/ответа: отказ прокси — как есть, остальное — тип исключения. */
    fun describe(e: Throwable): String =
        if (e is HttpVia.ProxyException) e.message ?: "прокси отклоняет соединения"
        else "проверка IP не удалась: ${e.javaClass.simpleName}"

    // Без InetAddress.getByName: он мог бы пойти в DNS. Только символы IPv4/IPv6.
    private fun looksLikeIp(s: String) =
        s.length in 3..45 && (s.matches(Regex("[0-9.]+")) || s.matches(Regex("[0-9a-fA-F:]+")))
}
