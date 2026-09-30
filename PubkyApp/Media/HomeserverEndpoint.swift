import Foundation
import Network

/// Where the signed-in user's homeserver takes storage requests over HTTPS: its ICANN endpoint, chosen from the
/// homeserver key's HTTPS records the way the SDK chooses it, minus the PubkyTLS branch URLSession cannot speak.
///
/// Only this file can make one (the initialisers are `fileprivate`), and it makes them only from records that pass
/// `HostPolicy`. So nothing can point a session cookie at an arbitrary URL: an authenticated request is built from a
/// `ResolvedStorage`, which only comes from here.
struct HomeserverEndpoint: Equatable, Sendable {
    enum Scheme: String, Equatable, Sendable {
        case https
        case http
    }

    enum HostKind: Equatable, Sendable {
        case dns
        case ipv4
    }

    /// The homeserver's public key (bare z-base32).
    let homeserver: String
    let scheme: Scheme
    /// Lower-cased, without a trailing dot.
    let host: String
    let hostKind: HostKind
    /// `nil` is the scheme's default port.
    let port: Int?

    fileprivate init(homeserver: String, scheme: Scheme, host: String, hostKind: HostKind, port: Int?) {
        self.homeserver = homeserver
        self.scheme = scheme
        self.host = host
        self.hostKind = hostKind
        self.port = port
    }

    /// `scheme://host[:port]` followed by `path` (which starts with `/`).
    func url(path: String) -> URL? {
        var components = URLComponents()
        components.scheme = scheme.rawValue
        components.host = host
        components.port = port
        components.percentEncodedPath = path
        return components.url
    }
}

/// How storage paths are addressed. Path-addressed (`/storage/<user>/pub/…`) whenever `/info` advertises
/// `path-addressed-storage`; the legacy route (`/pub/…` with `pubky-host: <user>`) otherwise.
enum StorageRoute: Equatable, Sendable {
    case pathAddressed
    case legacy
}

/// One resolution of the owner's storage: the endpoint, the route to use there, and the `/info` features it came
/// with. A publish takes one snapshot and uses it for all its requests.
struct ResolvedStorage: Equatable, Sendable {
    let endpoint: HomeserverEndpoint
    let route: StorageRoute
    let features: Set<String>

    fileprivate init(endpoint: HomeserverEndpoint, route: StorageRoute, features: Set<String>) {
        self.endpoint = endpoint
        self.route = route
        self.features = features
    }

    /// The storage `/info` describes at a resolved endpoint: the route follows the features. The endpoint itself can
    /// only come from `HTTPSRecordSelector`, so this cannot point anywhere the selector would not.
    init(endpoint: HomeserverEndpoint, features: Set<String>) {
        self.init(endpoint: endpoint, route: Self.route(for: features), features: features)
    }

    var homeserver: String { endpoint.homeserver }

    /// Blob PUTs may send `If-None-Match: *` (homeserver PR #578, not released yet).
    var supportsConditionalWrites: Bool { features.contains(StorageFeature.conditionalWrites) }

    /// The route `/info` asks for: path-addressed when advertised, legacy otherwise (including when `/info` failed).
    static func route(for features: Set<String>) -> StorageRoute {
        features.contains(StorageFeature.pathAddressedStorage) ? .pathAddressed : .legacy
    }
}

/// `/info` feature names this client acts on.
enum StorageFeature {
    static let pathAddressedStorage = "path-addressed-storage"
    static let conditionalWrites = "conditional-writes"
}

/// What the transport may connect to, and which hosts are anchored to which roots (§4.4, §4.5 of the upload plan).
struct TransportSecurityPolicy: Sendable {
    /// DEBUG only: where a `localhost` target points (the contract suite's testnet, the wire tests' listeners).
    struct Loopback: Equatable, Sendable {
        let scheme: HomeserverEndpoint.Scheme
        let port: Int
    }

    /// `nil` in production: no `localhost`, no `http`.
    let loopback: Loopback?
    /// Lower-cased host → DER anchors. A host listed here is evaluated against these roots only.
    let anchoredHosts: [String: [Data]]

    static let production = TransportSecurityPolicy(
        loopback: nil,
        anchoredHosts: ["homeserver.pubky.app": ISRGRoots.der]
    )

    #if DEBUG
    /// Tests only: `scheme://localhost:port` and nothing else. `anchoredHosts` lets a TLS test anchor `localhost` to a
    /// test root.
    static func loopbackForTesting(scheme: HomeserverEndpoint.Scheme, port: Int, anchoredHosts: [String: [Data]] = [:]) -> TransportSecurityPolicy {
        TransportSecurityPolicy(loopback: Loopback(scheme: scheme, port: port), anchoredHosts: anchoredHosts)
    }

    /// Tests only: production rules with other anchors (a wrong root for `homeserver.pubky.app`, say).
    static func anchoredForTesting(_ anchoredHosts: [String: [Data]]) -> TransportSecurityPolicy {
        TransportSecurityPolicy(loopback: nil, anchoredHosts: anchoredHosts)
    }
    #endif

    private init(loopback: Loopback?, anchoredHosts: [String: [Data]]) {
        self.loopback = loopback
        self.anchoredHosts = anchoredHosts
    }

    /// Whether a request may go to `endpoint` at all: `https` to a host `HostPolicy` accepts, or, under the loopback
    /// policy, exactly the policy's `localhost` endpoint.
    func allows(_ endpoint: HomeserverEndpoint) -> Bool {
        guard HostPolicy.classify(endpoint.host, policy: self) == endpoint.hostKind else { return false }
        if let loopback {
            return endpoint.host == HostPolicy.localhost && endpoint.scheme == loopback.scheme && endpoint.port == loopback.port
        }
        return endpoint.scheme == .https
    }
}

/// Which ICANN hosts a cookie may be sent to (§3.1 of the upload plan). Pure.
enum HostPolicy {
    static let localhost = "localhost"

    /// Names that never resolve to someone's public homeserver (RFC 6761, RFC 6762, RFC 7686, RFC 8375, RFC 9476 and
    /// ICANN's `internal`). A host that is one of these, or ends with `.` + one of these, is refused.
    static let specialUseSuffixes = ["local", "localhost", "internal", "home.arpa", "onion", "invalid", "test", "example", "alt"]

    /// IPv4 ranges that are not public: this network, private, shared, loopback, link-local, IETF protocol
    /// assignments, documentation, benchmarking, multicast and reserved.
    static let nonPublicIPv4: [(base: UInt32, prefix: Int)] = [
        (0x0000_0000, 8),     // 0.0.0.0/8
        (0x0A00_0000, 8),     // 10.0.0.0/8
        (0x6440_0000, 10),    // 100.64.0.0/10
        (0x7F00_0000, 8),     // 127.0.0.0/8
        (0xA9FE_0000, 16),    // 169.254.0.0/16
        (0xAC10_0000, 12),    // 172.16.0.0/12
        (0xC000_0000, 24),    // 192.0.0.0/24
        (0xC000_0200, 24),    // 192.0.2.0/24
        (0xC0A8_0000, 16),    // 192.168.0.0/16
        (0xC612_0000, 15),    // 198.18.0.0/15
        (0xC633_6400, 24),    // 198.51.100.0/24
        (0xCB00_7100, 24),    // 203.0.113.0/24
        (0xE000_0000, 4),     // 224.0.0.0/4
        (0xF000_0000, 4),     // 240.0.0.0/4
    ]

    /// `nil` when the host is refused. `host` must already be normalised (lower-cased, one trailing dot removed).
    ///
    /// Order matters: a strict dotted quad is an IPv4 host; anything else `IPv4Address` would read as an address
    /// (`127.1`, `0x7f.1`, `010.1.1.1`) or that looks like IPv6 is refused; everything else must be a plain DNS name.
    static func classify(_ host: String, policy: TransportSecurityPolicy) -> HomeserverEndpoint.HostKind? {
        if let address = strictDottedQuad(host) {
            // IP literals never reach localhost-only test policies, and production takes only public addresses.
            guard policy.loopback == nil, isPublic(address) else { return nil }
            return .ipv4
        }
        if IPv4Address(host) != nil || host.contains(":") || IPv6Address(host) != nil { return nil }
        if host == localhost { return policy.loopback != nil ? .dns : nil }
        // The loopback policy is `localhost` and nothing else.
        guard policy.loopback == nil, isPlainDNSName(host) else { return nil }
        return .dns
    }

    /// Lower-cased, one trailing dot removed.
    static func normalise(_ host: String) -> String {
        let lowered = host.lowercased()
        return lowered.hasSuffix(".") ? String(lowered.dropLast()) : lowered
    }

    /// Four decimal octets 0–255, no leading zeros, nothing else.
    static func strictDottedQuad(_ host: String) -> UInt32? {
        let parts = host.split(separator: ".", omittingEmptySubsequences: false)
        guard parts.count == 4 else { return nil }
        var value: UInt32 = 0
        for part in parts {
            guard (1...3).contains(part.count), part.allSatisfy({ $0.isASCII && $0.isNumber }) else { return nil }
            if part.count > 1, part.first == "0" { return nil }
            guard let octet = UInt32(part), octet <= 255 else { return nil }
            value = value << 8 | octet
        }
        return value
    }

    static func isPublic(_ address: UInt32) -> Bool {
        !nonPublicIPv4.contains { range in
            let mask: UInt32 = range.prefix == 0 ? 0 : ~UInt32(0) << (32 - range.prefix)
            return address & mask == range.base & mask
        }
    }

    /// ASCII, 1–253 characters, at least one dot, labels of 1–63 `[a-z0-9-]` that neither start nor end with `-`, a
    /// last label that is not all digits (which `getaddrinfo` could read as an address), and no special-use suffix.
    static func isPlainDNSName(_ host: String) -> Bool {
        guard (1...253).contains(host.utf8.count), host.contains(".") else { return false }
        let labels = host.split(separator: ".", omittingEmptySubsequences: false)
        for label in labels {
            guard (1...63).contains(label.utf8.count),
                  label.utf8.allSatisfy({ ($0 >= 0x61 && $0 <= 0x7A) || ($0 >= 0x30 && $0 <= 0x39) || $0 == 0x2D }),
                  label.first != "-", label.last != "-"
            else { return false }
        }
        if let last = labels.last, last.allSatisfy({ $0.isASCII && $0.isNumber }) { return false }
        return !specialUseSuffixes.contains { host == $0 || host.hasSuffix("." + $0) }
    }
}

/// Picks the ICANN endpoint out of a homeserver key's HTTPS records, like the SDK's ICANN branch
/// (pubky 0.10.0 `client/http_targets/native.rs:81-127`). Pure: alias targets are returned for the caller to resolve.
enum HTTPSRecordSelector {
    enum Selection: Equatable, Sendable {
        case endpoint(HomeserverEndpoint)
        /// The best record is an alias to another key: resolve that key's records and select again.
        case alias(String)
        /// Only direct (PubkyTLS) records, or no ICANN host the policy accepts.
        case noICANNEndpoint
    }

    /// Records named after `homeserver`, lowest priority first (stable: equal priorities keep packet order, where the
    /// SDK shuffles them). The first alias or acceptable ICANN host wins; direct records and refused hosts are skipped.
    static func select(records: [HTTPSRecord], homeserver: String, policy: TransportSecurityPolicy) -> Selection {
        let named = records.enumerated()
            .filter { HostPolicy.normalise($0.element.name) == homeserver }
            .sorted { ($0.element.priority, $0.offset) < ($1.element.priority, $1.offset) }
            .map(\.element)
        for record in named {
            let target = HostPolicy.normalise(record.target)
            if target.isEmpty { continue }  // "" or "." : the direct endpoint
            if Z32PublicKey.isValid(target) { return .alias(target) }
            guard let kind = HostPolicy.classify(target, policy: policy),
                  case .use(let port) = port(of: record, host: target, policy: policy)
            else { continue }
            let scheme = policy.loopback?.scheme ?? .https
            return .endpoint(HomeserverEndpoint(homeserver: homeserver, scheme: scheme, host: target, hostKind: kind, port: port))
        }
        return .noICANNEndpoint
    }

    private enum Port {
        /// `nil` is the scheme's default.
        case use(Int?)
        case outOfRange
    }

    /// The record's port: 1…65535; absent, `0` or 443 is the default. Under the loopback policy `localhost` takes the
    /// policy's port (the testnet publishes its HTTP port only in a SvcParam the FFI drops).
    private static func port(of record: HTTPSRecord, host: String, policy: TransportSecurityPolicy) -> Port {
        if let loopback = policy.loopback, host == HostPolicy.localhost { return .use(loopback.port) }
        guard let port = record.port, port != 0 else { return .use(nil) }
        guard (1...65535).contains(port) else { return .outOfRange }
        return .use(port == 443 ? nil : port)
    }

    /// Why no endpoint came out of a resolution.
    enum ResolutionFailure: Error, Equatable, Sendable {
        /// The key's records could not be read (the SDK's error, verbatim).
        case records(SDKFailure)
        /// Only direct endpoints or refused hosts.
        case noICANNEndpoint
        /// Aliases deeper than `maxAliasDepth`, or a cycle.
        case aliasLoop
    }

    /// Aliases followed at most (the SDK allows 7).
    static let maxAliasDepth = 3

    /// Selects from `homeserver`'s records, following aliases through `records(for:)` up to `maxAliasDepth` with a
    /// cycle check. The endpoint keeps the original homeserver key: that is the key the cookie is bound to.
    static func resolve(
        homeserver: String,
        policy: TransportSecurityPolicy,
        records: (String) async -> Result<[HTTPSRecord], SDKFailure>
    ) async -> Result<HomeserverEndpoint, ResolutionFailure> {
        var key = homeserver
        var seen: Set<String> = [homeserver]
        for _ in 0...maxAliasDepth {
            let listed: [HTTPSRecord]
            switch await records(key) {
            case .success(let value): listed = value
            case .failure(let failure): return .failure(.records(failure))
            }
            switch select(records: listed, homeserver: key, policy: policy) {
            case .endpoint(let endpoint):
                return .success(HomeserverEndpoint(homeserver: homeserver, scheme: endpoint.scheme, host: endpoint.host, hostKind: endpoint.hostKind, port: endpoint.port))
            case .noICANNEndpoint:
                return .failure(.noICANNEndpoint)
            case .alias(let next):
                guard seen.insert(next).inserted else { return .failure(.aliasLoop) }
                key = next
            }
        }
        return .failure(.aliasLoop)
    }
}

#if DEBUG
extension HomeserverEndpoint {
    /// Tests only: an endpoint that skips the record selector (URLProtocol stubs on made-up hosts). The transport
    /// still refuses it unless the policy allows it.
    static func testing(homeserver: String = SDKFixtures.productionHomeserver, scheme: Scheme = .https, host: String, hostKind: HostKind = .dns, port: Int? = nil) -> HomeserverEndpoint {
        HomeserverEndpoint(homeserver: homeserver, scheme: scheme, host: host, hostKind: hostKind, port: port)
    }
}

extension ResolvedStorage {
    /// Tests only.
    static func testing(endpoint: HomeserverEndpoint, route: StorageRoute = .pathAddressed, features: Set<String> = [StorageFeature.pathAddressedStorage]) -> ResolvedStorage {
        ResolvedStorage(endpoint: endpoint, route: route, features: features)
    }
}
#endif
