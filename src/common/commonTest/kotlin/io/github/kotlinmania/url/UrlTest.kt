package io.github.kotlinmania.url

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UrlTest {
    @Test
    fun testRelative() {
        val base = Url.parse("sc://%C3%B1").getOrThrow()
        val url = base.join("/resources/testharness.js").getOrThrow()
        assertEquals("sc://%C3%B1/resources/testharness.js", url.asStr())
    }

    @Test
    fun testRelativeEmpty() {
        val base = Url.parse("sc://%C3%B1").getOrThrow()
        val url = base.join("").getOrThrow()
        assertEquals("sc://%C3%B1", url.asStr())
    }

    @Test
    fun testStripTrailingSpacesFromOpaquePath() {
        val url = Url.parse("data:space   ?query").getOrThrow()
        url.setQuery(null)
        assertEquals("data:space", url.asStr())

        val url2 = Url.parse("data:space   #hash").getOrThrow()
        url2.setFragment(null)
        assertEquals("data:space", url2.asStr())
    }

    @Test
    fun testSetEmptyHost() {
        val base = Url.parse("moz://foo:bar@servo/baz").getOrThrow()
        base.setUsername("").getOrThrow()
        assertEquals("moz://:bar@servo/baz", base.asStr())
        base.setHost(null).getOrThrow()
        assertEquals("moz:/baz", base.asStr())
        base.setHost("servo").getOrThrow()
        assertEquals("moz://servo/baz", base.asStr())

        val base2 = Url.parse("file://server/share/foo/bar").getOrThrow()
        base2.setHost(null).getOrThrow()
        assertEquals("file:///share/foo/bar", base2.asStr())

        val base3 = Url.parse("file://server/share/foo/bar").getOrThrow()
        base3.setHost("foo").getOrThrow()
        assertEquals("file://foo/share/foo/bar", base3.asStr())
    }

    @Test
    fun testSetEmptyUsernameAndPassword() {
        val base = Url.parse("moz://foo:bar@servo/baz").getOrThrow()
        base.setUsername("").getOrThrow()
        assertEquals("moz://:bar@servo/baz", base.asStr())

        base.setPassword("").getOrThrow()
        assertEquals("moz://servo/baz", base.asStr())

        base.setPassword(null).getOrThrow()
        assertEquals("moz://servo/baz", base.asStr())
    }

    @Test
    fun testSetEmptyPassword() {
        val base = Url.parse("moz://foo:bar@servo/baz").getOrThrow()

        base.setPassword("").getOrThrow()
        assertEquals("moz://foo@servo/baz", base.asStr())

        base.setPassword(null).getOrThrow()
        assertEquals("moz://foo@servo/baz", base.asStr())
    }

    @Test
    fun testSetEmptyQuery() {
        val base = Url.parse("moz://example.com/path?query").getOrThrow()
        base.setQuery("")
        assertEquals("moz://example.com/path?", base.asStr())

        base.setQuery(null)
        assertEquals("moz://example.com/path", base.asStr())
    }

    @Test
    fun fromStr() {
        val url = Url.parse("http://testing.com/this")
        assertTrue(url.isSuccess)
    }

    @Test
    fun parseWithParams() {
        val url =
            Url
                .parseWithParams(
                    "http://testing.com/this?dont=clobberme",
                    listOf(Pair("lang", "rust")),
                ).getOrThrow()

        assertEquals(
            "http://testing.com/this?dont=clobberme&lang=rust",
            url.asStr(),
        )
    }

    @Test
    fun issue124() {
        val url = Url.parse("file:a").getOrThrow()
        assertEquals("/a", url.path())

        val url2 = Url.parse("file:...").getOrThrow()
        assertEquals("/...", url2.path())

        val url3 = Url.parse("file:..").getOrThrow()
        assertEquals("/", url3.path())
    }

    @Test
    fun testEquality() {
        data class CheckEq(
            val a: Url,
            val b: Url,
        )

        fun url(s: String): Url {
            val rv = Url.parse(s).getOrThrow()
            assertEquals(rv, rv)
            return rv
        }

        // Same with default port
        val a = url("https://example.com/")
        val b = url("https://example.com:443/")
        assertEquals(a, b)

        // Different ports are not equal
        val c = url("http://example.com/")
        val d = url("http://example.com:8080/")
        assertNotEquals(c, d)

        // Different schemes
        val e = url("http://example.com/")
        val f = url("https://example.com/")
        assertNotEquals(e, f)

        // Different hosts
        val g = url("http://foo.com/")
        val h = url("http://bar.com/")
        assertNotEquals(g, h)

        // Missing path, same semantics
        val i = url("http://foo.com")
        val j = url("http://foo.com/")
        assertEquals(i, j)
    }

    @Test
    fun host() {
        fun assertHost(input: String, expectedHost: Host<String>?) {
            val url = Url.parse(input).getOrThrow()
            assertEquals(expectedHost, url.host())
        }

        assertHost("http://www.mozilla.org", Host.Domain("www.mozilla.org"))
        assertHost("http://1.35.33.49", Host.Ipv4("1.35.33.49"))
        assertHost("http://[2001:0db8:85a3:08d3:1319:8a2e:0370:7344]", Host.Ipv6("2001:0db8:85a3:08d3:1319:8a2e:0370:7344"))
        assertHost("http://[::]", Host.Ipv6("0000:0000:0000:0000:0000:0000:0000:0000"))
        assertHost("http://[::1]", Host.Ipv6("0000:0000:0000:0000:0000:0000:0000:0001"))
        assertHost("http://0x1.0X23.0x21.061", Host.Ipv4("1.35.33.49"))
        assertHost("http://0x1232131", Host.Ipv4("1.35.33.49"))
        assertHost("http://111", Host.Ipv4("0.0.0.111"))

        // Invalid hosts
        assertTrue(Url.parse("http://1.35.+33.49").isFailure)
        assertTrue(Url.parse("http://2..2.3").isFailure)
        assertTrue(Url.parse("http://42.0x1232131").isFailure)
        assertTrue(Url.parse("http://192.168.0.257").isFailure)
    }

    @Test
    fun hostSerialization() {
        val url = Url.parse("http://[0::2]").getOrThrow()
        assertEquals("[::2]", url.hostStr())

        val url2 = Url.parse("http://[0::ffff:0:2]").getOrThrow()
        assertEquals("[::ffff:0:2]", url2.hostStr())
    }

    @Test
    fun testSerialization() {
        val data =
            listOf(
                "http://example.com/" to "http://example.com/",
                "http://addslash.com" to "http://addslash.com/",
                "http://@emptyuser.com/" to "http://emptyuser.com/",
                "http://:@emptypass.com/" to "http://emptypass.com/",
                "http://user@user.com/" to "http://user@user.com/",
                "http://user:pass@userpass.com/" to "http://user:pass@userpass.com/",
                "http://slashquery.com/path/?q=something" to "http://slashquery.com/path/?q=something",
                "http://noslashquery.com/path?q=something" to "http://noslashquery.com/path?q=something",
            )
        for ((input, result) in data) {
            val url = Url.parse(input).getOrThrow()
            assertEquals(result, url.asStr())
        }
    }

    @Test
    fun issue61() {
        val url = Url.parse("http://mozilla.org").getOrThrow()
        url.setScheme("https").getOrThrow()
        assertNull(url.port())
        assertEquals(443, url.portOrKnownDefault())
    }

    @Test
    fun issue197() {
        val url = Url.fromFilePath("/").getOrThrow()
        assertEquals(
            Url.parse("file:///").getOrThrow(),
            url,
        )
        url
            .pathSegmentsMut()
            .getOrThrow()
            .popIfEmpty()
    }

    @Test
    fun issue241() {
        assertTrue(Url.parse("mailto:").getOrThrow().cannotBeABase())
    }

    @Test
    fun appendTrailingSlash() {
        val url = Url.parse("http://localhost:6767/foo/bar?a=b").getOrThrow()
        url.pathSegmentsMut().getOrThrow().push("")
        assertEquals("http://localhost:6767/foo/bar/?a=b", url.toString())
    }

    @Test
    fun extendQueryPairsThenMutate() {
        val url = Url.parse("http://localhost:6767/foo/bar").getOrThrow()
        url.queryPairsMut().extendPairs(listOf("auth" to "my-token"))
        assertEquals("http://localhost:6767/foo/bar?auth=my-token", url.toString())

        url.pathSegmentsMut().getOrThrow().push("some_other_path")
        assertEquals("http://localhost:6767/foo/bar/some_other_path?auth=my-token", url.toString())
    }

    @Test
    fun appendEmptySegmentThenMutate() {
        val url = Url.parse("http://localhost:6767/foo/bar?a=b").getOrThrow()
        url.pathSegmentsMut().getOrThrow().push("")
        url.pathSegmentsMut().getOrThrow().pop()
        assertEquals("http://localhost:6767/foo/bar?a=b", url.toString())
    }

    @Test
    fun testSetHost() {
        val url = Url.parse("https://example.net/hello").getOrThrow()
        url.setHost("foo.com").getOrThrow()
        assertEquals("https://foo.com/hello", url.asStr())
        assertTrue(url.setHost(null).isFailure)
        assertEquals("https://foo.com/hello", url.asStr())
        assertTrue(url.setHost("").isFailure)
        assertEquals("https://foo.com/hello", url.asStr())

        val url2 = Url.parse("foobar://example.net/hello").getOrThrow()
        url2.setHost(null).getOrThrow()
        assertEquals("foobar:/hello", url2.asStr())
    }

    @Test
    fun testNoBaseUrl() {
        val noBaseUrl = Url.parse("mailto:test@example.net").getOrThrow()

        assertTrue(noBaseUrl.cannotBeABase())
        assertNull(noBaseUrl.pathSegments())
        assertTrue(noBaseUrl.pathSegmentsMut().isFailure)
        assertTrue(noBaseUrl.setHost("foo").isFailure)

        noBaseUrl.setPath("/foo")
        // Opaque URL paths are percent-encoded
        assertEquals("%2Ffoo", noBaseUrl.path())
    }

    @Test
    fun testDomain() {
        val url = Url.parse("https://127.0.0.1/").getOrThrow()
        assertNull(url.domain())

        val url2 = Url.parse("mailto:test@example.net").getOrThrow()
        assertNull(url2.domain())

        val url3 = Url.parse("https://example.com/").getOrThrow()
        assertEquals("example.com", url3.domain())
    }

    @Test
    fun testQuery() {
        val url = Url.parse("https://example.com/products?page=2#fragment").getOrThrow()
        assertEquals("page=2", url.query())
        val pairs = url.queryPairs()
        assertEquals("page" to "2", pairs.first())

        val url2 = Url.parse("https://example.com/products").getOrThrow()
        assertNull(url2.query())
        assertEquals(0, url2.queryPairs().size)

        val url3 = Url.parse("https://example.com/?country=espa%C3%B1ol").getOrThrow()
        assertEquals("country=espa%C3%B1ol", url3.query())
        val pairs3 = url3.queryPairs()
        assertEquals("country", pairs3.first().first)
        assertEquals("español", pairs3.first().second)

        val url4 = Url.parse("https://example.com/products?page=2&sort=desc").getOrThrow()
        assertEquals("page=2&sort=desc", url4.query())
        assertEquals(2, url4.queryPairs().size)
    }

    @Test
    fun testFragment() {
        val url = Url.parse("https://example.com/#fragment").getOrThrow()
        assertEquals("fragment", url.fragment())

        val url2 = Url.parse("https://example.com/").getOrThrow()
        assertNull(url2.fragment())
    }

    @Test
    fun testSetIpHost() {
        val url = Url.parse("http://example.com").getOrThrow()
        url.setIpHost("127.0.0.1").getOrThrow()
        assertEquals("127.0.0.1", url.hostStr())

        url.setIpHost("::1").getOrThrow()
        assertEquals("[::1]", url.hostStr())
    }

    @Test
    fun testNonSpecialPath() {
        val dbUrl = Url.parse("postgres://postgres@localhost/").getOrThrow()
        assertEquals("postgres://postgres@localhost/", dbUrl.asStr())

        dbUrl.setPath("diesel_foo")
        assertEquals("postgres://postgres@localhost/diesel_foo", dbUrl.asStr())
        assertEquals("/diesel_foo", dbUrl.path())
    }

    @Test
    fun testNonSpecialPath2() {
        val dbUrl = Url.parse("postgres://postgres@localhost/").getOrThrow()
        assertEquals("postgres://postgres@localhost/", dbUrl.asStr())

        dbUrl.setPath("")
        assertEquals("", dbUrl.path())
        assertEquals("postgres://postgres@localhost", dbUrl.asStr())

        dbUrl.setPath("foo")
        assertEquals("/foo", dbUrl.path())
        assertEquals("postgres://postgres@localhost/foo", dbUrl.asStr())

        dbUrl.setPath("/bar")
        assertEquals("/bar", dbUrl.path())
        assertEquals("postgres://postgres@localhost/bar", dbUrl.asStr())
    }

    @Test
    fun testNonSpecialPath3() {
        val dbUrl = Url.parse("postgres://postgres@localhost/").getOrThrow()
        assertEquals("postgres://postgres@localhost/", dbUrl.asStr())

        dbUrl.setPath("/")
        assertEquals("postgres://postgres@localhost/", dbUrl.asStr())
        assertEquals("/", dbUrl.path())

        dbUrl.setPath("/foo")
        assertEquals("postgres://postgres@localhost/foo", dbUrl.asStr())
        assertEquals("/foo", dbUrl.path())
    }

    @Test
    fun testSetSchemeToFileWithHost() {
        val url = Url.parse("http://localhost:6767/foo/bar").getOrThrow()
        val result = url.setScheme("file")
        assertEquals("http://localhost:6767/foo/bar", url.toString())
        assertTrue(result.isFailure)
    }

    @Test
    fun testSetSchemeEmptyErr() {
        val url = Url.parse("http://localhost:6767/foo/bar").getOrThrow()
        val result = url.setScheme("")
        assertEquals("http://localhost:6767/foo/bar", url.toString())
        assertTrue(result.isFailure)
    }

    @Test
    fun testSlicing() {
        data class ExpectedSlices(
            val full: String,
            val scheme: String = "",
            val username: String = "",
            val password: String = "",
            val host: String = "",
            val port: String = "",
            val path: String = "",
            val query: String = "",
            val fragment: String = "",
        )

        val data =
            listOf(
                ExpectedSlices(
                    full = "https://user:pass@domain.com:9742/path/file.ext?key=val&key2=val2#fragment",
                    scheme = "https",
                    username = "user",
                    password = "pass",
                    host = "domain.com",
                    port = "9742",
                    path = "/path/file.ext",
                    query = "key=val&key2=val2",
                    fragment = "fragment",
                ),
                ExpectedSlices(
                    full = "https://domain.com:9742/path/file.ext#fragment",
                    scheme = "https",
                    host = "domain.com",
                    port = "9742",
                    path = "/path/file.ext",
                    fragment = "fragment",
                ),
                ExpectedSlices(
                    full = "https://domain.com:9742/path/file.ext",
                    scheme = "https",
                    host = "domain.com",
                    port = "9742",
                    path = "/path/file.ext",
                ),
                ExpectedSlices(
                    full = "blob:blob-info",
                    scheme = "blob",
                    path = "blob-info",
                ),
            )

        for (expected in data) {
            val url = Url.parse(expected.full).getOrThrow()
            assertEquals(expected.full, url.slice(), "full slice for ${expected.full}")
            assertEquals(expected.scheme, url.slice(Position.BeforeScheme, Position.AfterScheme), "scheme for ${expected.full}")
            assertEquals(expected.host, url.slice(Position.BeforeHost, Position.AfterHost), "host for ${expected.full}")
            assertEquals(expected.port, url.slice(Position.BeforePort, Position.AfterPort), "port for ${expected.full}")
            assertEquals(expected.path, url.slice(Position.BeforePath, Position.AfterPath), "path for ${expected.full}")
            assertEquals(expected.query, url.slice(Position.BeforeQuery, Position.AfterQuery), "query for ${expected.full}")
            assertEquals(expected.fragment, url.slice(Position.BeforeFragment, Position.AfterFragment), "fragment for ${expected.full}")
        }
    }

    @Test
    fun testHasAuthority() {
        assertFalse(Url.parse("mailto:joe@example.com").getOrThrow().hasAuthority())
        assertFalse(Url.parse("unix:/run/foo.socket").getOrThrow().hasAuthority())
        assertTrue(Url.parse("file:///tmp/foo").getOrThrow().hasAuthority())
        assertTrue(Url.parse("http://example.com/tmp/foo").getOrThrow().hasAuthority())
    }

    @Test
    fun testAuthority() {
        assertEquals("", Url.parse("mailto:joe@example.com").getOrThrow().authority())
        assertEquals("", Url.parse("unix:/run/foo.socket").getOrThrow().authority())
        assertEquals("", Url.parse("file:///tmp/foo").getOrThrow().authority())
        assertEquals("example.com", Url.parse("http://example.com/tmp/foo").getOrThrow().authority())
        assertEquals("127.0.0.1", Url.parse("ftp://127.0.0.1:21/").getOrThrow().authority())
        assertEquals("user@127.0.0.1:2121", Url.parse("ftp://user@127.0.0.1:2121/").getOrThrow().authority())
        assertEquals("example.com", Url.parse("https://:@example.com/").getOrThrow().authority())
        assertEquals(":password@[::1]:8080", Url.parse("https://:password@[::1]:8080/").getOrThrow().authority())
    }

    @Test
    fun testFileWithDrive() {
        val s1 = "fIlE:p:?../"
        val url = Url.parse(s1).getOrThrow()
        assertEquals("file:///p:?../", url.toString())
        assertEquals("/p:", url.path())

        val testCases =
            listOf(
                "a" to "file:///p:/a",
                "" to "file:///p:?../",
                "?x" to "file:///p:?x",
                "." to "file:///p:/",
                ".." to "file:///p:/",
                "../" to "file:///p:/",
            )
        for (case in testCases) {
            val url2 = url.join(case.first).getOrThrow()
            assertEquals(case.second, url2.toString())
        }
    }

    @Test
    fun testFileWithDriveAndPath() {
        val s1 = "fIlE:p:/x|?../"
        val url = Url.parse(s1).getOrThrow()
        assertEquals("file:///p:/x|?../", url.toString())
        assertEquals("/p:/x|", url.path())
        val url2 = url.join("a").getOrThrow()
        assertEquals("file:///p:/a", url2.toString())
    }

    @Test
    fun popIfEmptyInBounds() {
        val url = Url.parse("m://").getOrThrow()
        val segments = url.pathSegmentsMut().getOrThrow()
        segments.popIfEmpty()
        segments.pop()
    }

    @Test
    fun pathBackslashFun() {
        val specialUrl = Url.parse("http://foobar.com").getOrThrow()
        specialUrl.pathSegmentsMut().getOrThrow().push("foo\\bar")
        assertEquals("http://foobar.com/foo%5Cbar", specialUrl.asStr())

        val nonspecialUrl = Url.parse("thing://foobar.com").getOrThrow()
        nonspecialUrl.pathSegmentsMut().getOrThrow().push("foo\\bar")
        assertEquals("thing://foobar.com/foo\\bar", nonspecialUrl.asStr())
    }

    @Test
    fun testOriginBlobEquality() {
        val origin = Url.parse("http://example.net/").getOrThrow().origin()
        val blobOrigin = Url.parse("blob:http://example.net/").getOrThrow().origin()
        assertEquals(origin, blobOrigin)
    }

    @Test
    fun testOriginOpaque() {
        assertFalse(Origin.newOpaque().isTuple())
        assertFalse(
            Url
                .parse("blob:malformed//")
                .getOrThrow()
                .origin()
                .isTuple(),
        )
    }

    @Test
    fun testLeadingDots() {
        assertEquals(Host.Domain(".org"), Host.parse(".org").getOrThrow())
        assertEquals(".", Url.parse("file://./foo").getOrThrow().domain())
    }

    @Test
    fun testSetHref() {
        val url = Url.parse("https://existing.url").getOrThrow()
        assertTrue(setHref(url, "mal//formed").isFailure)

        val result = setHref(url, "https://user:pass@domain.com:9742/path/file.ext?key=val&key2=val2#fragment")
        assertTrue(result.isSuccess)
        assertEquals(
            Url.parse("https://user:pass@domain.com:9742/path/file.ext?key=val&key2=val2#fragment").getOrThrow(),
            url,
        )
    }

    @Test
    fun testParseUrlWithSingleByteControlHost() {
        val input = "l://\u0001:"
        val url1 = Url.parse(input).getOrThrow()
        val url2 = Url.parse(url1.asStr()).getOrThrow()
        assertEquals(url2, url1)
    }

    @Test
    fun testNullHostWithLeadingEmptyPathSegment() {
        val url = Url.parse("m:/.//\\").getOrThrow()
        val encoded = url.asStr()
        val reparsed = Url.parse(encoded).getOrThrow()
        assertEquals(reparsed, url)
    }

    @Test
    fun testNewFilePaths() {
        val root = Url.fromFilePath("/").getOrThrow()
        assertEquals(Url.parse("file:///").getOrThrow(), root)
        val path = Url.fromFilePath("/foo/bar").getOrThrow()
        assertEquals(Url.parse("file:///foo/bar").getOrThrow(), path)
        assertTrue(Url.fromFilePath("relative").isFailure)

        val toPath = path.toFilePath().getOrThrow()
        assertEquals("/foo/bar", toPath)
    }

    @Test
    fun testNewDirectoryPaths() {
        val dir = Url.fromDirectoryPath("/foo/bar").getOrThrow()
        assertEquals(Url.parse("file:///foo/bar/").getOrThrow(), dir)
    }

    @Test
    fun testOriginAsciiSerialization() {
        assertEquals(
            "http://example.net",
            Url
                .parse("http://example.net/")
                .getOrThrow()
                .origin()
                .asciiSerialization(),
        )
        assertEquals(
            "http://example.net:8080",
            Url
                .parse("http://example.net:8080/")
                .getOrThrow()
                .origin()
                .asciiSerialization(),
        )
        assertEquals("null", Origin.newOpaque().asciiSerialization())
    }

    @Test
    fun testCountDigits() {
        assertEquals(1, countDigits(0))
        assertEquals(1, countDigits(1))
        assertEquals(1, countDigits(9))
        assertEquals(2, countDigits(10))
        assertEquals(2, countDigits(99))
        assertEquals(3, countDigits(100))
        assertEquals(4, countDigits(9999))
        assertEquals(5, countDigits(65535))
    }

    @Test
    fun testSlicingPositions() {
        val u = Url.parse("http://user:pass@example.com:8080/path/to?query#fragment").getOrThrow()
        assertEquals("http://user:pass@example.com:8080/path/to?query", u[Position.BeforeScheme, Position.AfterQuery])
        assertEquals("user:pass@example.com:8080", u[Position.BeforeUsername, Position.AfterPort])
        assertEquals("path/to", u[Position.BeforePath, Position.AfterPath].removePrefix("/"))
    }

    @Test
    fun testPathSegmentsExtend() {
        val u = Url.parse("https://github.com/").getOrThrow()
        u.pathSegmentsMut().getOrThrow().extend(listOf("servo", "rust-url", "issues", "188"))
        assertEquals("https://github.com/servo/rust-url/issues/188", u.asStr())
    }

    // Upstream `tests/unit.rs::size` asserts `std::mem::size_of::<Url>()`, which has no
    // cross-platform Kotlin equivalent; upstream `tests/wpt.rs` drives JSON WPT harness files
    // (`urltestdata.json` / `setters_tests.json`) via filesystem I/O not yet ported to commonTest.

    @Test
    fun testSetEmptyHostname() {
        val base = Url.parse("moz://foo@servo/baz").getOrThrow()
        val res = setHostname(base, "")
        assertTrue(res.isFailure)

        val base2 = Url.parse("moz://servo/baz").getOrThrow()
        setHostname(base2, "")
        assertEquals("moz:///baz", base2.asStr())
    }

    @Test
    fun newFilePaths() {
        assertTrue(Url.fromFilePath("relative").isFailure)
        assertTrue(Url.fromFilePath("../relative").isFailure)

        val u1 = Url.fromFilePath("/foo/bar").getOrThrow()
        assertEquals("file:///foo/bar", u1.asStr())
        assertEquals("/foo/bar", u1.toFilePath().getOrThrow())

        val u2 = Url.fromFilePath("/foo/ba%00r").getOrThrow()
        assertEquals("file:///foo/ba%2500r", u2.asStr())
        assertEquals("/foo/ba%00r", u2.toFilePath().getOrThrow())
    }

    // Upstream `tests/unit.rs::new_path_bad_utf8` requires raw non-UTF-8 Unix `OsStr::from_bytes`,
    // which Kotlin `String` cannot represent without UTF-8/UTF-16 decoding.

    @Test
    fun newPathWindowsFun() {
        val u = Url.fromFilePath("C:\\foo\\bar").getOrThrow()
        assertEquals("/C:/foo/bar", u.path())
        assertEquals("C:\\foo\\bar", u.toFilePath().getOrThrow())

        val canonical = Url.fromFilePath("\\\\?\\C:\\foo\\bar").getOrThrow()
        assertEquals("/C:/foo/bar", canonical.path())

        val pctDrive = Url.parse("file:///C%3A/foo/bar").getOrThrow()
        assertEquals("C:\\foo\\bar", pctDrive.toFilePath().getOrThrow())
    }

    @Test
    fun newDirectoryPaths() {
        assertTrue(Url.fromDirectoryPath("relative").isFailure)
        assertTrue(Url.fromDirectoryPath("../relative").isFailure)

        val unixDir = Url.fromDirectoryPath("/foo/bar").getOrThrow()
        assertNull(unixDir.host())
        assertEquals("/foo/bar/", unixDir.path())

        val winDir = Url.fromDirectoryPath("C:\\foo\\bar").getOrThrow()
        assertNull(winDir.host())
        assertEquals("/C:/foo/bar/", winDir.path())
    }

    @Test
    fun testIdna() {
        assertTrue(Url.parse("http://goșu.ro").isSuccess)
        assertEquals(
            Host.Domain("xn--n3h.net"),
            Url.parse("http://☃.net/").getOrThrow().host(),
        )
        assertTrue(Url.parse("https://r2---sn-huoa-cvhl.googlevideo.com/crossdomain.xml").isSuccess)
    }

    @Test
    fun testFormUrlencoded() {
        val pairs = listOf("foo" to "é&", "bar" to "", "foo" to "#")
        val encoded = FormUrlEncodedSerializer.new().extendPairs(pairs).finish()
        assertEquals("foo=%C3%A9%26&bar=&foo=%23", encoded)
        assertEquals(pairs, parseFormUrlencodedBytes(encoded.encodeToByteArray()))
    }

    @Test
    fun testFormSerialize() {
        val encoded =
            FormUrlEncodedSerializer
                .new()
                .appendPair("foo", "é&")
                .appendPair("bar", "")
                .appendPair("foo", "#")
                .appendKeyOnly("json")
                .finish()
        assertEquals("foo=%C3%A9%26&bar=&foo=%23&json", encoded)
    }

    @Test
    fun formUrlencodedEncodingOverride() {
        val encoded =
            FormUrlEncodedSerializer
                .new()
                .encodingOverride { s -> s.map { if (it in 'a'..'z') it.uppercaseChar() else it }.joinToString("") }
                .appendPair("foo", "bar")
                .appendKeyOnly("xml")
                .finish()
        assertEquals("FOO=BAR&XML", encoded)
    }

    @Test
    fun testOriginHash() {
        val origin1 = Url.parse("http://example.net/").getOrThrow().origin()
        val origin2 = Url.parse("http://example.net").getOrThrow().origin()
        assertEquals(origin1, origin2)
        assertEquals(origin1.hashCode(), origin2.hashCode())
    }

    @Test
    fun testOriginUnicodeSerialization() {
        val data =
            listOf(
                "http://😅.com" to "http://😅.com",
                "ftp://😅:🙂@🙂.com" to "ftp://🙂.com",
                "https://user@😅.com" to "https://😅.com",
                "http://😅.🙂:40" to "http://😅.🙂:40",
            )
        for ((unicodeUrl, expected) in data) {
            val origin = Url.parse(unicodeUrl).getOrThrow().origin()
            assertEquals(expected, origin.unicodeSerialization())
        }

        val asciiUrls =
            listOf(
                "http://example.net/",
                "http://example.net:80/",
                "http://example.net:81/",
                "https://example.net",
                "ftp://example.net",
                "file://example.net",
                "http://user:pass@example.net/",
                "http://127.0.0.1",
            )
        for (raw in asciiUrls) {
            val origin = Url.parse(raw).getOrThrow().origin()
            assertEquals(origin.asciiSerialization(), origin.unicodeSerialization())
        }
    }

    // Upstream `tests/unit.rs::test_socket_addrs` requires `std::net::ToSocketAddrs` OS DNS
    // resolution; here we verify the host and port/default-port extraction inputs.
    @Test
    fun testSocketAddrsComponents() {
        val u1 = Url.parse("https://127.0.0.1/").getOrThrow()
        assertEquals(Host.Ipv4("127.0.0.1"), u1.host())
        assertEquals(443, u1.portOrKnownDefault())

        val u2 = Url.parse("https://[::1]:9742/").getOrThrow()
        assertEquals(Host.Ipv6("0000:0000:0000:0000:0000:0000:0000:0001"), u2.host())
        assertEquals(9742, u2.portOrKnownDefault())
    }

    @Test
    fun testDomainEncodingQuirks() {
        val data =
            listOf(
                Triple("http://example.com", "", ""),
                Triple("😅.🙂", "xn--j28h.xn--938h", "😅.🙂"),
                Triple("example.com", "example.com", "example.com"),
                Triple("mailto:test@example.net", "", ""),
            )
        for ((input, expectedAscii, expectedUnicode) in data) {
            assertEquals(expectedAscii, domainToAscii(input))
            assertEquals(expectedUnicode, domainToUnicode(input))
        }
    }

    @Test
    fun testExposeInternals() {
        val url = Url.parse("https://example.com/path/file.ext?key=val&key2=val2#fragment").getOrThrow()
        val comps = internalComponents(url)
        assertEquals(5, comps.schemeEnd)
        assertEquals(8, comps.usernameEnd)
        assertEquals(8, comps.hostStart)
        assertEquals(19, comps.hostEnd)
        assertNull(comps.port)
        assertEquals(19, comps.pathStart)
        assertEquals(33, comps.queryStart)
        assertEquals(51, comps.fragmentStart)
    }

    @Test
    fun testWindowsUncPath() {
        val u1 = Url.fromFilePath("\\\\host\\share\\path\\file.txt").getOrThrow()
        assertEquals("file://host/share/path/file.txt", u1.asStr())

        val u2 = Url.fromFilePath("\\\\höst\\share\\path\\file.txt").getOrThrow()
        assertEquals("file://xn--hst-sna/share/path/file.txt", u2.asStr())

        val u3 = Url.fromFilePath("\\\\192.168.0.1\\share\\path\\file.txt").getOrThrow()
        assertEquals(Host.Ipv4("192.168.0.1"), u3.host())
        assertEquals("\\\\192.168.0.1\\share\\path\\file.txt", u3.toFilePath().getOrThrow())

        val u4 = Url.fromFilePath("\\\\?\\UNC\\host\\share\\path\\file.txt").getOrThrow()
        assertEquals("file://host/share/path/file.txt", u4.asStr())

        assertTrue(Url.fromFilePath("\\\\.\\some\\path\\file.txt").isFailure)
    }

    @Test
    fun testSyntaxViolationCallback() {
        var violation: SyntaxViolation? = null
        val url =
            Url
                .options()
                .syntaxViolationCallback { v -> violation = v }
                .parse("http:////mozilla.org:42")
                .getOrThrow()
        assertEquals(42, url.port())
        assertEquals(SyntaxViolation.ExpectedDoubleSlash, violation)
        assertEquals("expected //", violation?.errorDescription())
        assertEquals("expected //", violation?.toString())
    }

    @Test
    fun testSyntaxViolationCallbackReuse() {
        var violation: SyntaxViolation? = null
        val vfn: (SyntaxViolation) -> Unit = { s -> violation = s }

        val u1 =
            Url
                .options()
                .syntaxViolationCallback(vfn)
                .parse("http:////mozilla.org:42")
                .getOrThrow()
        assertEquals(42, u1.port())
        assertEquals(SyntaxViolation.ExpectedDoubleSlash, violation)

        violation = null
        val u2 =
            Url
                .options()
                .syntaxViolationCallback(vfn)
                .parse("http://mozilla.org\\path")
                .getOrThrow()
        assertEquals("/path", u2.path())
        assertEquals(SyntaxViolation.Backslash, violation)
    }

    @Test
    fun testSyntaxViolationCallbackTypes() {
        val data =
            listOf(
                Triple("http://mozilla.org/\\foo", SyntaxViolation.Backslash, "backslash"),
                Triple(
                    " http://mozilla.org",
                    SyntaxViolation.C0SpaceIgnored,
                    "leading or trailing control or space character are ignored in URLs",
                ),
                Triple(
                    "http://user:pass@mozilla.org",
                    SyntaxViolation.EmbeddedCredentials,
                    "embedding authentication information (username or password) in an URL is not recommended",
                ),
                Triple("http:///mozilla.org", SyntaxViolation.ExpectedDoubleSlash, "expected //"),
                Triple("file:/foo.txt", SyntaxViolation.ExpectedFileDoubleSlash, "expected // after file:"),
                Triple("http://mozilla.org/^", SyntaxViolation.NonUrlCodePoint, "non-URL code point"),
                Triple("http://mozilla.org/%1", SyntaxViolation.PercentDecode, "expected 2 hex digits after %"),
                Triple(
                    "http://mozilla.org\t/foo",
                    SyntaxViolation.TabOrNewlineIgnored,
                    "tabs or newlines are ignored in URLs",
                ),
            )
        for ((input, expectedViolation, expectedDesc) in data) {
            val violations = mutableListOf<SyntaxViolation>()
            val parsed = Url.options().syntaxViolationCallback { violations.add(it) }.parse(input)
            assertTrue(parsed.isSuccess, "Expected parse success for $input")
            assertTrue(expectedViolation in violations, "Expected $expectedViolation in $violations for $input")
            assertEquals(expectedDesc, expectedViolation.errorDescription())
        }
    }

    @Test
    fun testOptionsReuse() {
        val options = Url.options()
        val u1 = options.parse("http://example.com/1").getOrThrow()
        val u2 = options.parse("http://example.com/2").getOrThrow()
        assertEquals("/1", u1.path())
        assertEquals("/2", u2.path())
    }

    @Test
    fun testUrlFromFilePath() {
        val u = Url.fromFilePath("/tmp/test.txt").getOrThrow()
        assertEquals("file:///tmp/test.txt", u.asStr())
        assertEquals("/tmp/test.txt", u.toFilePath().getOrThrow())
    }

    @Test
    fun noPanic() {
        val url = Url.parse("arhttpsps:/.//eom/dae.com/\\\\t\\:").getOrThrow()
        assertTrue(setHostname(url, "//eom/datcom/\\\\t\\://eom/data.cs").isFailure)
        assertEquals("arhttpsps", url.scheme())
    }

    @Test
    fun testMakeRelative() {
        val base = Url.parse("http://example.com/a/b/c").getOrThrow()
        val target = Url.parse("http://example.com/a/d").getOrThrow()
        val rel = base.makeRelative(target)
        assertEquals("../d", rel)
    }

    @Test
    fun issue864() {
        val url = Url.parse("file://").getOrThrow()
        url.setPath("x")
        assertEquals("file:///x", url.asStr())
        assertEquals("/x", url.path())
    }

    @Test
    fun testPhaseBSetterOffsetsAndEncodingRegressions() {
        // Bug 1: setPassword shifts host/path/query/fragment offsets
        val u1 = Url.parse("http://user@example.com/path?q=1#frag").getOrThrow()
        u1.setPassword("p@ss").getOrThrow()
        assertEquals("http://user:p%40ss@example.com/path?q=1#frag", u1.asStr())
        assertEquals("example.com", u1.hostStr())
        assertEquals("/path", u1.path())
        assertEquals("q=1", u1.query())
        assertEquals("frag", u1.fragment())

        // Bug 2: setScheme shifts offsets and drops new default port
        val u2 = Url.parse("http://example.com:443/path?k=v#h").getOrThrow()
        u2.setScheme("https").getOrThrow()
        assertEquals("https://example.com/path?k=v#h", u2.asStr())
        assertNull(u2.port())
        assertEquals("example.com", u2.hostStr())
        assertEquals("/path", u2.path())
        assertEquals("k=v", u2.query())
        assertEquals("h", u2.fragment())

        // Bug 3: setIpHost stores HostInternal.Ipv4 (domain() == null) & setHost uses Host.parse
        val u3 = Url.parse("http://example.com/").getOrThrow()
        u3.setIpHost("127.0.0.1").getOrThrow()
        assertEquals(Host.Ipv4("127.0.0.1"), u3.host())
        assertNull(u3.domain())
        assertTrue(u3.setHost("[::zzzz]").isFailure)
        u3.setHost("☃.net").getOrThrow()
        assertEquals(Host.Domain("xn--n3h.net"), u3.host())

        // Bug 4: percent-encoding, dot-segment path normalization, port bounds, parseWithParams fragment
        val u4 = Url.parseWithParams("https://example.com/base#keep", listOf("a" to "1 2")).getOrThrow()
        assertEquals("https://example.com/base?a=1+2#keep", u4.asStr())
        assertEquals("keep", u4.fragment())
        u4.setPath("/a/b/../c?d#e f")
        assertEquals("/a/c%3Fd%23e%20f", u4.path())
        u4.setQuery("x=1 2#3")
        assertEquals("x=1%202%233", u4.query())
        u4.setFragment("sec 1<2>")
        assertEquals("sec%201%3C2%3E", u4.fragment())
        assertTrue(u4.setPort(65536).isFailure)
        assertTrue(u4.setPort(-1).isFailure)

        // Bug 5: IPv4 > Int.MAX_VALUE, trailing dot, underscore domain, invalid IPv6 rejected
        assertEquals(Host.Ipv4("255.255.255.255"), Host.parse("4294967295").getOrThrow())
        assertEquals(Host.Ipv4("127.0.0.1"), Host.parse("127.0.0.1.").getOrThrow())
        assertEquals(Host.Domain("foo_bar.example.com"), Host.parse("foo_bar.example.com").getOrThrow())
        assertTrue(Host.parse("[::zzzz]").isFailure)
        assertFalse(isValidIpv6("::zzzz"))

        // Bug 7: PathSegmentsMut push escapes /, ?, #, space and extend pops on ".."
        val u7 = Url.parse("https://example.com/a/b").getOrThrow()
        u7.pathSegmentsMut().getOrThrow().extend(listOf("..", "c/d?e#f g"))
        assertEquals("https://example.com/a/c%2Fd%3Fe%23f%20g", u7.asStr())

        // Bug 8: ASCII-only digits in port parser and supplementary code points in isUrlCodePoint
        assertTrue(Url.parse("http://example.com:١٢٣").isFailure)
        assertTrue(isUrlCodePoint(0x1F600))
        assertFalse(isUrlCodePoint(0x1FFFE))
    }

    @Test
    fun issue974() {
        val u = Url.parse("http://example.com:8000").getOrThrow()
        val ignored = setPort(u, "\u00009000")
        assertEquals(8000, u.port())
    }

    @Test
    fun serdeErrorMessage() {
        val res =
            io.github.kotlinmania.serdejson
                .fromStr("\"§invalid#+#*Ä\"", Url)
        assertTrue(res.isFailure)
        val err = res.exceptionOrNull()
        assertTrue(err != null)
        assertTrue(err.message.contains("relative URL without a base: \"§invalid#+#*Ä\""))
    }

    @Test
    fun serdeRoundtrip() {
        val u = Url.parse("https://example.com/path?foo=bar#frag").getOrThrow()
        val json =
            io.github.kotlinmania.serdejson
                .toStr(u)
                .getOrThrow()
        assertEquals("\"https://example.com/path?foo=bar#frag\"", json)
        val deserialized =
            io.github.kotlinmania.serdejson
                .fromStr(json, Url)
                .getOrThrow()
        assertEquals(u, deserialized)
    }
}
