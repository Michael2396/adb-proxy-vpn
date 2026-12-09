package io.github.michael2396.adbproxyvpn

import java.net.URI
import java.net.URISyntaxException

/**
 * A parsed and validated proxy URL:
 *   socks5://user:pass@host:port   or   http://user:pass@host:port
 * The login and the password in the URL are URL-encoded (p%40ss = p@ss).
 *
 * raw is the original string; tun2proxy gets it as is (it decodes it itself).
 * user/pass are decoded; the IP check uses them.
 *
 * Error texts NEVER contain the URL itself: it holds the password.
 */
class ProxyUrl private constructor(
    val raw: String,
    val scheme: String,
    val host: String,
    val port: Int,
    val user: String,
    val pass: String,
) {
    /** socks5://user:***@host:port, for logs and for answers. */
    val masked: String get() = "$scheme://$user:***@$host:$port"

    /** The host is an IP address already (IPv4, or IPv6 in brackets): nothing to resolve. */
    val hostIsLiteral: Boolean get() = host.startsWith("[") || IPV4.matches(host)

    /**
     * The same proxy with the host replaced by its resolved address. The login and the
     * password are copied in their encoded form, exactly as the operator gave them.
     */
    fun withAddress(addr: java.net.InetAddress): ProxyUrl {
        val ip = addr.hostAddress!!.substringBefore('%') // an IPv6 zone id is not valid in a URL
        val h = if (addr is java.net.Inet6Address) "[$ip]" else ip
        val info = URI(raw).rawUserInfo
        return ProxyUrl("$scheme://$info@$h:$port", scheme, h, port, user, pass)
    }

    companion object {
        private val SCHEMES = setOf("socks5", "http")
        private val IPV4 = Regex("""\d{1,3}(\.\d{1,3}){3}""")
        private val LEADING_ZERO = Regex("""(^|\.)0\d""")

        /** Throws IllegalArgumentException with a safe text (no password in it). */
        fun parse(input: String): ProxyUrl {
            val s = input.trim()
            require(s.isNotEmpty()) { "empty string" }
            val u = try {
                URI(s)
            } catch (e: URISyntaxException) {
                throw IllegalArgumentException("not a URL (special characters in the login or password must be URL-encoded)")
            }

            val scheme = u.scheme?.lowercase()
            require(scheme in SCHEMES) { "the scheme must be socks5:// or http://" }
            // If the host is invalid (for example '_' in the name), URI puts everything into authority and host is null.
            val host = u.host
            require(!host.isNullOrEmpty()) { "the host is missing or invalid" }
            // 010.0.0.1: parsers disagree about a leading 0 (decimal, octal, or not an address
            // at all). The engine and the IP check must mean the same host.
            require(!IPV4.matches(host!!) || !LEADING_ZERO.containsMatchIn(host)) {
                "numbers in an IPv4 address must not start with 0"
            }
            require(u.port in 1..65535) { "the port is missing or outside 1..65535" }
            require(u.rawPath.isNullOrEmpty() || u.rawPath == "/") { "unexpected path after host:port" }
            require(u.rawQuery == null && u.rawFragment == null) { "unexpected ?query or #fragment" }

            val info = u.rawUserInfo
            require(info != null && info.contains(':')) { "a login and a password are required: scheme://user:pass@host:port" }
            // Split at the first ':' BEFORE decoding: an encoded %3A in the password is part of the password.
            val user = decode(info.substringBefore(':'))
            val pass = decode(info.substringAfter(':'))
            require(user.isNotEmpty() && pass.isNotEmpty()) { "the login and the password must not be empty" }

            return ProxyUrl(s, scheme!!, host!!, u.port, user, pass)
        }

        /**
         * Percent-decoding, exactly as tun2proxy does it (percent_decode + decode_utf8):
         * %XX -> a byte, everything else as is ('+' is '+', not a space), then the bytes as UTF-8.
         * Invalid UTF-8 (for example %FF) is an error, not a replacement character:
         * otherwise we would save a URL that tun2proxy rejects.
         */
        private fun decode(s: String): String {
            val bytes = java.io.ByteArrayOutputStream()
            var i = 0
            while (i < s.length) {
                if (s[i] == '%') {
                    val hi = if (i + 1 < s.length) Character.digit(s[i + 1], 16) else -1
                    val lo = if (i + 2 < s.length) Character.digit(s[i + 2], 16) else -1
                    require(hi >= 0 && lo >= 0) { "invalid URL-encoding in the login or password" }
                    bytes.write(hi * 16 + lo)
                    i += 3
                } else {
                    // The part up to the next '%' goes to UTF-8 as a whole (this keeps surrogate pairs together).
                    val end = s.indexOf('%', i).let { if (it < 0) s.length else it }
                    bytes.write(s.substring(i, end).toByteArray(Charsets.UTF_8))
                    i = end
                }
            }
            return try {
                Charsets.UTF_8.newDecoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                    .decode(java.nio.ByteBuffer.wrap(bytes.toByteArray()))
                    .toString()
            } catch (e: java.nio.charset.CharacterCodingException) {
                throw IllegalArgumentException("the login or password is not valid UTF-8 after decoding")
            }
        }
    }
}
