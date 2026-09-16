import Foundation

/// Appends x-callback-url parameters to an SDK authorization URL the way the pubky SDK's own
/// `XCallbackParams::append_to_url` does.
///
/// Encoding contract: `encodeURIComponent` semantics. Unreserved characters plus `-_.!~*'()` pass
/// through, everything else (including `:/?=` and the space) is percent-encoded, and a space is
/// `%20`, never `+`. Ring `decodeURIComponent`s values exactly once. `URLComponents` does not
/// produce this encoding, so the query string is assembled by hand.
enum XCallbackURLBuilder {
    /// Characters left unencoded by JavaScript's `encodeURIComponent` (ASCII only).
    static let unreserved: CharacterSet = {
        var set = CharacterSet()
        set.insert(charactersIn: "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789")
        set.insert(charactersIn: "-_.!~*'()")
        return set
    }()

    static func encode(_ value: String) -> String {
        value.addingPercentEncoding(withAllowedCharacters: unreserved) ?? value
    }

    struct Callbacks: Equatable, Sendable {
        var source: String
        var success: URL
        var error: URL
        var cancel: URL
    }

    /// Existing query parameters are preserved; keys are emitted in the SDK's canonical order.
    static func appendingCallbacks(_ callbacks: Callbacks, to authorizationURL: URL) -> URL {
        let pairs: [(String, String)] = [
            ("x-source", callbacks.source),
            ("x-success", callbacks.success.absoluteString),
            ("x-error", callbacks.error.absoluteString),
            ("x-cancel", callbacks.cancel.absoluteString),
        ]
        let encoded = pairs.map { "\($0)=\(encode($1))" }.joined(separator: "&")

        var absolute = authorizationURL.absoluteString
        let fragment: String?
        if let hashIndex = absolute.firstIndex(of: "#") {
            fragment = String(absolute[absolute.index(after: hashIndex)...])
            absolute = String(absolute[..<hashIndex])
        } else {
            fragment = nil
        }

        let hasQuery = authorizationURL.query != nil
        var result = absolute + (hasQuery ? "&" : "?") + encoded
        if let fragment { result += "#" + fragment }
        return URL(string: result) ?? authorizationURL
    }

    /// `pubkyapp://auth/<kind>?attempt=<uuid>`: one query parameter, no `&`, so the value survives
    /// Ring's repeated decoding and Ring's own `appendParams` on the error callback.
    static func callbackURL(policy: AuthPolicy, kind: AuthCallbackKind, attempt: UUID) -> URL {
        var components = URLComponents()
        components.scheme = policy.callbackScheme
        components.host = policy.callbackHost
        components.path = "/" + kind.rawValue
        components.queryItems = [URLQueryItem(name: "attempt", value: attempt.uuidString.lowercased())]
        guard let url = components.url else {
            preconditionFailure("callback URL components are static and always valid")
        }
        return url
    }

    static func callbacks(policy: AuthPolicy, attempt: UUID) -> Callbacks {
        Callbacks(
            source: policy.sourceName,
            success: callbackURL(policy: policy, kind: .success, attempt: attempt),
            error: callbackURL(policy: policy, kind: .error, attempt: attempt),
            cancel: callbackURL(policy: policy, kind: .cancel, attempt: attempt)
        )
    }
}
