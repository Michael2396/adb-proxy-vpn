package io.github.michael2396.adbproxyvpn

import android.os.SystemClock
import java.io.IOException
import java.net.URL

/** The exit IP through the proxy: api.ipify.org, fallback ifconfig.me/ip. */
object IpCheck {
    private val SERVICES = listOf("https://api.ipify.org", "https://ifconfig.me/ip")
    private const val TIMEOUT_MS = 8000

    class Result(val ip: String, val ms: Long)

    /** Throws if both services fail. The messages contain no password. */
    fun check(proxy: ProxyUrl): Result {
        var last: Exception = IOException("no services")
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

    /** Error text for the state and the answer: a proxy refusal as is, anything else as the exception type. */
    fun describe(e: Throwable): String =
        if (e is HttpVia.ProxyException) e.message ?: "the proxy refuses connections"
        else "IP check failed: ${e.javaClass.simpleName}"

    /** Error code that goes with describe(). */
    fun code(e: Throwable): Code = if (e is HttpVia.ProxyException) e.code else Code.IP_CHECK_FAILED

    // No InetAddress.getByName: it could go to DNS. Only IPv4/IPv6 characters.
    private fun looksLikeIp(s: String) =
        s.length in 3..45 && (s.matches(Regex("[0-9.]+")) || s.matches(Regex("[0-9a-fA-F:]+")))
}
