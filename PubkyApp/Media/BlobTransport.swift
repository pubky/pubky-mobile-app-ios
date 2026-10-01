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

    /// Classifies what a HEAD of `contentHash`'s blob saw (§3.4).
    init(_ response: ProbeResponse, contentHash: String) {
        guard response.errorCode == nil, response.refused == nil, let status = response.status else {
            self = .unknown
            return
        }
        switch status {
        case 404: self = .absent
        case 200: self = response.etag == "\"\(contentHash)\"" ? .matching : .differs
        default: self = .unknown
        }
    }
}

/// What one unauthenticated HEAD or `GET /info` saw, in full: the upload logic classifies it, diagnostics show it.
struct ProbeResponse: Equatable, Sendable {
    /// The final status, when one arrived.
    var status: Int?
    /// How the request failed, if it did. A rejected trust evaluation is `.serverCertificateUntrusted`.
    var errorCode: URLError.Code?
    /// The request was refused before it was built (the host policy); nothing was sent.
    var refused: InvalidRequestReason?
    var etag: String?
    /// `/info` only: the advertised features, when the answer was a 200 with the JSON; `nil` otherwise.
    var features: Set<String>?
}

/// A PUT that succeeded.
enum PutOutcome: Equatable, Sendable {
    /// `201 Created`: this PUT stored the blob.
    case created
    /// Another 2xx (200, 204): stored, but whether by this PUT or over an existing blob is not known.
    case accepted(status: Int)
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
    /// A 3xx, or a 1xx hand-off such as resumable uploads' `104`: both are refused, so the request ended there.
    case redirect(status: Int)
    /// A URLError. A trust evaluation this client rejected is `.serverCertificateUntrusted`, never `.cancelled`.
    case transport(URLError.Code)
    /// The task was cancelled by its caller.
    case cancelled
}

/// Moves blob bytes to the owner's homeserver. Everything else (records, posts, deletes) stays on the FFI.
protocol BlobTransport: Sendable {
    /// `GET /info`, no credentials. Never throws: a failure is in the response.
    func info(at endpoint: HomeserverEndpoint) async -> ProbeResponse

    /// `HEAD` of the blob's path on `storage.route`, no credentials. Never throws: a failure is in the response.
    func head(_ upload: BlobUpload, at storage: ResolvedStorage) async -> ProbeResponse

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

extension BlobTransport {
    /// The `/info` features; any failure is an empty set (so the legacy route).
    func features(at endpoint: HomeserverEndpoint) async -> Set<String> {
        await info(at: endpoint).features ?? []
    }

    /// The HEAD before a first PUT, classified (§3.4).
    func presence(of upload: BlobUpload, at storage: ResolvedStorage) async -> BlobPresence {
        BlobPresence(await head(upload, at: storage), contentHash: upload.contentHash)
    }
}
