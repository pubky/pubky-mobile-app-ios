import Foundation
import Testing
@testable import PubkyApp

private let owner = SDKFixtures.pubky
private let homeserver = SDKFixtures.productionHomeserver

/// One resolution per publish: homeserver key, ICANN endpoint, `/info` route (lean upload plan §3, big plan §3.1).
struct HomeserverStorageResolverTests {
    private let sdk = FakePubkySDKClient()
    private let transport = FakeBlobTransport()

    private func resolver() -> HomeserverStorageResolver {
        HomeserverStorageResolver(sdk: sdk, transport: transport)
    }

    private func scriptProduction() {
        sdk.setHomeserverResponse(SDKFixtures.homeserverResponse(), for: owner)
        sdk.setHTTPSResponse(SDKFixtures.httpsRecordsResponse(), for: homeserver)
    }

    /// The failure of one resolution for `owner`, or nil when it resolved.
    private func failure() async -> HomeserverStorageResolver.Failure? {
        do {
            _ = try await resolver().storage(for: owner)
            return nil
        } catch {
            return error
        }
    }

    @Test func productionResolvesToThePathAddressedRouteOnHomeserverPubkyApp() async throws {
        scriptProduction()
        let storage = try await resolver().storage(for: owner)
        #expect(storage.endpoint.host == "homeserver.pubky.app")
        #expect(storage.endpoint.scheme == .https)
        #expect(storage.endpoint.port == nil)
        #expect(storage.homeserver == homeserver)
        #expect(storage.route == .pathAddressed)
        #expect(sdk.homeserverCalls == [owner])
        #expect(sdk.httpsCalls == [homeserver], "one lookup: no alias")
        #expect(transport.featureCalls.map(\.host) == ["homeserver.pubky.app"])
    }

    @Test func aFailedInfoFallsBackToTheLegacyRoute() async throws {
        scriptProduction()
        transport.scriptInfo(ProbeResponse(errorCode: .timedOut))
        let storage = try await resolver().storage(for: owner)
        #expect(storage.route == .legacy)
        #expect(storage.features.isEmpty)
        #expect(storage.endpoint.host == "homeserver.pubky.app")
    }

    @Test func infoWithoutPathAddressingIsTheLegacyRoute() async throws {
        scriptProduction()
        transport.setFeatures([])
        #expect(try await resolver().storage(for: owner).route == .legacy)
    }

    @Test func homeserverLookupFailuresHaveFixedCases() async {
        let cases: [([String], HomeserverStorageResolver.Failure)] = [
            (["true", "No homeserver found for this public key"], .homeserverNotFound),
            (["true", "Failed to get homeserver: DHT timeout"], .homeserverUnreachable),
            (["true", "Invalid public key: Invalid length"], .invalidResponse),
            (["false", "not-a-key"], .invalidResponse),
            (["garbage"], .invalidResponse),
        ]
        for (response, expected) in cases {
            sdk.setHomeserverResponse(response, for: owner)
            #expect(await failure() == expected, "\(response)")
        }
        #expect(transport.featureCalls.isEmpty, "nothing reached the network")
    }

    @Test func recordFailuresHaveFixedCases() async {
        sdk.setHomeserverResponse(SDKFixtures.homeserverResponse(), for: owner)
        let cases: [([String], HomeserverStorageResolver.Failure)] = [
            (["true", "No HTTPS records found"], .noICANNEndpoint),
            (["true", "No signed packet found: not found"], .homeserverUnreachable),
            (["false", "not json"], .invalidResponse),
            (SDKFixtures.httpsRecordsResponse(#"{"https_records":[{"name":"\#(homeserver)","priority":1,"target":"","port":6287}]}"#), .noICANNEndpoint),
            (SDKFixtures.httpsRecordsResponse(#"{"https_records":[{"name":"\#(homeserver)","priority":1,"target":"hs.local"}]}"#), .noICANNEndpoint),
        ]
        for (response, expected) in cases {
            sdk.setHTTPSResponse(response, for: homeserver)
            #expect(await failure() == expected, "\(response)")
        }
        #expect(transport.featureCalls.isEmpty)
    }

    @Test func anAliasIsFollowedAndTheEndpointKeepsTheUsersHomeserverKey() async throws {
        let alias = NexusFixtures.author
        sdk.setHomeserverResponse(SDKFixtures.homeserverResponse(), for: owner)
        sdk.setHTTPSResponse(SDKFixtures.httpsRecordsResponse(#"{"https_records":[{"name":"\#(homeserver)","priority":1,"target":"\#(alias)"}]}"#), for: homeserver)
        sdk.setHTTPSResponse(SDKFixtures.httpsRecordsResponse(#"{"https_records":[{"name":"\#(alias)","priority":1,"target":"hs.example.org"}]}"#), for: alias)
        let storage = try await resolver().storage(for: owner)
        #expect(storage.endpoint.host == "hs.example.org")
        #expect(storage.homeserver == homeserver)
        #expect(sdk.httpsCalls == [homeserver, alias])
    }

    @Test func anAliasCycleIsRefused() async {
        let alias = NexusFixtures.author
        sdk.setHomeserverResponse(SDKFixtures.homeserverResponse(), for: owner)
        sdk.setHTTPSResponse(SDKFixtures.httpsRecordsResponse(#"{"https_records":[{"name":"\#(homeserver)","priority":1,"target":"\#(alias)"}]}"#), for: homeserver)
        sdk.setHTTPSResponse(SDKFixtures.httpsRecordsResponse(#"{"https_records":[{"name":"\#(alias)","priority":1,"target":"\#(homeserver)"}]}"#), for: alias)
        #expect(await failure() == .aliasLoop)
    }
}
