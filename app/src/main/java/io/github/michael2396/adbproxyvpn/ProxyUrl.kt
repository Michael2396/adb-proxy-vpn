package io.github.michael2396.adbproxyvpn

import java.net.URI
import java.net.URISyntaxException

/**
 * Разобранная и проверенная строка прокси:
 *   socks5://user:pass@host:port   или   http://user:pass@host:port
 * Логин и пароль в строке — в URL-кодировке (p%40ss = p@ss).
 *
 * raw — исходная строка, её как есть получает tun2proxy (он раскодирует сам).
 * user/pass — раскодированные, понадобятся для команды ip (этап 5).
 *
 * Тексты ошибок НИКОГДА не содержат саму строку: в ней пароль.
 */
class ProxyUrl private constructor(
    val raw: String,
    val scheme: String,
    val host: String,
    val port: Int,
    val user: String,
    val pass: String,
) {
    /** socks5://user:***@host:port — для логов и ответа status. */
    val masked: String get() = "$scheme://$user:***@$host:$port"

    companion object {
        private val SCHEMES = setOf("socks5", "http")

        /** Бросает IllegalArgumentException с безопасным (без пароля) текстом. */
        fun parse(input: String): ProxyUrl {
            val s = input.trim()
            require(s.isNotEmpty()) { "пустая строка" }
            val u = try {
                URI(s)
            } catch (e: URISyntaxException) {
                throw IllegalArgumentException("строка не является URL (спецсимволы в логине/пароле нужно URL-кодировать)")
            }

            val scheme = u.scheme?.lowercase()
            require(scheme in SCHEMES) { "схема должна быть socks5:// или http://" }
            // Если хост невалиден (например, '_' в имени), URI кладёт всё в authority, а host = null.
            val host = u.host
            require(!host.isNullOrEmpty()) { "нет хоста или он некорректен" }
            require(u.port in 1..65535) { "нет порта или он вне 1..65535" }
            require(u.rawPath.isNullOrEmpty() || u.rawPath == "/") { "лишний путь после host:port" }
            require(u.rawQuery == null && u.rawFragment == null) { "лишние ?query или #fragment" }

            val info = u.rawUserInfo
            require(info != null && info.contains(':')) { "нужны логин и пароль: scheme://user:pass@host:port" }
            // Делим по первому ':' ДО раскодирования: закодированный %3A в пароле — часть пароля.
            val user = decode(info.substringBefore(':'))
            val pass = decode(info.substringAfter(':'))
            require(user.isNotEmpty() && pass.isNotEmpty()) { "логин и пароль не должны быть пустыми" }

            return ProxyUrl(s, scheme!!, host!!, u.port, user, pass)
        }

        /**
         * Percent-decoding, строго как в tun2proxy (percent_decode + decode_utf8):
         * %XX -> байт, остальное как есть ('+' — это '+', не пробел), затем байты — в UTF-8.
         * Невалидный UTF-8 (например, %FF) — ошибка, а не «символ-заменитель»:
         * иначе мы бы сохранили строку, которую tun2proxy отвергнет.
         */
        private fun decode(s: String): String {
            val bytes = java.io.ByteArrayOutputStream()
            var i = 0
            while (i < s.length) {
                if (s[i] == '%') {
                    val hi = if (i + 1 < s.length) Character.digit(s[i + 1], 16) else -1
                    val lo = if (i + 2 < s.length) Character.digit(s[i + 2], 16) else -1
                    require(hi >= 0 && lo >= 0) { "неверная URL-кодировка в логине или пароле" }
                    bytes.write(hi * 16 + lo)
                    i += 3
                } else {
                    // Кусок до следующего '%' — целиком в UTF-8 (так не рвём суррогатные пары).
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
                throw IllegalArgumentException("логин или пароль — не валидный UTF-8 после раскодирования")
            }
        }
    }
}
