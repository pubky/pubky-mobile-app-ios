import Foundation
import Security

/// What the shared keychain lists: the pubkys Pubky Ring shares, or why there are none to show.
enum SharedPubkyListing: Equatable, Sendable {
    /// Bare z32 pubkys, deduplicated and sorted. Empty when Ring shares none.
    case pubkys([String])
    /// The device is locked (`errSecInteractionNotAllowed`). Transient: list again when the scene becomes active.
    case locked
    /// Any other keychain failure, e.g. `errSecMissingEntitlement` (-34018) in a build not signed by Ring's team.
    case unavailable(status: Int32)
}

/// What reading one pubky's shared secret key found.
enum SharedSecretKeyRead: Sendable {
    case found(SharedSecretKey)
    /// Ring shares no record for this pubky (or the pubky is not a bare z32 key).
    case missing
    /// A record exists but is not exactly 64 lowercase hex characters of UTF-8.
    case malformed
    /// The device is locked (`errSecInteractionNotAllowed`).
    case locked
    /// Any other keychain failure.
    case unavailable(status: Int32)
}

/// A root secret key Pubky Ring shares, as its 64 lowercase hex characters.
///
/// It prints, debug-prints and mirrors as redacted, so string interpolation, `dump` and a logged enum around it never
/// show the key. It is deliberately not `Codable`, `Equatable` or `Hashable`: it is never stored, compared or used as a
/// key. Keep it a local value for the one sign-in that reads it; never put it in state, an error or a log.
struct SharedSecretKey: Sendable, CustomStringConvertible, CustomDebugStringConvertible, CustomReflectable {
    private static let lowercaseHex = Set("0123456789abcdef")

    /// The secret itself, for the SDK call that signs with it and nothing else.
    let hex: String

    /// Nil unless `hex` is exactly 64 characters of `[0-9a-f]`.
    init?(validating hex: String) {
        guard hex.count == 64, hex.allSatisfy(Self.lowercaseHex.contains) else { return nil }
        self.hex = hex
    }

    var description: String { "SharedSecretKey(redacted)" }
    var debugDescription: String { description }
    var customMirror: Mirror { Mirror(self, children: [], displayStyle: .struct) }
}

/// Read-only access to the pubkys Pubky Ring shares through the keychain.
protocol SharedPubkyKeys: Sendable {
    /// The shared pubkys. Reads account names only, never a secret.
    func listRingPubkys() -> SharedPubkyListing
    /// Reads the secret key of one pubky, just in time for a sign-in.
    func secretKey(for pubky: String) -> SharedSecretKeyRead
}

/// `SharedPubkyKeys` over Ring's shared keychain records.
///
/// Ring (`SharedPubky.m`) writes one generic password per pubky into the access group `KYH47R284B.pubky.shared`,
/// service `pubky.shared.v1`, account `app.pubkyring:<bare z32>`, data the secret key as UTF-8 hex. Ring hard-codes the
/// team's group, as Bitkit does, so this does too: only a build signed by team KYH47R284B can read the records, and
/// any other build gets `errSecMissingEntitlement`, reported as `.unavailable`.
///
/// Every app on the team can write to the group, so nothing read here is trusted: accounts must carry Ring's prefix and
/// a valid pubky, and secrets must be well-formed (the caller still checks that a secret derives its pubky). This type
/// only reads; it has no way to add, change or delete a record.
struct SharedPubkyKeychain: SharedPubkyKeys {
    typealias CopyMatching = @Sendable (CFDictionary, UnsafeMutablePointer<CFTypeRef?>?) -> OSStatus

    static let accessGroup = "KYH47R284B.pubky.shared"
    static let service = "pubky.shared.v1"
    static let ringAccountPrefix = "app.pubkyring:"

    private let copyMatching: CopyMatching

    /// `copyMatching` is the keychain lookup; tests pass a fake.
    init(copyMatching: @escaping CopyMatching = SecItemCopyMatching) {
        self.copyMatching = copyMatching
    }

    static func account(for pubky: String) -> String {
        ringAccountPrefix + pubky
    }

    func listRingPubkys() -> SharedPubkyListing {
        var query = Self.baseQuery
        query[kSecReturnAttributes as String] = true
        query[kSecMatchLimit as String] = kSecMatchLimitAll

        var result: CFTypeRef?
        let status = copyMatching(query as CFDictionary, &result)
        switch status {
        case errSecSuccess:
            let items = result as? [[String: Any]] ?? []
            let pubkys = items.compactMap { item -> String? in
                guard let account = item[kSecAttrAccount as String] as? String,
                      account.hasPrefix(Self.ringAccountPrefix) else { return nil }
                let pubky = String(account.dropFirst(Self.ringAccountPrefix.count))
                return Z32PublicKey.isValid(pubky) ? pubky : nil
            }
            return .pubkys(Set(pubkys).sorted())
        case errSecItemNotFound:
            return .pubkys([])
        case errSecInteractionNotAllowed:
            return .locked
        default:
            return .unavailable(status: status)
        }
    }

    func secretKey(for pubky: String) -> SharedSecretKeyRead {
        guard Z32PublicKey.isValid(pubky) else { return .missing }

        var query = Self.baseQuery
        query[kSecAttrAccount as String] = Self.account(for: pubky)
        query[kSecReturnData as String] = true
        query[kSecMatchLimit as String] = kSecMatchLimitOne

        var result: CFTypeRef?
        let status = copyMatching(query as CFDictionary, &result)
        switch status {
        case errSecSuccess:
            guard let data = result as? Data,
                  let hex = String(data: data, encoding: .utf8),
                  let key = SharedSecretKey(validating: hex) else { return .malformed }
            return .found(key)
        case errSecItemNotFound:
            return .missing
        case errSecInteractionNotAllowed:
            return .locked
        default:
            return .unavailable(status: status)
        }
    }

    /// Ring's own query: its group and service, local (not iCloud-synchronised) items only.
    private static var baseQuery: [String: Any] {
        [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccessGroup as String: accessGroup,
            kSecAttrSynchronizable as String: false,
        ]
    }
}
