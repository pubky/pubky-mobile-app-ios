import Foundation

/// Where the signed-in user's blobs go: the user's homeserver key (`getHomeserver`), its ICANN endpoint
/// (`resolveHttps` through `HTTPSRecordSelector`), and the route `/info` asks for. Uncached: one resolution per publish
/// or save, two lane calls and a `GET /info`, is cheap next to the uploads.
///
/// The cookie only ever goes to the endpoint this returns: the owner's own signed homeserver record names it, and
/// `HTTPSRecordSelector` and `TransportSecurityPolicy` decide which hosts are acceptable.
struct HomeserverStorageResolver: Sendable {
    /// Why no storage came out. Fixed cases: nothing from the SDK's free text is kept.
    enum Failure: Error, Equatable, Sendable {
        /// The user's `_pubky` record names no homeserver.
        case homeserverNotFound
        /// A PKARR lookup failed (DHT, relay, network): the user can try again.
        case homeserverUnreachable
        /// The homeserver publishes no HTTPS record, only direct (PubkyTLS) endpoints, or no host the policy accepts.
        case noICANNEndpoint
        /// Aliases deeper than `HTTPSRecordSelector.maxAliasDepth`, or a cycle.
        case aliasLoop
        /// The SDK refused the key, or answered in a shape this build does not know.
        case invalidResponse
    }

    let sdk: any PubkySDKClient
    let transport: any BlobTransport
    let policy: TransportSecurityPolicy

    init(sdk: any PubkySDKClient, transport: any BlobTransport, policy: TransportSecurityPolicy = .production) {
        self.sdk = sdk
        self.transport = transport
        self.policy = policy
    }

    /// The owner's storage. A failed `/info` is not a failure: it means the legacy route, as the SDK does.
    func storage(for owner: String) async throws(Failure) -> ResolvedStorage {
        let homeserver: String
        switch SDKResponseDecoder.homeserver(from: await sdk.getHomeserver(pubky: owner)) {
        case .success(let key): homeserver = key
        case .failure(let failure): throw Self.homeserverFailure(failure)
        }

        let result = await HTTPSRecordSelector.resolve(homeserver: homeserver, policy: policy) { key in
            SDKResponseDecoder.httpsRecords(from: await sdk.resolveHttps(publicKey: key))
        }
        let endpoint: HomeserverEndpoint
        switch result {
        case .success(let value): endpoint = value
        case .failure(.records(let failure)): throw Self.recordsFailure(failure)
        case .failure(.noICANNEndpoint): throw .noICANNEndpoint
        case .failure(.aliasLoop): throw .aliasLoop
        }

        let info = await transport.info(at: endpoint)
        return ResolvedStorage(endpoint: endpoint, features: info.features ?? [])
    }

    // MARK: SDK messages (pubky-core-ffi 74fea50 `get_homeserver`, `resolve_https`; re-check on a pin bump)

    static let noHomeserverMessage = "No homeserver found for this public key"
    static let homeserverLookupPrefix = "Failed to get homeserver: "
    static let noHTTPSRecordsMessage = "No HTTPS records found"
    static let noSignedPacketPrefix = "No signed packet found: "

    static func homeserverFailure(_ failure: SDKFailure) -> Failure {
        guard case .sdk(let message) = failure else { return .invalidResponse }
        if message == noHomeserverMessage { return .homeserverNotFound }
        if message.hasPrefix(homeserverLookupPrefix) { return .homeserverUnreachable }
        return .invalidResponse
    }

    static func recordsFailure(_ failure: SDKFailure) -> Failure {
        guard case .sdk(let message) = failure else { return .invalidResponse }
        if message == noHTTPSRecordsMessage { return .noICANNEndpoint }
        if message.hasPrefix(noSignedPacketPrefix) { return .homeserverUnreachable }
        return .invalidResponse
    }
}
