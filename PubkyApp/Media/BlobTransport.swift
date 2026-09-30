import Foundation

/// One blob to PUT: the bytes are in `fileURL`, the id and hash come from pubky-app-specs `createBlob`.
struct BlobUpload: Equatable, Sendable {
    /// The signed-in user (bare z-base32).
    let owner: String
    /// `SpecsBlob.id`: 26 upper-case Crockford base32 characters.
    let blobID: String
    /// `SpecsBlob.contentHash`: the homeserver's ETag without its quotes.
    let contentHash: String
    let fileURL: URL
    let byteCount: Int64
    /// `image/jpeg`, `image/png` or `image/gif`. The homeserver sniffs the bytes; the file record carries the type.
    let contentType: String
}

/// Bytes sent so far and the total, from `didSendBodyData`.
typealias UploadProgress = @Sendable (_ sent: Int64, _ expected: Int64) -> Void

/// Why a request was refused before anything was sent. Fixed cases only: no free text, so nothing from a rejected
/// secret can reach a log.
enum InvalidRequestReason: Equatable, Sendable {
    case cookieMalformed
    case ownerMismatch
    case hostMismatch
    case pathMismatch
    case badBlobID
    case schemeNotAllowed
    case homeserverChanged
}

/// A HEAD of the blob's path before its first PUT (§3.4 of the upload plan).
enum BlobPresence: Equatable, Sendable {
    /// 200 with the ETag of these exact bytes.
    case matching
    /// 404.
    case absent
    /// 200 with another, weak or missing ETag.
    case differs
    /// Anything else: another status or a transport error.
    case unknown
}

/// A PUT that succeeded.
enum PutOutcome: Equatable, Sendable {
    case created
    /// Only as the answer to our own `If-None-Match: *` (412): the blob was already there.
    case alreadyPresent
}

/// What the transport reports; the upload service turns it into user-facing errors.
enum BlobTransportError: Error, Equatable, Sendable {
    /// The request builder or the allow-rule refused; nothing was sent.
    case invalidRequest(InvalidRequestReason)
    /// A non-success status. `bodyPrefix` is at most 256 bytes of the body (never shown to the user) and
    /// `retryAfter` is parsed from `Retry-After`.
    case http(status: Int, contentType: String?, bodyPrefix: String, retryAfter: Duration?)
    /// A 3xx: redirects are refused, so a redirect is where the request ended.
    case redirect(status: Int)
    /// A URLError. A trust evaluation this client rejected is `.serverCertificateUntrusted`, never `.cancelled`.
    case transport(URLError.Code)
    /// The task was cancelled by its caller.
    case cancelled
}

/// Moves blob bytes to the owner's homeserver. Everything else (records, posts, deletes) stays on the FFI.
protocol BlobTransport: Sendable {
    /// `GET /info`, no credentials. Never throws: any failure is an empty set.
    func features(at endpoint: HomeserverEndpoint) async -> Set<String>

    /// `HEAD` of the blob's path on `storage.route`, no credentials.
    func presence(of upload: BlobUpload, at storage: ResolvedStorage) async -> BlobPresence

    /// Authenticated `PUT` of `upload.fileURL` on `storage.route`. `ifNoneMatch` only when `/info` lists
    /// `conditional-writes`.
    func put(
        _ upload: BlobUpload,
        cookie: SessionCookie,
        at storage: ResolvedStorage,
        ifNoneMatch: Bool,
        progress: UploadProgress?
    ) async throws(BlobTransportError) -> PutOutcome
}
