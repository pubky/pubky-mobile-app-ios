import Foundation

enum AuthCallbackKind: String, Sendable {
    case success
    case cancel
    case error
}

/// Error codes Ring appends to the `x-error` callback (`openXError` in pubky-ring).
enum RingErrorCode: Equatable, Sendable {
    /// Ring's `performAuth` returned an error.
    case authFailed
    /// Ring's approval threw.
    case authError
    case unknown(String)

    init(rawValue: String) {
        switch rawValue {
        case "AUTH_FAILED": self = .authFailed
        case "AUTH_ERROR": self = .authError
        default: self = .unknown(rawValue)
        }
    }
}

/// A validated x-callback return from Ring.
///
/// Callbacks only navigate or cancel. They never establish identity; only the SDK approval does.
/// `errorMessage` is deliberately not surfaced: it is free text from another app.
enum AuthCallback: Equatable, Sendable {
    case success(attempt: UUID)
    case cancel(attempt: UUID)
    case error(attempt: UUID, code: RingErrorCode)

    var attemptID: UUID {
        switch self {
        case .success(let id), .cancel(let id), .error(let id, _): return id
        }
    }

    /// Returns `nil` unless scheme, host, path and attempt id all have the expected shape.
    init?(url: URL, policy: AuthPolicy) {
        guard let components = URLComponents(url: url, resolvingAgainstBaseURL: false),
              components.scheme?.lowercased() == policy.callbackScheme,
              components.host?.lowercased() == policy.callbackHost
        else { return nil }

        let path = components.path.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
        guard let kind = AuthCallbackKind(rawValue: path) else { return nil }

        let items = components.queryItems ?? []
        guard let attemptText = items.first(where: { $0.name == "attempt" })?.value,
              let attempt = UUID(uuidString: attemptText)
        else { return nil }

        switch kind {
        case .success:
            self = .success(attempt: attempt)
        case .cancel:
            self = .cancel(attempt: attempt)
        case .error:
            let code = items.first(where: { $0.name == "errorCode" })?.value ?? ""
            self = .error(attempt: attempt, code: RingErrorCode(rawValue: code))
        }
    }
}
