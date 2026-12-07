import Testing
import UrlKotlin

@Suite("Url Swift Export Suite")
struct UrlExportTests {
    @Test("Default scheme ports and parser helpers")
    func parserHelpersWork() {
        #expect(defaultPort(scheme: "http") == 80)
        #expect(defaultPort(scheme: "https") == 443)
        #expect(defaultPort(scheme: "ws") == 80)
        #expect(defaultPort(scheme: "wss") == 443)
        #expect(defaultPort(scheme: "unknown") == nil)
        #expect(fastU16ToStr(value: 8080) == "8080")
        #expect(isUrlCodePoint(c: 0x61))
        #expect(isUrlCodePoint(codePoint: 0x1F600))
    }

    @Test("Url parsing, getters, setters, and query pairs work through Swift Export")
    func urlParseAndSettersWork() {
        let parsed = Url.Companion.shared.parse(input: "http://user@example.com:443/a/b?k=1#frag")
        #expect(parsed.isSuccess)
        guard let url = parsed.getOrNull() as? Url else {
            Issue.record("Expected Url from ParseResult")
            return
        }

        #expect(url.scheme() == "http")
        #expect(url.username() == "user")
        #expect(url.hostStr() == "example.com")
        #expect(url.port() == 443)
        #expect(url.path() == "/a/b")
        #expect(url.query() == "k=1")
        #expect(url.fragment() == "frag")

        #expect(url.setPassword(password: "secret").isSuccess)
        #expect(url.password() == "secret")
        #expect(url.hostStr() == "example.com")

        #expect(url.setScheme(scheme: "https").isSuccess)
        #expect(url.scheme() == "https")
        #expect(url.port() == nil)
        #expect(url.path() == "/a/b")
        #expect(url.query() == "k=1")
        #expect(url.fragment() == "frag")

        let queryMut = url.queryPairsMut()
        _ = queryMut.appendPair(key: "x", value: "hello world")
        _ = queryMut.finish()
        #expect(url.query() == "k=1&x=hello+world")
        #expect(url.fragment() == "frag")

        let comps = internalComponents(url: url)
        #expect(comps.schemeEnd == 5)
    }

    @Test("Host parsing, IDNA quirks, and PathSegmentsMut work through Swift Export")
    func hostIdnaAndPathSegmentsWork() {
        let idnaHost = Host.Companion.shared.parse(host: "☃.net")
        #expect(idnaHost.isSuccess)
        guard let host = idnaHost.getOrNull() as? Host else {
            Issue.record("Expected Host")
            return
        }
        #expect(host.description == "xn--n3h.net")

        let invalidV6 = Host.Companion.shared.parse(host: "[::zzzz]")
        #expect(invalidV6.isFailure)

        #expect(domainToAscii(domain: "😅.🙂") == "xn--j28h.xn--938h")
        #expect(domainToUnicode(domain: "xn--j28h.xn--938h") == "😅.🙂")
        #expect(domainToAscii(domain: "http://example.com") == "")

        let parsed = Url.Companion.shared.parse(input: "https://example.com/a/b")
        guard let url = parsed.getOrNull() as? Url,
              let segments = url.pathSegmentsMut().getOrNull() as? PathSegmentsMut else {
            Issue.record("Expected Url and PathSegmentsMut")
            return
        }
        _ = segments.push(segment: "c/d").push(segment: "e")
        #expect(url.path() == "/a/b/c%2Fd/e")
    }
}
