import Foundation

/// One blob to PUT: the bytes are in `fileURL`, the id and hash come from `v1CreateFile` (`MediaWriteService.mint`).
struct BlobUpload: Equatable, Sendable {
    /// The signed-in user (bare z-base32).
    let owner: String
    /// `SpecsBlob.id`: 26 upper-case Crockford base32 characters.
    let blobID: String
    /// `SpecsBlob.contentHash`: the homeserver's ETag without its quotes.
    let contentHash: String
    let fileURL: URL
    let byteCount: Int64
    /// The file record's MIME type. The homeserver sniffs the bytes; the file record carries the type.
    let contentType: String
    /// When set, uploads to social v1 `/pub/social/v1/files/{v1Filename}` instead of legacy `/pub/pubky.app/blobs/{blobID}`.
    var v1Filename: String? = nil
}

/// A blob's bytes, mapped from its file rather than read: the hash holds no copy of a file of up to 100 MiB (specs
/// `maxBlobSizeBytes`).
enum BlobFile {
    static func contents(of url: URL) throws -> Data {
        try Data(contentsOf: url, options: .alwaysMapped)
    }
}

/// Why a request was refused before anything was sent. Fixed cases only.
enum InvalidRequestReason: Equatable, Sendable {
    case ownerMismatch
    case hostMismatch
    case pathMismatch
    case badBlobID
    case schemeNotAllowed
}

/// A HEAD of the blob's path before its first PUT: a blob that was already there is never rolled back.
enum BlobPresence: Equatable, Sendable {
    /// 200 with the ETag of these exact bytes.
    case matching
    /// 404.
    case absent
    /// 200 with another, weak or missing ETag.
    case differs
    /// Anything else: another status or a transport error.
    case unknown

    /// Classifies what a HEAD of `contentHash`'s blob saw.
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
}

/// What the transport reports; the upload service turns it into user-facing errors.
enum BlobTransportError: Error, Equatable, Sendable {
    /// The request builder or the allow-rule refused; nothing was sent.
    case invalidRequest(InvalidRequestReason)
    /// A non-success status. `bodyPrefix` is at most 256 bytes of the body (never shown to the user).
    case http(status: Int, contentType: String?, bodyPrefix: String)
    /// A 3xx, or a 1xx hand-off such as resumable uploads' `104`: both are refused, so the request ended there.
    case redirect(status: Int)
    /// A URLError. A trust evaluation this client rejected is `.serverCertificateUntrusted`, never `.cancelled`.
    case transport(URLError.Code)
    /// The task was cancelled by its caller.
    case cancelled

    /// What a PUT through the held session failed with. A retryable 401 has no status, so the composer says "try again"; a
    /// refused grant is a 401, so it says the session expired. The crate reports a followed redirect as a 3xx.
    init(sessionFailure error: any Error) {
        switch error as? SessionCallError {
        case .cancelled?: self = .cancelled
        case .network?: self = .transport(.networkConnectionLost)
        case .unauthorized?: self = .transport(.userAuthenticationRequired)
        case .notSignedIn?, .authRejected?: self = .http(status: 401, contentType: nil, bodyPrefix: "")
        case .forbidden?: self = .http(status: 403, contentType: nil, bodyPrefix: "")
        case .notFound?: self = .http(status: 404, contentType: nil, bodyPrefix: "")
        case .rateLimited?: self = .http(status: 429, contentType: nil, bodyPrefix: "")
        case .server(let status)? where (300...399).contains(status): self = .redirect(status: status)
        case .server(let status)?: self = .http(status: status, contentType: nil, bodyPrefix: "")
        case .validation?: self = .invalidRequest(.pathMismatch)
        case nil: self = .transport(.unknown)
        }
    }
}

/// Moves blob bytes to the owner's homeserver, and pages the app directory's listing, which the public reads
/// (`PubkySDKClient`) cannot page. Everything else (records, posts, deletes) goes through the held session.
protocol BlobTransport: Sendable {
    /// `GET /info`, no credentials. Never throws: a failure is in the response.
    func info(at endpoint: HomeserverEndpoint) async -> ProbeResponse

    /// `HEAD` of the blob's path on `storage.route`, no credentials. Never throws: a failure is in the response.
    func head(_ upload: BlobUpload, at storage: ResolvedStorage) async -> ProbeResponse

    /// Authenticated, unconditional `PUT` of `upload.fileURL` through the held session (`writes.putBlob`): one call, with the
    /// crate's retries inside it (the web's `putBlob`).
    func put(_ upload: BlobUpload, through writes: SocialWriteService) async throws(BlobTransportError) -> PutOutcome

    /// Unauthenticated `GET` of one page of the owner's `/pub/pubky.app/` directory, deep and oldest path first, as the
    /// SDK's `ListBuilder` asks: the non-empty, trimmed lines of a 200 (`pubky://` URLs), in the homeserver's order.
    /// Anything but a 200 throws (a missing directory is `.http(404, …)`).
    func listPage(owner: String, cursor: String?, limit: Int, at storage: ResolvedStorage) async throws(BlobTransportError) -> [String]
}

extension BlobTransport {
    /// The HEAD before a first PUT, classified.
    func presence(of upload: BlobUpload, at storage: ResolvedStorage) async -> BlobPresence {
        BlobPresence(await head(upload, at: storage), contentHash: upload.contentHash)
    }
}
