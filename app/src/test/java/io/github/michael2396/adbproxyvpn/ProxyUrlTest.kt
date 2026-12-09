package io.github.michael2396.adbproxyvpn

import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** ProxyUrl.parse: what is accepted, what is refused and why, and that no error text holds the input. */
class ProxyUrlTest {

    private fun refused(input: String): String {
        try {
            ProxyUrl.parse(input)
        } catch (e: IllegalArgumentException) {
            return e.message ?: ""
        }
        fail("accepted, but must be refused")
        return ""
    }

    private fun assertRefused(input: String, piece: String) {
        val msg = refused(input)
        assertTrue("the message '$msg' must contain '$piece'", msg.contains(piece))
    }

    // ---------- accepted ----------

    @Test fun socks5WithEncodedPassword() {
        val p = ProxyUrl.parse("socks5://user:p%40ss@proxy.example.com:1080")
        assertEquals("socks5", p.scheme)
        assertEquals("proxy.example.com", p.host)
        assertEquals(1080, p.port)
        assertEquals("user", p.user)
        assertEquals("p@ss", p.pass)
        assertEquals("socks5://user:p%40ss@proxy.example.com:1080", p.raw)
    }

    @Test fun httpScheme() {
        assertEquals("http", ProxyUrl.parse("http://u:p@10.0.0.1:8080").scheme)
    }

    @Test fun schemeIsLowercasedAndSpacesAroundAreCut() {
        val p = ProxyUrl.parse("  SOCKS5://u:p@10.0.0.1:1080\n")
        assertEquals("socks5", p.scheme)
        assertEquals("SOCKS5://u:p@10.0.0.1:1080", p.raw)
    }

    @Test fun trailingSlashIsAllowed() {
        assertEquals(1080, ProxyUrl.parse("socks5://u:p@10.0.0.1:1080/").port)
    }

    @Test fun maskedHidesThePasswordOnly() {
        assertEquals("socks5://user:***@proxy.example.com:1080", ProxyUrl.parse("socks5://user:p%40ss@proxy.example.com:1080").masked)
    }

    @Test fun passwordIsSplitAtTheFirstColonBeforeDecoding() {
        assertEquals("a:b", ProxyUrl.parse("socks5://u:a:b@10.0.0.1:1").pass)
        val p = ProxyUrl.parse("socks5://us%3Aer:a%3Ab@10.0.0.1:1")
        assertEquals("us:er", p.user)
        assertEquals("a:b", p.pass)
    }

    @Test fun plusStaysPlusAndPercentBytesAreUtf8() {
        assertEquals("a+b", ProxyUrl.parse("socks5://u:a+b@10.0.0.1:1").pass)
        assertEquals("p'a&s:s@", ProxyUrl.parse("socks5://u:p%27a%26s%3As%40@10.0.0.1:1").pass)
        assertEquals("\u043f\u0430\u0440\u043e\u043b\u044c", ProxyUrl.parse("socks5://u:%D0%BF%D0%B0%D1%80%D0%BE%D0%BB%D1%8C@10.0.0.1:1").pass)
    }

    @Test fun portLimits() {
        assertEquals(1, ProxyUrl.parse("socks5://u:p@10.0.0.1:1").port)
        assertEquals(65535, ProxyUrl.parse("socks5://u:p@10.0.0.1:65535").port)
    }

    @Test fun hostIsLiteral() {
        assertTrue(ProxyUrl.parse("socks5://u:p@10.0.0.1:1").hostIsLiteral)
        assertTrue(ProxyUrl.parse("socks5://u:p@[2001:db8::1]:1").hostIsLiteral)
        assertFalse(ProxyUrl.parse("socks5://u:p@proxy.example.com:1").hostIsLiteral)
        assertFalse(ProxyUrl.parse("socks5://u:p@localhost:1").hostIsLiteral)
    }

    @Test fun ipv4WithoutLeadingZerosIsAccepted() {
        for (h in listOf("10.0.0.1", "0.0.0.0", "192.168.0.1", "100.200.30.40", "1.0.0.10")) {
            assertEquals(h, ProxyUrl.parse("socks5://u:p@$h:1080").host)
        }
    }

    // ---------- refused ----------

    @Test fun emptyAndNotAUrl() {
        assertRefused("", "empty string")
        assertRefused("   ", "empty string")
        assertRefused("socks5://u:p w@10.0.0.1:1", "not a URL")
        assertRefused("socks5://u:%zz@10.0.0.1:1", "not a URL")
    }

    @Test fun scheme() {
        assertRefused("https://u:p@10.0.0.1:1", "the scheme must be")
        assertRefused("socks4://u:p@10.0.0.1:1", "the scheme must be")
        assertRefused("u:p@10.0.0.1:1", "the scheme must be")
    }

    @Test fun host() {
        assertRefused("socks5://u:p@bad_host.example.com:1", "the host is missing or invalid")
        assertRefused("socks5://u:p@:1080", "the host is missing or invalid")
    }

    /** An '@' in the password that is not encoded: refused, for whatever reason the parser finds first. */
    @Test fun unencodedAtSignInThePassword() {
        refused("socks5://u:p@ss@10.0.0.1:1080")
    }

    @Test fun ipv4WithALeadingZero() {
        assertRefused("socks5://u:p@010.0.0.1:1080", "must not start with 0")
        assertRefused("socks5://u:p@1.02.3.4:1080", "must not start with 0")
        assertRefused("socks5://u:p@1.2.3.04:1080", "must not start with 0")
    }

    @Test fun port() {
        assertRefused("socks5://u:p@10.0.0.1", "the port is missing")
        assertRefused("socks5://u:p@10.0.0.1:0", "the port is missing")
        assertRefused("socks5://u:p@10.0.0.1:65536", "the port is missing")
    }

    @Test fun pathQueryFragment() {
        assertRefused("socks5://u:p@10.0.0.1:1/x", "unexpected path")
        assertRefused("socks5://u:p@10.0.0.1:1?a=b", "unexpected ?query")
        assertRefused("socks5://u:p@10.0.0.1:1#f", "unexpected ?query")
    }

    @Test fun loginAndPassword() {
        assertRefused("socks5://10.0.0.1:1", "a login and a password are required")
        assertRefused("socks5://user@10.0.0.1:1", "a login and a password are required")
        assertRefused("socks5://u:@10.0.0.1:1", "must not be empty")
        assertRefused("socks5://:p@10.0.0.1:1", "must not be empty")
    }

    @Test fun invalidUtf8AfterDecoding() {
        assertRefused("socks5://u:%FF@10.0.0.1:1", "not valid UTF-8")
    }

    /** The answer of set and the log carry these texts: the password must never be in them. */
    @Test fun errorTextsNeverContainTheInput() {
        val secret = "SeCrEtPw9"
        val bad = listOf(
            "https://u:$secret@10.0.0.1:1",
            "socks5://u:$secret@bad_host:1",
            "socks5://u:$secret@010.0.0.1:1",
            "socks5://u:$secret@10.0.0.1",
            "socks5://u:$secret@10.0.0.1:99999",
            "socks5://u:$secret@10.0.0.1:1/path",
            "socks5://u:$secret@10.0.0.1:1?q=1",
            "socks5://u:$secret @10.0.0.1:1",
            "socks5://u:$secret%zz@10.0.0.1:1",
            "socks5://u:$secret%FF@10.0.0.1:1",
            "socks5://$secret@10.0.0.1:1",
            "socks5://:$secret@10.0.0.1:1",
            "socks5://u:$secret@x@10.0.0.1:1",
        )
        for (input in bad) {
            val msg = refused(input)
            assertFalse("the error text holds the password: $msg", msg.contains(secret))
            assertFalse("the error text holds the login part: $msg", msg.contains("u:"))
        }
    }

    // ---------- withAddress ----------

    @Test fun withAddressKeepsTheEncodedLoginAndPassword() {
        val p = ProxyUrl.parse("socks5://us%40er:p%40ss@proxy.example.com:1080")
        val q = p.withAddress(InetAddress.getByAddress(byteArrayOf(10, 1, 2, 3)))
        assertEquals("socks5://us%40er:p%40ss@10.1.2.3:1080", q.raw)
        assertEquals("10.1.2.3", q.host)
        assertEquals("us@er", q.user)
        assertEquals("p@ss", q.pass)
        assertTrue(q.hostIsLiteral)
        // What withAddress builds must pass the same validation as an operator's input.
        assertEquals("10.1.2.3", ProxyUrl.parse(q.raw).host)
    }

    @Test fun withAddressPutsIpv6InBrackets() {
        val v6 = ByteArray(16).also { it[0] = 0x20; it[1] = 0x01; it[2] = 0x0d; it[3] = 0xb8.toByte(); it[15] = 1 }
        val q = ProxyUrl.parse("http://u:p@proxy.example.com:3128").withAddress(InetAddress.getByAddress(v6))
        assertEquals("http://u:p@[2001:db8:0:0:0:0:0:1]:3128", q.raw)
        assertTrue(q.hostIsLiteral)
        assertEquals(3128, ProxyUrl.parse(q.raw).port)
    }
}
