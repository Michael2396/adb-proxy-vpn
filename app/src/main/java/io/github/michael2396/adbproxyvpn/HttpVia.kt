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
 * A minimal HTTP(S) GET, sent directly or through our proxy.
 *
 * Why not HttpURLConnection: for SOCKS it takes the login and password from the global
 * java.net.Authenticator, and it may resolve the site name with the phone's DNS, which leaks
 * DNS around the proxy. Here everything is explicit:
 *  - SOCKS5: CONNECT carries the host NAME (ATYP=3), so the proxy resolves it (like socks5h in curl);
 *  - HTTP proxy: CONNECT host:port, the proxy resolves the name too;
 *  - on top of the tunnel: TLS with certificate and host name verification.
 * Our app is excluded from the VPN, so these sockets use the normal network, not the tun.
 *
 * The request is HTTP/1.0: the server answers without chunked encoding and closes the
 * connection, so the body is everything up to the end of the stream. Redirects are not followed.
 */
object HttpVia {
    class Response(val code: Int, val body: String)

    /** A failure at the proxy itself: unreachable, wrong login or password, connection refused. */
    class ProxyException(val code: Code, message: String) : IOException(message)

    private const val MAX_BODY = 64 * 1024

    /**
     * A watchdog for the total time of a request. soTimeout limits only the pause between
     * bytes: a server that sends one byte every few seconds would hold the thread forever.
     * The watchdog closes the socket at the deadline, and every read or write fails at once.
     */
    private val watchdog = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "http-watchdog").apply { isDaemon = true }
    }

    /** timeoutMs is for each pause; the whole request (with handshakes) gets 2 x timeoutMs. */
    fun get(url: URL, proxy: ProxyUrl?, timeoutMs: Int): Response {
        // URL.host of an IPv6 address has brackets: [2001:db8::1]. Sockets, SOCKS and the certificate check need it without.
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
                ssl.startHandshake() // verifies the certificate chain
                // SSLSocket does NOT verify the host name itself, so we do it explicitly.
                if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(host, ssl.session)) {
                    throw SSLPeerUnverifiedException("the certificate does not match $host")
                }
            }
            val hostHeader = if (port == url.defaultPort) url.host else "${url.host}:$port"
            val req = "GET ${url.file.ifEmpty { "/" }} HTTP/1.0\r\n" +
                "Host: $hostHeader\r\nUser-Agent: adb-proxy-vpn\r\nAccept: */*\r\nConnection: close\r\n\r\n"
            sock.getOutputStream().apply { write(req.toByteArray(Charsets.UTF_8)); flush() }

            val text = String(readUpTo(sock.getInputStream(), MAX_BODY), Charsets.UTF_8)
            val code = text.substringBefore("\r\n").split(' ').getOrNull(1)?.toIntOrNull()
                ?: throw IOException("malformed HTTP response")
            return Response(code, text.substringAfter("\r\n\r\n", ""))
        } finally {
            guard.cancel(false)
            sock.close()
        }
    }

    /** host has no brackets (for SOCKS); authority is as in the URL (for HTTP CONNECT: [v6]:port). */
    private fun openTunnel(s: Socket, p: ProxyUrl, host: String, authority: String, port: Int, timeoutMs: Int) {
        try {
            // The system resolves the address of the proxy itself. This is not a leak: the proxy is known anyway.
            s.connect(InetSocketAddress(p.host.removeSurrounding("[", "]"), p.port), timeoutMs)
        } catch (e: IOException) {
            throw ProxyException(Code.PROXY_UNREACHABLE, "the proxy is unreachable (${e.javaClass.simpleName})")
        }
        s.soTimeout = timeoutMs
        if (p.scheme == "socks5") socks5Connect(s, p, host, port) else httpConnect(s, p, authority, port)
    }

    /** SOCKS5 (RFC 1928) with username/password authentication (RFC 1929). */
    private fun socks5Connect(s: Socket, p: ProxyUrl, host: String, port: Int) {
        // Reads are not buffered: after the handshake the stream goes to TLS, and no byte may be lost.
        // Writes: each message is built in full and sent with ONE write() (send()).
        // Otherwise every byte leaves as its own TCP packet, and simple servers (microsocks)
        // read a message with one recv() and get it cut short.
        val out = s.getOutputStream()
        val inp = DataInputStream(s.getInputStream())
        fun send(build: DataOutputStream.() -> Unit) {
            val buf = java.io.ByteArrayOutputStream()
            DataOutputStream(buf).build()
            out.write(buf.toByteArray()); out.flush()
        }

        // 1. Greeting: version 5, one method, 0x02 (username/password).
        send { write(byteArrayOf(5, 1, 2)) }
        inp.readUnsignedByte()
        val method = inp.readUnsignedByte()
        if (method != 2) throw ProxyException(Code.PROXY_AUTH_FAILED, "the proxy does not accept username/password authentication (method $method)")

        // 2. Login and password: 0x01, length + login, length + password.
        val u = p.user.toByteArray(Charsets.UTF_8)
        val pw = p.pass.toByteArray(Charsets.UTF_8)
        if (u.size > 255 || pw.size > 255) throw ProxyException(Code.PROXY_AUTH_FAILED, "the login or password is longer than 255 bytes")
        send { write(1); write(u.size); write(u); write(pw.size); write(pw) }
        inp.readUnsignedByte()
        if (inp.readUnsignedByte() != 0) throw ProxyException(Code.PROXY_AUTH_FAILED, "the proxy rejected the login or password")

        // 3. CONNECT. A name goes as ATYP=3 (domain): the proxy resolves it, DNS does not leak.
        //    An IP address in the URL goes as ATYP=1 (IPv4) / ATYP=4 (IPv6): nothing to resolve.
        //    The literal is parsed without DNS: getByName() does no network I/O for an address string.
        val isV4 = host.matches(Regex("\\d{1,3}(\\.\\d{1,3}){3}"))
        val isV6 = host.contains(':')
        send {
            write(byteArrayOf(5, 1, 0))
            if (isV4 || isV6) {
                val a = InetAddress.getByName(host).address
                write(if (a.size == 4) 1 else 4); write(a)
            } else {
                val h = host.toByteArray(Charsets.US_ASCII)
                if (h.isEmpty() || h.size > 255) throw ProxyException(Code.IP_CHECK_FAILED, "the host name is longer than 255 bytes")
                write(3); write(h.size); write(h)
            }
            writeShort(port)
        }
        inp.readUnsignedByte()
        val rep = inp.readUnsignedByte()
        if (rep != 0) throw ProxyException(Code.PROXY_REFUSED, "the proxy refuses connections (SOCKS code $rep)")
        inp.readUnsignedByte() // reserved
        val addrLen = when (inp.readUnsignedByte()) { 1 -> 4; 4 -> 16; 3 -> inp.readUnsignedByte(); else -> 0 }
        inp.readFully(ByteArray(addrLen + 2)) // the address and port chosen by the proxy: not needed
    }

    /** HTTP proxy: CONNECT host:port with Basic authorization. */
    private fun httpConnect(s: Socket, p: ProxyUrl, host: String, port: Int) {
        val auth = Base64.getEncoder().encodeToString("${p.user}:${p.pass}".toByteArray(Charsets.UTF_8))
        val req = "CONNECT $host:$port HTTP/1.1\r\nHost: $host:$port\r\n" +
            "Proxy-Authorization: Basic $auth\r\n\r\n"
        s.getOutputStream().apply { write(req.toByteArray(Charsets.UTF_8)); flush() }
        // Read the response headers byte by byte up to the empty line (TLS starts after it).
        val inp = s.getInputStream()
        val sb = StringBuilder()
        while (!sb.endsWith("\r\n\r\n")) {
            val b = inp.read()
            if (b < 0 || sb.length > 8192) throw ProxyException(Code.PROXY_REFUSED, "the proxy closed the connection")
            sb.append(b.toChar())
        }
        val code = sb.toString().substringBefore("\r\n").split(' ').getOrNull(1)?.toIntOrNull()
        when (code) {
            200 -> return
            407 -> throw ProxyException(Code.PROXY_AUTH_FAILED, "the proxy rejected the login or password")
            else -> throw ProxyException(Code.PROXY_REFUSED, "the proxy refuses connections (HTTP $code)")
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
