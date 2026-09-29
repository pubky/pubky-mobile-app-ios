import Foundation
import Testing
@testable import PubkyApp

/// User search prefixes are typed text: display names with spaces, accents and emoji. Each one must
/// be exactly one percent-encoded path segment, byte for byte what the web's `encodeURIComponent` sends.
struct NexusSearchEndpointsTests {
    let endpoints = NexusEndpoints(configuration: .production)

    @Test(arguments: [
        ("John Carvalho", "John%20Carvalho"),
        ("José", "Jos%C3%A9"),
        ("Rocket🚀", "Rocket%F0%9F%9A%80"),
        ("👩🏽‍💻 Alice", "%F0%9F%91%A9%F0%9F%8F%BD%E2%80%8D%F0%9F%92%BB%20Alice"),
        ("a/b", "a%2Fb"),
        ("x+y=z&w", "x%2By%3Dz%26w"),
        ("50% off?#now", "50%25%20off%3F%23now"),
        ("it's (a) ~ *!", "it's%20(a)%20~%20*!"),
        ("O’Brien", "O%E2%80%99Brien"),
        ("john_doe-1.2", "john_doe-1.2"),
        ("..", "%2E%2E"),
    ])
    func nameSearchEncodesOneSegment(prefix: String, encoded: String) throws {
        let url = endpoints.searchUsers(prefix: prefix, limit: 10)
        #expect(url.absoluteString == "https://nexus.pubky.app/v0/search/users/by_name/\(encoded)?limit=10")
        try expectOneSegment(url, after: "by_name", decodesTo: prefix)
    }

    @Test(arguments: [("abc", "abc"), ("8pinxx", "8pinxx"), ("o1gg/96", "o1gg%2F96")])
    func idSearchEncodesOneSegment(prefix: String, encoded: String) throws {
        let url = endpoints.searchUsers(byID: prefix, limit: 10)
        #expect(url.absoluteString == "https://nexus.pubky.app/v0/search/users/by_id/\(encoded)?limit=10")
        try expectOneSegment(url, after: "by_id", decodesTo: prefix)
    }

    @Test func tagSearchEncodesOneSegmentToo() throws {
        let url = endpoints.searchTags(prefix: "web 3/dev", limit: 5)
        #expect(url.absoluteString == "https://nexus.pubky.app/v0/search/tags/by_prefix/web%203%2Fdev?limit=5")
        try expectOneSegment(url, after: "by_prefix", decodesTo: "web 3/dev")
    }

    @Test func theLimitStaysAQueryParameter() throws {
        let url = endpoints.searchUsers(byID: "abc", limit: 7)
        let items = try #require(URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems)
        #expect(items == [URLQueryItem(name: "limit", value: "7")])
    }

    /// The route is `v0/search/<kind>/<route>/<prefix>`: five segments, the last one the prefix.
    private func expectOneSegment(_ url: URL, after route: String, decodesTo prefix: String) throws {
        let components = try #require(URLComponents(url: url, resolvingAgainstBaseURL: false))
        let segments = components.percentEncodedPath.split(separator: "/", omittingEmptySubsequences: false).map(String.init)
        #expect(segments.count == 6, "a leading empty segment plus v0, search, kind, route and the prefix: \(segments)")
        #expect(segments.dropLast().last == route)
        #expect(segments.last?.removingPercentEncoding == prefix)
    }

    @Test func encodePathSegmentMatchesEncodeURIComponent() {
        #expect(NexusEndpoints.encodePathSegment("") == "")
        #expect(NexusEndpoints.encodePathSegment("AZaz09-_.!~*'()") == "AZaz09-_.!~*'()")
        #expect(NexusEndpoints.encodePathSegment(" \"<>[]{}|\\^`;:@&=+$,/?#%") == "%20%22%3C%3E%5B%5D%7B%7D%7C%5C%5E%60%3B%3A%40%26%3D%2B%24%2C%2F%3F%23%25")
        #expect(NexusEndpoints.encodePathSegment(".") == "%2E")
        #expect(NexusEndpoints.encodePathSegment(".a") == ".a")
    }
}

struct NexusSearchRepositoryTests {
    private func makeRepository(_ http: FakeHTTPClient) -> NexusRepository {
        NexusRepository(client: NexusClient(http: http), endpoints: NexusEndpoints(configuration: .production), cache: .inMemoryOnly())
    }

    @Test func searchByIDHydratesTheIDsInOrder() async throws {
        let http = FakeHTTPClient(NexusFixtures.responder())
        let users = try await makeRepository(http).searchUsers(byID: "8pinxx", viewer: NexusFixtures.author)
        #expect(users.map(\.id) == [SDKFixtures.pubky])
        #expect(users.map(\.name) == ["Satoshi"])
        let paths = http.requests.compactMap { $0.url?.path }
        #expect(paths.first == "/v0/search/users/by_id/8pinxx")
        #expect(paths.contains("/v0/stream/users/by_ids"))
    }

    @Test func searchByIDWithNoMatchesSkipsTheHydrationRequest() async throws {
        let http = FakeHTTPClient(NexusFixtures.responder())
        let users = try await makeRepository(http).searchUsers(byID: "zzzz", viewer: NexusFixtures.author)
        #expect(users.isEmpty)
        #expect(http.requests.count == 1)
    }

    @Test func searchByNameSendsTheEncodedPrefixAndTheLimit() async throws {
        let http = FakeHTTPClient(NexusFixtures.responder())
        _ = try await makeRepository(http).searchUserIDs(prefix: "John Carvalho", limit: 3)
        #expect(http.requests.first?.url?.absoluteString == "https://nexus.pubky.app/v0/search/users/by_name/John%20Carvalho?limit=3")
    }

    @Test func userDetailsKeepTheOrderOfTheIDsAndDropUnknownOnes() async throws {
        let http = FakeHTTPClient(NexusFixtures.responder())
        let users = try await makeRepository(http).userDetails(ordered: [SDKFixtures.pubky, "unknown", NexusFixtures.author], viewer: nil)
        #expect(users.map(\.id) == [SDKFixtures.pubky, NexusFixtures.author])
    }
}
