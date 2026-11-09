import Foundation

/// Where the signed-in user's blobs go: the user's homeserver key (`getHomeserver`), its ICANN endpoint
/// (`resolveHttps` through `HTTPSRecordSelector`), and the route `/info` asks for. Uncached: one resolution per publish
/// or save, two PKARR lookups and a `GET /info`, is cheap next to the uploads.
///
/// The owner's own signed homeserver record names the endpoint this returns, and `HTTPSRecordSelector` and
/// `TransportSecurityPolicy` decide which hosts are acceptable.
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
        /// The SDK refused the key, or answered in a way a PKARR lookup should not.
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
        let found: String?
        do throws(PublicReadError) {
            found = try await sdk.getHomeserver(pubky: owner)
        } catch {
            throw Self.lookupFailure(error)
        }
        guard let homeserver = found else { throw .homeserverNotFound }

        let result = await HTTPSRecordSelector.resolve(homeserver: homeserver, policy: policy) { key in
            do throws(PublicReadError) {
                return .success(try await sdk.resolveHttps(publicKey: key))
            } catch {
                return .failure(error)
            }
        }
        let endpoint: HomeserverEndpoint
        switch result {
        case .success(let value): endpoint = value
        case .failure(.records(let failure)): throw Self.lookupFailure(failure)
        case .failure(.noICANNEndpoint): throw .noICANNEndpoint
        case .failure(.aliasLoop): throw .aliasLoop
        }

        let info = await transport.info(at: endpoint)
        return ResolvedStorage(endpoint: endpoint, features: info.features ?? [])
    }

    /// A failed PKARR lookup. "No homeserver" and "no records" are answers, not failures: they never get here.
    private static func lookupFailure(_ error: PublicReadError) -> Failure {
        error == .unreachable ? .homeserverUnreachable : .invalidResponse
    }
}
