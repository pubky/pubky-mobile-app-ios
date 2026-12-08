import Foundation

/// `PubkyApp-iOS/<version> (<build>)`: lets homeserver operators tell iOS traffic apart. No user data.
enum UserAgent {
    static let value: String = {
        let info = Bundle.main.infoDictionary
        let version = info?["CFBundleShortVersionString"] as? String ?? "0"
        let build = info?["CFBundleVersion"] as? String ?? "0"
        return "PubkyApp-iOS/\(version) (\(build))"
    }()
}

/// The only way to build a request to the homeserver over URLSession (architecture.md, Binary uploads): the unauthenticated
/// ones. Authenticated requests go through the held session (`SessionHolder`). Every check that fails throws a fixed reason
/// before a request exists.
struct StorageRequestBuilder: Sendable {
    let policy: TransportSecurityPolicy

    static let headTimeout: TimeInterval = 15
    static let infoTimeout: TimeInterval = 5
    static let listTimeout: TimeInterval = 30

    /// Unauthenticated HEAD of the blob path.
    func head(_ upload: BlobUpload, at storage: ResolvedStorage) throws(BlobTransportError) -> URLRequest {
        var request = try blobRequest(method: "HEAD", upload: upload, storage: storage)
        request.timeoutInterval = Self.headTimeout
        return request
    }

    /// `GET /info`: never `pubky-host`.
    func info(at endpoint: HomeserverEndpoint) throws(BlobTransportError) -> URLRequest {
        guard policy.allows(endpoint) else { throw .invalidRequest(.schemeNotAllowed) }
        guard let url = endpoint.url(path: "/info"), Self.matches(url, endpoint) else { throw .invalidRequest(.hostMismatch) }
        var request = Self.baseRequest(url: url, method: "GET")
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        request.timeoutInterval = Self.infoTimeout
        return request
    }

    /// Unauthenticated GET of one page of the owner's app directory listing (deep, oldest first); `pubky-host` on the
    /// legacy route only. `cursor` is the last URL of the previous page, form-encoded into the query.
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

    /// The path of `upload` on `route`: `/pub/social/v1/files/<filename>` for v1 uploads, or `/pub/pubky.app/blobs/<id>` for legacy.
    static func blobPath(owner: String, blobID: String, v1Filename: String? = nil, route: StorageRoute) -> String {
        let leaf: String
        if let v1Filename {
            leaf = "/pub/social/v1/files/\(v1Filename)"
        } else {
            leaf = "/pub/pubky.app/blobs/\(blobID)"
        }
        switch route {
        case .pathAddressed: return "/storage/\(owner)\(leaf)"
        case .legacy: return leaf
        }
    }

    /// 26 upper-case Crockford base32 characters (no I, L, O, U): a specs blob id, which never needs escaping.
    static func isBlobID(_ id: String) -> Bool {
        id.utf8.count == 26 && id.utf8.allSatisfy { crockford.contains($0) }
    }

    private static func isV1Filename(_ filename: String) -> Bool {
        guard !filename.isEmpty, !filename.contains("/"), !filename.contains("..") else { return false }
        let stem = filename.split(separator: ".", maxSplits: 1).first.map(String.init) ?? filename
        return isBlobID(stem)
    }

    private static let crockford = Set("0123456789ABCDEFGHJKMNPQRSTVWXYZ".utf8)

    /// What a form-encoded query value leaves as it is: ASCII letters, digits and `-._~`. Not `.alphanumerics`, which
    /// admits letters outside ASCII.
    private static let formUnreserved = CharacterSet(charactersIn: "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~")

    private func blobRequest(method: String, upload: BlobUpload, storage: ResolvedStorage) throws(BlobTransportError) -> URLRequest {
        guard Z32PublicKey.isValid(upload.owner) else { throw .invalidRequest(.ownerMismatch) }
        if let filename = upload.v1Filename {
            guard Self.isV1Filename(filename) else { throw .invalidRequest(.badBlobID) }
        } else {
            guard Self.isBlobID(upload.blobID) else { throw .invalidRequest(.badBlobID) }
        }
        guard policy.allows(storage.endpoint) else { throw .invalidRequest(.schemeNotAllowed) }
        let path = Self.blobPath(owner: upload.owner, blobID: upload.blobID, v1Filename: upload.v1Filename, route: storage.route)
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
