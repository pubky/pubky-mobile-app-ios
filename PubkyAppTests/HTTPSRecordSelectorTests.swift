import Foundation
import Testing
@testable import PubkyApp

private let hs = SDKFixtures.productionHomeserver
private let aliasKey = SDKFixtures.pubky

private func record(_ target: String, priority: Int = 10, port: Int? = nil, name: String = hs) -> HTTPSRecord {
    HTTPSRecord(name: name, priority: priority, target: target, port: port)
}

private func select(_ records: [HTTPSRecord], policy: TransportSecurityPolicy = .production) -> HTTPSRecordSelector.Selection {
    HTTPSRecordSelector.select(records: records, homeserver: hs, policy: policy)
}

/// The endpoint one ICANN record gives under production, or `nil`.
private func endpoint(for target: String, port: Int? = nil) -> HomeserverEndpoint? {
    if case .endpoint(let endpoint) = select([record(target, port: port)]) { return endpoint }
    return nil
}

/// Which HTTPS record a blob goes to: the first ICANN record, the host rules, the port rules.
struct HTTPSRecordSelectorTests {
    @Test func productionFixtureSelectsHomeserverPubkyApp() throws {
        let records = try SDKResponseDecoder.httpsRecords(from: SDKFixtures.httpsRecordsResponse()).get()
        guard case .endpoint(let endpoint) = select(records) else { Issue.record("no endpoint"); return }
        #expect(endpoint.host == "homeserver.pubky.app")
        #expect(endpoint.scheme == .https)
        #expect(endpoint.hostKind == .dns)
        #expect(endpoint.port == nil)
        #expect(endpoint.homeserver == hs)
    }

    @Test func testnetFixtureIsLocalhostOnlyUnderTheLoopbackPolicy() {
        let testnet = [record("", priority: 1, port: 6287), record("localhost", priority: 10)]
        #expect(select(testnet) == .noICANNEndpoint, "production refuses localhost")
        guard case .endpoint(let endpoint) = select(testnet, policy: .loopbackForTesting(scheme: .http, port: 6286)) else {
            Issue.record("the loopback policy accepts localhost")
            return
        }
        #expect(endpoint.scheme == .http)
        #expect(endpoint.host == "localhost")
        #expect(endpoint.port == 6286, "the policy's port: the testnet's is in a SvcParam the FFI drops")
    }

    @Test func directOnlyHasNoICANNEndpoint() {
        #expect(select([record("", priority: 1, port: 6287)]) == .noICANNEndpoint)
        #expect(select([record(".", priority: 1, port: 6287)]) == .noICANNEndpoint)
        #expect(select([]) == .noICANNEndpoint)
    }

    @Test func anAliasIsReturnedToFollow() {
        #expect(select([record(aliasKey, priority: 1)]) == .alias(aliasKey))
        #expect(select([record(aliasKey + ".", priority: 1)]) == .alias(aliasKey))
    }

    @Test func lowestPriorityWinsAndEqualPrioritiesKeepPacketOrder() {
        #expect(endpointHost(select([record("b.example.org", priority: 20), record("a.example.org", priority: 5)])) == "a.example.org")
        #expect(endpointHost(select([record("first.example.org", priority: 5), record("second.example.org", priority: 5)])) == "first.example.org")
    }

    @Test func refusedHostsAndOtherNamesAreSkipped() {
        #expect(endpointHost(select([record("localhost", priority: 1), record("ok.example.org", priority: 2)])) == "ok.example.org")
        #expect(select([record("hs.example.org", name: aliasKey)]) == .noICANNEndpoint, "a record of another key")
    }

    @Test func trailingDotsAndUpperCaseAreNormalised() {
        #expect(endpointHost(select([record("HomeServer.Pubky.App.", name: hs.uppercased() + ".")])) == "homeserver.pubky.app")
    }

    // MARK: Hosts

    @Test func publicIPv4LiteralsAreAccepted() {
        #expect(endpoint(for: "8.8.8.8")?.hostKind == .ipv4)
        #expect(endpoint(for: "34.65.156.171")?.hostKind == .ipv4)
    }

    @Test func nonPublicIPv4IsRefused() {
        for address in ["127.0.0.1", "10.1.2.3", "172.16.0.1", "172.31.255.255", "192.168.1.1", "169.254.1.1", "100.64.0.1", "0.0.0.0", "203.0.113.7", "198.51.100.1", "192.0.2.1", "198.18.0.1", "224.0.0.1", "255.255.255.255"] {
            #expect(endpoint(for: address) == nil, "\(address)")
        }
        #expect(endpoint(for: "172.32.0.1")?.hostKind == .ipv4, "just outside 172.16/12")
    }

    @Test func looseIPv4FormsAreRefused() {
        for host in ["127.1", "0x7f.1", "0x7f.0.0.1", "010.1.1.1", "01.2.3.4", "1.2.3.4.5", "256.1.1.1", "1.2.3"] {
            #expect(endpoint(for: host) == nil, "\(host)")
        }
    }

    @Test func ipv6AndNumericLastLabelsAreRefused() {
        for host in ["::1", "2001:db8::1", "[::1]", "foo.123", "123"] {
            #expect(endpoint(for: host) == nil, "\(host)")
        }
    }

    @Test func specialUseNamesAreRefused() {
        for host in ["x.local", "x.localhost", "x.internal", "x.home.arpa", "x.onion", "x.test", "x.invalid", "x.example", "x.alt", "local", "test"] {
            #expect(endpoint(for: host) == nil, "\(host)")
        }
    }

    @Test func malformedNamesAreRefused() {
        let longLabel = String(repeating: "a", count: 64) + ".org"
        let longName = String(repeating: "a.", count: 126) + "or"
        #expect(longName.utf8.count == 254)
        for host in ["a..b", "-a.org", "a-.org", longLabel, longName, "a/b.org", "a@b.org", "a:b.org", "a?b.org", "a#b.org", "exämple.org", "single", "a b.org", "a%2e.org"] {
            #expect(endpoint(for: host) == nil, "\(host)")
        }
        #expect(endpoint(for: String(repeating: "a", count: 63) + ".org") != nil, "a 63-character label is fine")
    }

    // MARK: Ports

    @Test func portsZeroAbsentAnd443AreTheDefault() {
        #expect(endpoint(for: "hs.example.org", port: nil)?.port == nil)
        #expect(endpoint(for: "hs.example.org", port: 0)?.port == nil)
        #expect(endpoint(for: "hs.example.org", port: 443)?.port == nil)
        #expect(endpoint(for: "hs.example.org", port: 8443)?.port == 8443)
        #expect(endpoint(for: "hs.example.org", port: 70000) == nil)
        #expect(endpoint(for: "hs.example.org", port: -1) == nil)
    }

    // MARK: Alias resolution

    @Test func resolutionFollowsAnAliasAndKeepsTheOriginalKey() async throws {
        let table: [String: [HTTPSRecord]] = [
            hs: [record(aliasKey, priority: 1)],
            aliasKey: [record("hs.example.org", name: aliasKey)],
        ]
        let result = await HTTPSRecordSelector.resolve(homeserver: hs, policy: .production) { key in .success(table[key] ?? []) }
        let endpoint = try result.get()
        #expect(endpoint.host == "hs.example.org")
        #expect(endpoint.homeserver == hs, "the endpoint stays bound to the user's homeserver key")
    }

    @Test func resolutionStopsOnACycleAndPassesSDKErrorsOn() async {
        let cycle: [String: [HTTPSRecord]] = [
            hs: [record(aliasKey, priority: 1)],
            aliasKey: [record(hs, name: aliasKey)],
        ]
        let looped = await HTTPSRecordSelector.resolve(homeserver: hs, policy: .production) { key in .success(cycle[key] ?? []) }
        #expect(looped == .failure(.aliasLoop))

        let missing = await HTTPSRecordSelector.resolve(homeserver: hs, policy: .production) { _ in .failure(.sdk(message: "No HTTPS records found")) }
        #expect(missing == .failure(.records(.sdk(message: "No HTTPS records found"))))

        let direct = await HTTPSRecordSelector.resolve(homeserver: hs, policy: .production) { _ in .success([record("", priority: 1, port: 6287)]) }
        #expect(direct == .failure(.noICANNEndpoint))
    }

    private func endpointHost(_ selection: HTTPSRecordSelector.Selection) -> String? {
        if case .endpoint(let endpoint) = selection { return endpoint.host }
        return nil
    }
}
