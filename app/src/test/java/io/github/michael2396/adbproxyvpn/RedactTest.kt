package io.github.michael2396.adbproxyvpn

import org.junit.Assert.assertEquals
import org.junit.Test

/** Redact.maskUrl and Redact.scrub: the token of a rotation link must not survive in any form. */
class RedactTest {

    // ---------- maskUrl ----------

    @Test fun maskUrlHidesPathAndQuery() {
        assertEquals("https://***.example.com/***", Redact.maskUrl("https://api.example.com/change?key=SECRET"))
    }

    @Test fun maskUrlKeepsATwoLabelDomain() {
        assertEquals("http://example.com/***", Redact.maskUrl("http://example.com/change/TOKEN"))
    }

    @Test fun maskUrlHidesEverySubdomain() {
        assertEquals("https://***.example.com/***", Redact.maskUrl("https://tok123.api.example.com/"))
    }

    @Test fun maskUrlHidesLoginPasswordAndPort() {
        assertEquals("https://example.com/***", Redact.maskUrl("https://user:secret@example.com:8443/x"))
    }

    @Test fun maskUrlOfSomethingThatIsNotAUrl() {
        assertEquals("<invalid>", Redact.maskUrl(""))
        assertEquals("<invalid>", Redact.maskUrl("not a url"))
        assertEquals("<invalid>", Redact.maskUrl("just-text"))
    }

    // ---------- scrub ----------

    @Test fun scrubCutsPathSegmentsAndParameterValues() {
        val link = "https://api.example.com/v1/change/TOKEN12345?key=SECRETKEY&x=ab"
        assertEquals(
            "error for *** key *** at /v1/***, x=ab",
            Redact.scrub("error for TOKEN12345 key SECRETKEY at /v1/change, x=ab", link),
        )
    }

    @Test fun scrubCutsTheDecodedFormToo() {
        val link = "https://h.example.com/c?key=a%2Fb%2Bc"
        assertEquals("bad key *** and ***", Redact.scrub("bad key a/b+c and a%2Fb%2Bc", link))
    }

    @Test fun scrubCutsLoginAndPassword() {
        assertEquals("auth *** ***", Redact.scrub("auth user1 passw0rd", "https://user1:passw0rd@example.com/"))
    }

    @Test fun scrubCutsEverySubdomainButKeepsTheLastTwoLabels() {
        assertEquals(
            "host ***.***.example.com",
            Redact.scrub("host tok12345.apis.example.com", "https://tok12345.apis.example.com/x"),
        )
    }

    @Test fun scrubCutsTheFragment() {
        assertEquals("anchor ***", Redact.scrub("anchor TOKEN12345", "https://example.com/c#TOKEN12345"))
    }

    @Test fun scrubCutsAParameterWithoutAValueSign() {
        assertEquals("got ***", Redact.scrub("got TOKEN12345", "https://example.com/c?TOKEN12345"))
    }

    @Test fun scrubCutsAValueThatContainsAnEqualsSign() {
        assertEquals("got ***", Redact.scrub("got abc=defgh", "https://example.com/c?key=abc=defgh"))
    }

    @Test fun scrubIgnoresTheLetterCase() {
        val link = "https://example.com/c?key=AbCdEf12%2Fx"
        assertEquals("a *** b *** c ***", Redact.scrub("a abcdef12%2fx b ABCDEF12/X c AbCdEf12%2Fx", link))
    }

    @Test fun scrubReplacesTheLongerSecretFirst() {
        assertEquals("got ***", Redact.scrub("got abcdefgh", "https://example.com/abcd/abcdefgh"))
    }

    @Test fun scrubLeavesPartsShorterThanFourCharacters() {
        assertEquals("v1 ok abc", Redact.scrub("v1 ok abc", "https://example.com/v1/abc?k=xyz"))
    }

    @Test fun scrubWithALinkThatIsNotAUrlChangesNothing() {
        assertEquals("some text", Redact.scrub("some text", "not a url"))
    }

    @Test fun scrubOfTextWithoutSecretsChangesNothing() {
        assertEquals("HTTP 200 OK", Redact.scrub("HTTP 200 OK", "https://api.example.com/change/TOKEN12345"))
    }
}
