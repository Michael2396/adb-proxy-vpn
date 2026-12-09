package io.github.michael2396.adbproxyvpn

import java.net.URI

/**
 * Hides the secret parts of a rotation link in what the app shows and logs. The link holds
 * the provider's token: in the path, in a parameter, in the login or in a subdomain.
 * Plain JVM code with no Android classes: tested in app/src/test (RedactTest).
 */
object Redact {
    /**
     * https://api.example.com/change?key=SECRET -> https:// + "***.example.com" + a masked path
     * Only the last two labels of the domain stay visible: a token can be in a subdomain too.
     */
    fun maskUrl(s: String): String = runCatching {
        val u = URI(s)
        val labels = u.host.split('.')
        val host = if (labels.size > 2) "***." + labels.takeLast(2).joinToString(".") else u.host
        "${u.scheme}://$host/***"
    }.getOrDefault("<invalid>")

    /**
     * Cuts out of the text every part of the link that may be a token: path segments,
     * parameter values, the fragment, the login and password, subdomains. Each part is cut in
     * its encoded and decoded form, in any letter case (a server may echo it in another case).
     * Parts shorter than 4 characters stay: cutting them would eat ordinary words.
     */
    fun scrub(text: String, link: String): String {
        var out = text
        val u = runCatching { URI(link) }.getOrNull() ?: return out
        val secrets = mutableListOf<String>()
        u.rawPath?.split('/')?.let { secrets += it }
        u.rawQuery?.split('&')?.forEach { secrets += it.substringAfter('=') }
        u.rawFragment?.let { secrets += it }
        u.rawUserInfo?.let { secrets += it.split(':') }
        u.host?.split('.')?.dropLast(2)?.let { secrets += it } // subdomains (the token may be there)
        secrets.flatMap { listOf(it, runCatching { java.net.URLDecoder.decode(it, "UTF-8") }.getOrDefault(it)) }
            .filter { it.length >= 4 }
            .sortedByDescending { it.length }
            .forEach { out = out.replace(it, "***", ignoreCase = true) }
        return out
    }
}
