import Foundation

/// A media file's bytes, mapped from its file rather than read: the hash holds no copy of a file of up to 100 MiB (specs
/// `maxBlobSizeBytes`).
enum BlobFile {
    static func contents(of url: URL) throws -> Data {
        try Data(contentsOf: url, options: .alwaysMapped)
    }
}

/// A media file PUT that succeeded.
enum PutOutcome: Equatable, Sendable {
    /// `201 Created`: this PUT stored the file.
    case created
    /// Another 2xx (200, 204): stored, but whether by this PUT or over an existing file is not known.
    case accepted(status: Int)
}

/// How a media file PUT through the held session failed (`SocialWriteService.putMediaFile`); `ComposeFailure` turns it
/// into the composer's copy.
enum BlobTransportError: Error, Equatable, Sendable {
    /// The crate refused the request before sending it (a path that is not the user's own).
    case invalidRequest
    /// A non-success status. `bodyPrefix` is at most 256 bytes of the body (never shown to the user).
    case http(status: Int, contentType: String?, bodyPrefix: String)
    /// A 3xx: the crate reports a followed redirect as one, so the body may have gone somewhere the request did not name.
    case redirect(status: Int)
    /// No status: the connection, a stalled body, or a retryable 401 (`.userAuthenticationRequired`).
    case transport(URLError.Code)
    /// The task was cancelled by its caller.
    case cancelled

    /// What a PUT through the held session failed with. A retryable 401 has no status, so the composer says "try again"; a
    /// refused grant is a 401, so it says the session expired. The crate reports a followed redirect as a 3xx.
    init(sessionFailure error: any Error) {
        switch error as? SessionCallError {
        case .cancelled?: self = .cancelled
        case .network?, .recordUnresolved?, .homeserverUnreachable?: self = .transport(.networkConnectionLost)
        case .unauthorized?: self = .transport(.userAuthenticationRequired)
        case .notSignedIn?, .authRejected?: self = .http(status: 401, contentType: nil, bodyPrefix: "")
        case .forbidden?: self = .http(status: 403, contentType: nil, bodyPrefix: "")
        case .notFound?: self = .http(status: 404, contentType: nil, bodyPrefix: "")
        case .rateLimited?: self = .http(status: 429, contentType: nil, bodyPrefix: "")
        case .server(let status)? where (300...399).contains(status): self = .redirect(status: status)
        case .server(let status)?: self = .http(status: status, contentType: nil, bodyPrefix: "")
        case .validation?: self = .invalidRequest
        case nil: self = .transport(.unknown)
        }
    }
}
