import Foundation

/// The app's x-callback URLs (`pubkyapp://auth/<kind>?attempt=<uuid>`). The SDK puts them on the authorization link, with
/// `encodeURIComponent` semantics: Ring `decodeURIComponent`s values exactly once.
enum XCallbackURLBuilder {
    struct Callbacks: Equatable, Sendable {
        var source: String
        var success: URL
        var error: URL
        var cancel: URL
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
