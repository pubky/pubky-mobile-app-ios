import Foundation
import Security

/// One `kSecClassGenericPassword` item, `kSecAttrAccessibleWhenUnlockedThisDeviceOnly`: the data never leaves this device
/// and is unreadable while the device is locked (which surfaces as `SessionStoreError.interactionNotAllowed`).
struct KeychainItem: Sendable {
    let service: String
    let account: String

    /// Nil when there is no item.
    func read() throws(SessionStoreError) -> Data? {
        var query = baseQuery
        query[kSecReturnData as String] = kCFBooleanTrue
        query[kSecMatchLimit as String] = kSecMatchLimitOne

        var item: CFTypeRef?
        let status = SecItemCopyMatching(query as CFDictionary, &item)
        switch status {
        case errSecSuccess:
            return item as? Data
        case errSecItemNotFound:
            return nil
        default:
            throw Self.map(status)
        }
    }

    func write(_ data: Data) throws(SessionStoreError) {
        var attributes = baseQuery
        attributes[kSecValueData as String] = data
        attributes[kSecAttrAccessible as String] = kSecAttrAccessibleWhenUnlockedThisDeviceOnly

        let addStatus = SecItemAdd(attributes as CFDictionary, nil)
        switch addStatus {
        case errSecSuccess:
            return
        case errSecDuplicateItem:
            let update: [String: Any] = [
                kSecValueData as String: data,
                kSecAttrAccessible as String: kSecAttrAccessibleWhenUnlockedThisDeviceOnly,
            ]
            let updateStatus = SecItemUpdate(baseQuery as CFDictionary, update as CFDictionary)
            guard updateStatus == errSecSuccess else { throw Self.map(updateStatus) }
        default:
            throw Self.map(addStatus)
        }
    }

    func delete() throws(SessionStoreError) {
        let status = SecItemDelete(baseQuery as CFDictionary)
        switch status {
        case errSecSuccess, errSecItemNotFound:
            return
        default:
            throw Self.map(status)
        }
    }

    private var baseQuery: [String: Any] {
        [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
        ]
    }

    static func map(_ status: OSStatus) -> SessionStoreError {
        status == errSecInteractionNotAllowed ? .interactionNotAllowed : .unavailable(status: status)
    }
}

/// Keychain-backed `SessionStore`.
struct KeychainSessionStore: SessionStore {
    let service: String
    let account: String
    private var item: KeychainItem { KeychainItem(service: service, account: account) }

    init(service: String = "app.pubky.mobile.session", account: String = "current") {
        self.service = service
        self.account = account
    }

    func read() throws(SessionStoreError) -> SessionRecord? {
        guard let data = try item.read() else { return nil }
        return SessionRecordCoding.decode(data)
    }

    func write(_ session: StoredSession) throws(SessionStoreError) {
        try item.write(try SessionRecordCoding.encode(session))
    }

    func delete() throws(SessionStoreError) {
        try item.delete()
    }

    static func map(_ status: OSStatus) -> SessionStoreError {
        KeychainItem.map(status)
    }
}
