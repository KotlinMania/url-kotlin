// port-lint: tests quirks.rs
package io.github.kotlinmania.url

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class QuirksTest {
    @Test
    fun testIsSpecialScheme() {
        assertTrue(Quirks.isSpecialScheme("http"))
        assertTrue(Quirks.isSpecialScheme("https"))
        assertTrue(Quirks.isSpecialScheme("ws"))
        assertTrue(Quirks.isSpecialScheme("wss"))
        assertTrue(Quirks.isSpecialScheme("ftp"))
        assertTrue(Quirks.isSpecialScheme("file"))
        assertFalse(Quirks.isSpecialScheme("mailto"))
        assertFalse(Quirks.isSpecialScheme("custom"))
    }

    @Test
    fun testDomainToAsciiAndUnicode() {
        assertEquals("example.com", domainToAscii("example.com"))
        assertEquals("example.com", domainToUnicode("example.com"))
        assertEquals("xn--j28h.xn--938h", domainToAscii("😅.🙂"))
        assertEquals("😅.🙂", domainToUnicode("😅.🙂"))
        assertEquals("😅.🙂", domainToUnicode("xn--j28h.xn--938h"))
        assertEquals("xn--n3h.net", domainToAscii("☃.net"))
        assertEquals("☃.net", domainToUnicode("xn--n3h.net"))
        assertEquals("", domainToAscii("http://example.com"))
        assertEquals("", domainToUnicode("http://example.com"))
        assertEquals("", domainToAscii("mailto:test@example.net"))
        assertEquals("", domainToUnicode("mailto:test@example.net"))
    }

    @Test
    fun testQuirksSetHostIpv6WithPortAndSetPortBounds() {
        val url = Url.parse("http://example.com/path").getOrThrow()
        assertTrue(setHost(url, "[::1]:8080").isSuccess)
        assertEquals("http://[::1]:8080/path", url.asStr())
        assertEquals("[::1]", url.hostStr())
        assertEquals(8080, url.port())

        assertTrue(setHost(url, "[::1]:80").isSuccess)
        assertEquals("http://[::1]/path", url.asStr())
        assertNull(url.port())

        assertTrue(setPort(url, "65535").isSuccess)
        assertEquals(65535, url.port())
        assertTrue(setPort(url, "65536").isFailure)
        assertTrue(setPort(url, "-1").isFailure)
        assertTrue(setPort(url, "٠123").isFailure)
        assertEquals(65535, url.port())
    }
}
