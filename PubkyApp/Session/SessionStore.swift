import Foundation

/// The single persisted record: `{ schema, strategy, pubky, sessionSecret }`.
///
/// `strategy` is the record's kind: `grant`, or `cookie` for what builds before grant sessions wrote. `schema` and
/// `strategy` exist so a future build can recognise a record it does not understand and offer Sign Out instead of
/// overwriting it silently.
struct StoredSession: Codable, Equatable, Sendable {
    static let currentSchema = 1
    static let grantStrategy = "grant"
    static let cookieStrategy = "cookie"

    var schema: Int
    var strategy: String
    var pubky: String
    /// The grant secret, or a legacy record's cookie secret. Never log it.
    var sessionSecret: String

    /// A grant record.
    init(pubky: String, sessionSecret: String) {
        schema = Self.currentSchema
        strategy = Self.grantStrategy
        self.pubky = pubky
        self.sessionSecret = sessionSecret
    }

    var isGrant: Bool { schema == Self.currentSchema && strategy == Self.grantStrategy }
    var isLegacyCookie: Bool { schema == Self.currentSchema && strategy == Self.cookieStrategy }
}

/// What a store found.
enum SessionRecord: Equatable, Sendable {
    case supported(StoredSession)
    /// From a build before grant sessions: revoked best effort and deleted at launch, never used.
    case legacyCookie(StoredSession)
    /// A record exists but this build cannot interpret it. Only Sign Out (delete) is offered.
    case unsupported(schema: Int?, strategy: String?)
}

enum SessionStoreError: Error, Equatable, Sendable {
    /// The Keychain is locked (`errSecInteractionNotAllowed`). Transient: retry when the scene
    /// becomes active, never treat as "no session".
    case interactionNotAllowed
    /// Any other Keychain failure, carrying the `OSStatus`.
    case unavailable(status: Int32)
    case encodingFailed
}

/// Persistence boundary for the session record. `read` distinguishes absent (`nil`) from
/// inaccessible (throws) from unsupported (`.unsupported`).
protocol SessionStore: Sendable {
    func read() throws(SessionStoreError) -> SessionRecord?
    func write(_ session: StoredSession) throws(SessionStoreError)
    func delete() throws(SessionStoreError)
}

/// Shared JSON (de)serialisation so every store agrees on the on-disk format.
enum SessionRecordCoding {
    static func encode(_ session: StoredSession) throws(SessionStoreError) -> Data {
        do {
            let encoder = JSONEncoder()
            encoder.outputFormatting = [.sortedKeys]
            return try encoder.encode(session)
        } catch {
            throw SessionStoreError.encodingFailed
        }
    }

    /// Never throws: a record that cannot be decoded is reported as unsupported rather than lost.
    static func decode(_ data: Data) -> SessionRecord {
        let decoder = JSONDecoder()
        if let session = try? decoder.decode(StoredSession.self, from: data) {
            if session.isGrant { return .supported(session) }
            if session.isLegacyCookie { return .legacyCookie(session) }
        }
        let envelope = try? decoder.decode(Envelope.self, from: data)
        return .unsupported(schema: envelope?.schema, strategy: envelope?.strategy)
    }

    private struct Envelope: Decodable {
        let schema: Int?
        let strategy: String?
    }
}
