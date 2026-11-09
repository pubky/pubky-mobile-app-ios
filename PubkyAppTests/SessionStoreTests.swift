import Foundation
import Testing
@testable import PubkyApp

struct SessionRecordCodingTests {
    @Test func roundTripsSupportedRecord() throws {
        let session = StoredSession(pubky: "p", sessionSecret: "s")
        let data = try SessionRecordCoding.encode(session)
        #expect(String(decoding: data, as: UTF8.self) == "{\"pubky\":\"p\",\"schema\":1,\"sessionSecret\":\"s\",\"strategy\":\"grant\"}")
        #expect(SessionRecordCoding.decode(data) == .supported(session))
    }

    @Test func aCookieRecordIsLegacy() {
        var cookie = StoredSession(pubky: "p", sessionSecret: "p:c")
        cookie.strategy = StoredSession.cookieStrategy
        let written = Data("{\"schema\":1,\"strategy\":\"cookie\",\"pubky\":\"p\",\"sessionSecret\":\"p:c\"}".utf8)
        #expect(SessionRecordCoding.decode(written) == .legacyCookie(cookie))
    }

    @Test func unknownSchemaOrStrategyIsUnsupportedNotLost() {
        let newer = Data("{\"schema\":2,\"strategy\":\"grant\",\"pubky\":\"p\",\"sessionSecret\":\"s\"}".utf8)
        #expect(SessionRecordCoding.decode(newer) == .unsupported(schema: 2, strategy: "grant"))

        let unknown = Data("{\"schema\":1,\"strategy\":\"magic\",\"pubky\":\"p\",\"sessionSecret\":\"s\"}".utf8)
        #expect(SessionRecordCoding.decode(unknown) == .unsupported(schema: 1, strategy: "magic"))

        let garbage = Data("nope".utf8)
        #expect(SessionRecordCoding.decode(garbage) == .unsupported(schema: nil, strategy: nil))
    }
}

struct InMemorySessionStoreTests {
    @Test func writeReadDelete() throws {
        let store = InMemorySessionStore()
        #expect(try store.read() == nil)
        try store.write(StoredSession(pubky: "p", sessionSecret: "s"))
        #expect(try store.read() == .supported(StoredSession(pubky: "p", sessionSecret: "s")))
        try store.delete()
        #expect(try store.read() == nil)
        #expect(store.deleteCount == 1)
    }

    @Test func injectedErrorsFireOnce() throws {
        let store = InMemorySessionStore()
        store.failNextRead(with: .interactionNotAllowed)
        #expect(throws: SessionStoreError.interactionNotAllowed) { try store.read() }
        #expect(try store.read() == nil)
    }
}
