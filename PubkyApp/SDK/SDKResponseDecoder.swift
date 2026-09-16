import Foundation

/// Why an SDK response could not be turned into a typed value.
enum SDKFailure: Error, Equatable, Sendable {
    /// The SDK reported an error (`"true"` at index 0). `message` is the SDK's own text.
    case sdk(message: String)
    /// The array was not `[flag, payload]` with `flag` in `{"true", "false"}`.
    case malformedResponse
    /// The payload was not the JSON or URL the caller expected.
    case malformedPayload(String)
}

/// Pure decoding of the `[String]` responses produced by pubky-core-ffi.
///
/// Every generated function returns `[error.to_string(), payload]`: index 0 is the literal
/// `"true"` when the call failed and `"false"` when it succeeded. Session payloads are JSON
/// with snake_case keys (`pubky`, `capabilities`, `session_secret`).
enum SDKResponseDecoder {
    /// Splits the response into its payload or the SDK's error message.
    static func payload(from raw: [String]) -> Result<String, SDKFailure> {
        guard raw.count == 2 else { return .failure(.malformedResponse) }
        switch raw[0] {
        case "false": return .success(raw[1])
        case "true": return .failure(.sdk(message: raw[1]))
        default: return .failure(.malformedResponse)
        }
    }

    /// The `pubkyauth://` URL returned by `startCookieAuthFlow`.
    static func authorizationURL(from raw: [String]) -> Result<URL, SDKFailure> {
        payload(from: raw).flatMap { text in
            guard let url = URL(string: text), url.scheme?.isEmpty == false else {
                return .failure(.malformedPayload("authorization URL"))
            }
            return .success(url)
        }
    }

    /// The session JSON returned by `awaitCookieAuthApproval` and `revalidateSession`.
    static func session(from raw: [String]) -> Result<Session, SDKFailure> {
        payload(from: raw).flatMap { json in
            guard let data = json.data(using: .utf8),
                  let decoded = try? JSONDecoder().decode(SessionPayload.self, from: data)
            else {
                return .failure(.malformedPayload("session JSON"))
            }
            guard !decoded.pubky.isEmpty, !decoded.sessionSecret.isEmpty else {
                return .failure(.malformedPayload("session JSON"))
            }
            return .success(Session(
                pubky: decoded.pubky,
                capabilities: decoded.capabilities,
                sessionSecret: decoded.sessionSecret
            ))
        }
    }

    /// Calls whose payload is only a human-readable acknowledgement (`signOut`).
    static func acknowledgement(from raw: [String]) -> Result<Void, SDKFailure> {
        payload(from: raw).map { _ in () }
    }

    private struct SessionPayload: Decodable {
        let pubky: String
        let capabilities: [String]
        let sessionSecret: String

        enum CodingKeys: String, CodingKey {
            case pubky
            case capabilities
            case sessionSecret = "session_secret"
        }
    }
}

/// Classification of a failed `revalidateSession` call.
///
/// The strings are pinned to pubky-core-ffi `74fea507` (`src/lib.rs`, `revalidate_session`);
/// re-check them on every pin bump. Anything unrecognised is treated conservatively as unknown so
/// credentials are kept.
enum RevalidationFailure: Equatable, Sendable {
    /// The homeserver said the session is gone. Credentials must be cleared.
    case invalidated
    /// The SDK could not import or revalidate the session (PKARR, network, homeserver error).
    case transient(String)
    /// Not a string this build knows about.
    case unknown(String)

    static let invalidatedMessage = "Session is no longer valid (expired or invalidated)"
    static let importFailurePrefix = "Failed to import session: "
    static let revalidateFailurePrefix = "Failed to revalidate session: "

    static func classify(_ message: String) -> RevalidationFailure {
        if message == invalidatedMessage { return .invalidated }
        if message.hasPrefix(importFailurePrefix) || message.hasPrefix(revalidateFailurePrefix) {
            return .transient(message)
        }
        return .unknown(message)
    }

    /// Whether the stored credentials should survive this failure.
    var keepsCredentials: Bool {
        switch self {
        case .invalidated: return false
        case .transient, .unknown: return true
        }
    }
}
