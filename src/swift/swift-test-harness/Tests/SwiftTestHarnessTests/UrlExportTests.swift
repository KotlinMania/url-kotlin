import Testing
import Url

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
    }
}
