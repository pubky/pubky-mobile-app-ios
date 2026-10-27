import Foundation
import Security

/// Keychain-backed `SessionStore`.
///
/// One `kSecClassGenericPassword` item, `kSecAttrAccessibleWhenUnlockedThisDeviceOnly`, so the
/// secret never leaves this device and is unreadable while the device is locked (which surfaces as
/// `SessionStoreError.interactionNotAllowed`).
struct KeychainSessionStore: SessionStore {
    let service: String
    let account: String

    init(service: String = "app.pubky.mobile.session", account: String = "current") {
        self.service = service
        self.account = account
    }

    func read() throws(SessionStoreError) -> SessionRecord? {
        var query = baseQuery
        query[kSecReturnData as String] = kCFBooleanTrue
        query[kSecMatchLimit as String] = kSecMatchLimitOne

        var item: CFTypeRef?
        let status = SecItemCopyMatching(query as CFDictionary, &item)
        switch status {
        case errSecSuccess:
            guard let data = item as? Data else { return .unsupported(schema: nil, strategy: nil) }
            return SessionRecordCoding.decode(data)
        case errSecItemNotFound:
            return nil
        default:
            throw Self.map(status)
        }
    }

    func write(_ session: StoredSession) throws(SessionStoreError) {
        let data = try SessionRecordCoding.encode(session)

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
