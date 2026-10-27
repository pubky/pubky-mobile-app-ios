import Foundation
import Testing
@testable import PubkyApp

/// App-hosted: talks to the real Keychain of the test host (simulator or device).
@Suite(.serialized)
struct KeychainSessionStoreTests {
    private func makeStore() -> KeychainSessionStore {
        KeychainSessionStore(service: "app.pubky.mobile.session.tests", account: UUID().uuidString)
    }

    @Test func writeReadUpdateDelete() throws {
        let store = makeStore()
        defer { try? store.delete() }

        #expect(try store.read() == nil, "absent is nil, not an error")

        try store.write(StoredSession(pubky: "p1", sessionSecret: "s1"))
        #expect(try store.read() == .supported(StoredSession(pubky: "p1", sessionSecret: "s1")))

        try store.write(StoredSession(pubky: "p2", sessionSecret: "s2"))
        #expect(try store.read() == .supported(StoredSession(pubky: "p2", sessionSecret: "s2")), "second write updates in place")

        try store.delete()
        #expect(try store.read() == nil)
        try store.delete()
    }

    @Test func unsupportedRecordIsReportedNotOverwritten() throws {
        let store = makeStore()
        defer { try? store.delete() }

        let foreign = Data("{\"schema\":7,\"strategy\":\"grant\"}".utf8)
        let attributes: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: store.service,
            kSecAttrAccount as String: store.account,
            kSecValueData as String: foreign,
        ]
        #expect(SecItemAdd(attributes as CFDictionary, nil) == errSecSuccess)

        #expect(try store.read() == .unsupported(schema: 7, strategy: "grant"))
    }

    @Test func statusMapping() {
        #expect(KeychainSessionStore.map(errSecInteractionNotAllowed) == .interactionNotAllowed)
        #expect(KeychainSessionStore.map(errSecAuthFailed) == .unavailable(status: errSecAuthFailed))
    }
}
