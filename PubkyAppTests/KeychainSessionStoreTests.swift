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

    /// The store sets no access group, so its record lands in the entitlements' first group. That must be the app's own
    /// group, never `pubky.shared`, which Pubky Ring and Bitkit can read.
    @Test func sessionRecordStaysOutOfTheSharedGroup() throws {
        let store = makeStore()
        defer { try? store.delete() }
        try store.write(StoredSession(pubky: "p", sessionSecret: "s"))

        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: store.service,
            kSecAttrAccount as String: store.account,
            kSecReturnAttributes as String: true,
            kSecMatchLimit as String: kSecMatchLimitOne,
        ]
        var result: CFTypeRef?
        #expect(SecItemCopyMatching(query as CFDictionary, &result) == errSecSuccess)
        let attributes = try #require(result as? [String: Any])
        let group = try #require(attributes[kSecAttrAccessGroup as String] as? String)
        #expect(!group.hasSuffix("pubky.shared"), "the session record is in \(group)")
        #expect(group.hasSuffix("app.pubky.mobile"), "the session record is in \(group)")
    }

    @Test func statusMapping() {
        #expect(KeychainSessionStore.map(errSecInteractionNotAllowed) == .interactionNotAllowed)
        #expect(KeychainSessionStore.map(errSecAuthFailed) == .unavailable(status: errSecAuthFailed))
    }
}
