import Foundation

/// The homeserver session cookie, derived from the Keychain secret `"<owner z32>:<cookie>"` exactly as the SDK
/// derives it (pubky 0.10.0 `cookie/secret.rs:108-113`, `cookie/credential.rs:268-277`): split at the first `:`, sent
/// as `Cookie: <owner>=<cookie>`.
///
/// The header value is `fileprivate`: only `StorageRequestBuilder` below can put it on a request, and every textual
/// form of this type prints `<redacted>`.
struct SessionCookie: Sendable, CustomStringConvertible, CustomDebugStringConvertible, CustomReflectable {
    /// The session's user (bare z-base32).
    let owner: String
    fileprivate let headerValue: String

    /// Validates `sessionSecret` and refuses it with a fixed reason; nothing is sent either way.
    init(sessionSecret: String, expectedOwner: String) throws(BlobTransportError) {
        guard let separator = sessionSecret.firstIndex(of: ":") else { throw .invalidRequest(.cookieMalformed) }
        let owner = String(sessionSecret[..<separator])
        let value = sessionSecret[sessionSecret.index(after: separator)...]
        guard Z32PublicKey.isValid(owner) else { throw .invalidRequest(.cookieMalformed) }
        guard owner == expectedOwner else { throw .invalidRequest(.ownerMismatch) }
        guard (1...Self.maxValueBytes).contains(value.utf8.count), value.utf8.allSatisfy(Self.isCookieOctet) else {
            throw .invalidRequest(.cookieMalformed)
        }
        self.owner = owner
        self.headerValue = "\(owner)=\(value)"
    }

    static let maxValueBytes = 4096

    /// RFC 6265 `cookie-octet`: visible ASCII except `"`, `,`, `;` and `\`. `:` is allowed.
    static func isCookieOctet(_ byte: UInt8) -> Bool {
        byte == 0x21 || (0x23...0x2B).contains(byte) || (0x2D...0x3A).contains(byte)
            || (0x3C...0x5B).contains(byte) || (0x5D...0x7E).contains(byte)
    }

    var description: String { "SessionCookie(\(owner), <redacted>)" }
    var debugDescription: String { description }
    var customMirror: Mirror { Mirror(self, children: ["owner": owner, "value": "<redacted>"], displayStyle: .struct) }
}

/// `PubkyApp-iOS/<version> (<build>)`: lets homeserver operators tell iOS traffic apart. No user data.
enum UserAgent {
    static let value: String = {
        let info = Bundle.main.infoDictionary
        let version = info?["CFBundleShortVersionString"] as? String ?? "0"
        let build = info?["CFBundleVersion"] as? String ?? "0"
        return "PubkyApp-iOS/\(version) (\(build))"
    }()
}

/// The only way to build a request to the homeserver, and the only place the cookie goes on one (architecture.md,
/// Binary uploads). Every check that fails throws a fixed reason before a request exists.
struct StorageRequestBuilder: Sendable {
    let policy: TransportSecurityPolicy

    static let headTimeout: TimeInterval = 15
    static let infoTimeout: TimeInterval = 5
    static let listTimeout: TimeInterval = 30

    /// Authenticated PUT of the blob bytes on `storage.route`. The transport attaches the body (the file's bytes, as
    /// `httpBody`), so `Content-Length` is the file size and the request is never chunked.
    func put(_ upload: BlobUpload, cookie: SessionCookie, at storage: ResolvedStorage) throws(BlobTransportError) -> URLRequest {
        guard cookie.owner == upload.owner else { throw .invalidRequest(.ownerMismatch) }
        var request = try blobRequest(method: "PUT", upload: upload, storage: storage)
        request.setValue(cookie.headerValue, forHTTPHeaderField: "Cookie")
        request.setValue(upload.contentType, forHTTPHeaderField: "Content-Type")
        request.setValue("*/*", forHTTPHeaderField: "Accept")
        return request
    }

    /// Unauthenticated HEAD of the blob path: never a cookie.
    func head(_ upload: BlobUpload, at storage: ResolvedStorage) throws(BlobTransportError) -> URLRequest {
        var request = try blobRequest(method: "HEAD", upload: upload, storage: storage)
        request.timeoutInterval = Self.headTimeout
        return request
    }

    /// `GET /info`: never a cookie, never `pubky-host`.
    func info(at endpoint: HomeserverEndpoint) throws(BlobTransportError) -> URLRequest {
        guard policy.allows(endpoint) else { throw .invalidRequest(.schemeNotAllowed) }
        guard let url = endpoint.url(path: "/info"), Self.matches(url, endpoint) else { throw .invalidRequest(.hostMismatch) }
        var request = Self.baseRequest(url: url, method: "GET")
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        request.timeoutInterval = Self.infoTimeout
        return request
    }

    /// Unauthenticated GET of one page of the owner's app directory listing (deep, oldest first): never a cookie;
    /// `pubky-host` on the legacy route only. `cursor` is the last URL of the previous page, form-encoded into the query.
    func list(owner: String, cursor: String?, limit: Int, at storage: ResolvedStorage) throws(BlobTransportError) -> URLRequest {
        guard Z32PublicKey.isValid(owner) else { throw .invalidRequest(.ownerMismatch) }
        guard policy.allows(storage.endpoint) else { throw .invalidRequest(.schemeNotAllowed) }
        var query = "limit=\(limit)"
        if let cursor {
            guard cursor.hasPrefix("pubky://\(owner)/pub/pubky.app/"),
                  let encoded = cursor.addingPercentEncoding(withAllowedCharacters: Self.formUnreserved)
            else { throw .invalidRequest(.pathMismatch) }
            query += "&cursor=\(encoded)"
        }
        let path = Self.appDirectoryPath(owner: owner, route: storage.route)
        guard let base = storage.endpoint.url(path: path), var components = URLComponents(url: base, resolvingAgainstBaseURL: false) else {
            throw .invalidRequest(.hostMismatch)
        }
        components.percentEncodedQuery = query
        guard let url = components.url, Self.matches(url, storage.endpoint) else { throw .invalidRequest(.hostMismatch) }
        guard url.path(percentEncoded: true) == path else { throw .invalidRequest(.pathMismatch) }
        var request = Self.baseRequest(url: url, method: "GET")
        request.setValue("text/plain", forHTTPHeaderField: "Accept")
        request.timeoutInterval = Self.listTimeout
        if storage.route == .legacy { request.setValue(owner, forHTTPHeaderField: "pubky-host") }
        return request
    }

    /// The owner's app directory on `route`: `/storage/<owner>/pub/pubky.app/` or `/pub/pubky.app/`.
    static func appDirectoryPath(owner: String, route: StorageRoute) -> String {
        switch route {
        case .pathAddressed: return "/storage/\(owner)/pub/pubky.app/"
        case .legacy: return "/pub/pubky.app/"
        }
    }

    /// The path of `upload` on `route`: `/storage/<owner>/pub/pubky.app/blobs/<id>` or `/pub/pubky.app/blobs/<id>`.
    static func blobPath(owner: String, blobID: String, route: StorageRoute) -> String {
        switch route {
        case .pathAddressed: return "/storage/\(owner)/pub/pubky.app/blobs/\(blobID)"
        case .legacy: return "/pub/pubky.app/blobs/\(blobID)"
        }
    }

    /// 26 upper-case Crockford base32 characters (no I, L, O, U): a specs blob id, which never needs escaping.
    static func isBlobID(_ id: String) -> Bool {
        id.utf8.count == 26 && id.utf8.allSatisfy { crockford.contains($0) }
    }

    private static let crockford = Set("0123456789ABCDEFGHJKMNPQRSTVWXYZ".utf8)

    /// What a form-encoded query value leaves as it is: ASCII letters, digits and `-._~`. Not `.alphanumerics`, which
    /// admits letters outside ASCII.
    private static let formUnreserved = CharacterSet(charactersIn: "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~")

    private func blobRequest(method: String, upload: BlobUpload, storage: ResolvedStorage) throws(BlobTransportError) -> URLRequest {
        guard Z32PublicKey.isValid(upload.owner) else { throw .invalidRequest(.ownerMismatch) }
        guard Self.isBlobID(upload.blobID) else { throw .invalidRequest(.badBlobID) }
        guard policy.allows(storage.endpoint) else { throw .invalidRequest(.schemeNotAllowed) }
        let path = Self.blobPath(owner: upload.owner, blobID: upload.blobID, route: storage.route)
        guard let url = storage.endpoint.url(path: path), Self.matches(url, storage.endpoint) else { throw .invalidRequest(.hostMismatch) }
        guard url.path(percentEncoded: true) == path else { throw .invalidRequest(.pathMismatch) }
        var request = Self.baseRequest(url: url, method: method)
        if storage.route == .legacy { request.setValue(upload.owner, forHTTPHeaderField: "pubky-host") }
        return request
    }

    private static func baseRequest(url: URL, method: String) -> URLRequest {
        var request = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData)
        request.httpMethod = method
        request.httpShouldHandleCookies = false
        request.setValue(UserAgent.value, forHTTPHeaderField: "User-Agent")
        return request
    }

    /// Scheme, host and port of `url` are exactly the endpoint's.
    static func matches(_ url: URL, _ endpoint: HomeserverEndpoint) -> Bool {
        url.scheme == endpoint.scheme.rawValue && url.host(percentEncoded: false)?.lowercased() == endpoint.host && url.port == endpoint.port
    }
}
