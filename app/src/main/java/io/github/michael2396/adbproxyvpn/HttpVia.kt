package io.github.michael2396.adbproxyvpn

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Минимальный HTTP(S) GET — напрямую или через нашу прокси.
 *
 * Почему не HttpURLConnection: для SOCKS он берёт логин/пароль из глобального
 * java.net.Authenticator и может резолвить имя сайта DNS-ом телефона — утечка DNS мимо прокси.
 * Здесь всё явно:
 *  - SOCKS5: в CONNECT передаём ИМЯ хоста (ATYP=3) — его резолвит прокси (как socks5h в curl);
 *  - HTTP-прокси: CONNECT host:port — имя тоже резолвит прокси;
 *  - поверх туннеля — TLS с проверкой сертификата и имени хоста.
 * Наше приложение исключено из VPN, поэтому эти сокеты идут по обычной сети, не в tun.
 *
 * Запрос HTTP/1.0: сервер отвечает без chunked-кодирования и закрывает соединение —
 * тело = всё до конца потока. Редиректы не обрабатываются.
 */
object HttpVia {
    class Response(val code: Int, val body: String)

    /** Отказ на уровне прокси: недоступна, неверный логин/пароль, запрет соединения. */
    class ProxyException(message: String) : IOException(message)

    private const val MAX_BODY = 64 * 1024

    /**
     * Сторож общего времени запроса. soTimeout ограничивает только паузу между байтами:
     * сервер, отдающий по байту раз в несколько секунд, держал бы поток бесконечно.
     * Сторож закрывает сокет по дедлайну — все чтения/записи тут же падают с исключением.
     */
    private val watchdog = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "http-watchdog").apply { isDaemon = true }
    }

    /** timeoutMs — на каждую паузу; на весь запрос (с рукопожатиями) — 2 × timeoutMs. */
    fun get(url: URL, proxy: ProxyUrl?, timeoutMs: Int): Response {
        // URL.host у IPv6 — в скобках: [2001:db8::1]. Для сокетов, SOCKS и проверки сертификата — без.
        val host = url.host.removeSurrounding("[", "]")
        val port = if (url.port > 0) url.port else url.defaultPort
        val raw = Socket()
        val guard = watchdog.schedule({ runCatching { raw.close() } }, 2L * timeoutMs, TimeUnit.MILLISECONDS)
        var sock: Socket = raw
        try {
            if (proxy == null) {
                raw.connect(InetSocketAddress(host, port), timeoutMs)
            } else {
                openTunnel(raw, proxy, host, url.host, port, timeoutMs)
            }
            sock.soTimeout = timeoutMs
            if (url.protocol == "https") {
                val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
                val ssl = factory.createSocket(sock, host, port, true) as SSLSocket // host -> SNI
                sock = ssl
                ssl.startHandshake() // проверяет цепочку сертификатов
                // Имя хоста SSLSocket сам НЕ проверяет — делаем это явно.
                if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(host, ssl.session)) {
                    throw SSLPeerUnverifiedException("сертификат не соответствует $host")
                }
            }
            val hostHeader = if (port == url.defaultPort) url.host else "${url.host}:$port"
            val req = "GET ${url.file.ifEmpty { "/" }} HTTP/1.0\r\n" +
                "Host: $hostHeader\r\nUser-Agent: adb-proxy-vpn\r\nAccept: */*\r\nConnection: close\r\n\r\n"
            sock.getOutputStream().apply { write(req.toByteArray(Charsets.UTF_8)); flush() }

            val text = String(readUpTo(sock.getInputStream(), MAX_BODY), Charsets.UTF_8)
            val code = text.substringBefore("\r\n").split(' ').getOrNull(1)?.toIntOrNull()
                ?: throw IOException("некорректный ответ HTTP")
            return Response(code, text.substringAfter("\r\n\r\n", ""))
        } finally {
            guard.cancel(false)
            sock.close()
        }
    }

    /** host — без скобок (для SOCKS), authority — как в URL (для HTTP CONNECT: [v6]:port). */
    private fun openTunnel(s: Socket, p: ProxyUrl, host: String, authority: String, port: Int, timeoutMs: Int) {
        try {
            // Адрес самой прокси резолвит система — это не утечка: прокси мы и так светим.
            s.connect(InetSocketAddress(p.host.removeSurrounding("[", "]"), p.port), timeoutMs)
        } catch (e: IOException) {
            throw ProxyException("прокси недоступна (${e.javaClass.simpleName})")
        }
        s.soTimeout = timeoutMs
        if (p.scheme == "socks5") socks5Connect(s, p, host, port) else httpConnect(s, p, authority, port)
    }

    /** SOCKS5 (RFC 1928) + вход по логину/паролю (RFC 1929). */
    private fun socks5Connect(s: Socket, p: ProxyUrl, host: String, port: Int) {
        // Чтение без буферизации: после рукопожатия поток отдаётся TLS, лишние байты терять нельзя.
        // Запись: каждое сообщение собираем целиком и отправляем ОДНИМ write() (send()).
        // Иначе каждый байт уходит отдельным TCP-пакетом, а простые серверы (microsocks)
        // читают сообщение одним recv() и получают его обрезанным.
        val out = s.getOutputStream()
        val inp = DataInputStream(s.getInputStream())
        fun send(build: DataOutputStream.() -> Unit) {
            val buf = java.io.ByteArrayOutputStream()
            DataOutputStream(buf).build()
            out.write(buf.toByteArray()); out.flush()
        }

        // 1. Приветствие: версия 5, один метод — 0x02 (логин/пароль).
        send { write(byteArrayOf(5, 1, 2)) }
        inp.readUnsignedByte()
        val method = inp.readUnsignedByte()
        if (method != 2) throw ProxyException("прокси не принимает вход по логину/паролю (метод $method)")

        // 2. Логин/пароль: 0x01, длина+логин, длина+пароль.
        val u = p.user.toByteArray(Charsets.UTF_8)
        val pw = p.pass.toByteArray(Charsets.UTF_8)
        if (u.size > 255 || pw.size > 255) throw ProxyException("логин или пароль длиннее 255 байт")
        send { write(1); write(u.size); write(u); write(pw.size); write(pw) }
        inp.readUnsignedByte()
        if (inp.readUnsignedByte() != 0) throw ProxyException("прокси: неверный логин или пароль")

        // 3. CONNECT. Имя — ATYP=3 (домен): его резолвит прокси, DNS не утекает.
        //    IP-адрес в URL — ATYP=1 (IPv4) / ATYP=4 (IPv6): резолвить нечего.
        //    Литерал разбираем без DNS: getByName() для строки-адреса в сеть не ходит.
        val isV4 = host.matches(Regex("\\d{1,3}(\\.\\d{1,3}){3}"))
        val isV6 = host.contains(':')
        send {
            write(byteArrayOf(5, 1, 0))
            if (isV4 || isV6) {
                val a = InetAddress.getByName(host).address
                write(if (a.size == 4) 1 else 4); write(a)
            } else {
                val h = host.toByteArray(Charsets.US_ASCII)
                if (h.isEmpty() || h.size > 255) throw ProxyException("имя хоста длиннее 255 байт")
                write(3); write(h.size); write(h)
            }
            writeShort(port)
        }
        inp.readUnsignedByte()
        val rep = inp.readUnsignedByte()
        if (rep != 0) throw ProxyException("прокси отклоняет соединения (SOCKS код $rep)")
        inp.readUnsignedByte() // зарезервировано
        val addrLen = when (inp.readUnsignedByte()) { 1 -> 4; 4 -> 16; 3 -> inp.readUnsignedByte(); else -> 0 }
        inp.readFully(ByteArray(addrLen + 2)) // адрес и порт, которые выбрала прокси, — не нужны
    }

    /** HTTP-прокси: CONNECT host:port + Basic-авторизация. */
    private fun httpConnect(s: Socket, p: ProxyUrl, host: String, port: Int) {
        val auth = Base64.getEncoder().encodeToString("${p.user}:${p.pass}".toByteArray(Charsets.UTF_8))
        val req = "CONNECT $host:$port HTTP/1.1\r\nHost: $host:$port\r\n" +
            "Proxy-Authorization: Basic $auth\r\n\r\n"
        s.getOutputStream().apply { write(req.toByteArray(Charsets.UTF_8)); flush() }
        // Читаем заголовки ответа по байту до пустой строки (дальше — уже TLS).
        val inp = s.getInputStream()
        val sb = StringBuilder()
        while (!sb.endsWith("\r\n\r\n")) {
            val b = inp.read()
            if (b < 0 || sb.length > 8192) throw ProxyException("прокси оборвала соединение")
            sb.append(b.toChar())
        }
        val code = sb.toString().substringBefore("\r\n").split(' ').getOrNull(1)?.toIntOrNull()
        when (code) {
            200 -> return
            407 -> throw ProxyException("прокси: неверный логин или пароль")
            else -> throw ProxyException("прокси отклоняет соединения (HTTP $code)")
        }
    }

    private fun readUpTo(inp: InputStream, max: Int): ByteArray {
        val buf = java.io.ByteArrayOutputStream()
        val chunk = ByteArray(8192)
        while (buf.size() < max) {
            val n = inp.read(chunk)
            if (n < 0) break
            buf.write(chunk, 0, minOf(n, max - buf.size()))
        }
        return buf.toByteArray()
    }
}
