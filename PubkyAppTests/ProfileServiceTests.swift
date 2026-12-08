import Foundation
import Testing
@testable import PubkyApp

struct ProfileServiceTests {
    let configuration = AppConfiguration.production
    let pubky = SDKFixtures.pubky

    private func service(_ http: FakeHTTPClient) -> ProfileService {
        ProfileService(configuration: configuration, http: http)
    }

    @Test func buildsNexusAndAvatarURLs() {
        let s = service(FakeHTTPClient(status: 200, body: Data()))
        #expect(s.detailsURL(pubky: pubky).absoluteString == "https://nexus.pubky.app/v1/user/\(pubky)/details")
        #expect(s.avatarURL(pubky: pubky, indexedAt: 1_757_000_000_000).absoluteString == "https://nexus.pubky.app/static/avatar/\(pubky)?v=1757000000000")
    }

    @Test func successWithAvatar() async {
        let http = FakeHTTPClient(status: 200, body: FakeHTTPClient.userDetailsJSON(name: "  Satoshi ", indexedAt: 42))
        let outcome = await service(http).fetchProfile(pubky: pubky)
        #expect(outcome == .found(UserProfile(
            pubky: pubky,
            name: "Satoshi",
            avatarURL: URL(string: "https://nexus.pubky.app/static/avatar/\(pubky)?v=42")
        )))
        #expect(http.requests.first?.url?.absoluteString == "https://nexus.pubky.app/v1/user/\(pubky)/details")
    }

    @Test func noImageMeansNoAvatarURL() async {
        let http = FakeHTTPClient(status: 200, body: FakeHTTPClient.userDetailsJSON(image: nil))
        guard case .found(let profile) = await service(http).fetchProfile(pubky: pubky) else {
            Issue.record("expected found"); return
        }
        #expect(profile.avatarURL == nil)
    }

    @Test func emptyNameBecomesNil() async {
        let http = FakeHTTPClient(status: 200, body: FakeHTTPClient.userDetailsJSON(name: "   "))
        guard case .found(let profile) = await service(http).fetchProfile(pubky: pubky) else {
            Issue.record("expected found"); return
        }
        #expect(profile.name == nil)
    }

    @Test func aNullBioStillFindsTheProfile() async {
        let http = FakeHTTPClient(status: 200, body: Data(NexusStubUser.details.utf8))
        let outcome = await service(http).fetchProfile(pubky: NexusStubUser.id)
        #expect(outcome == .found(UserProfile(pubky: NexusStubUser.id, name: NexusStubUser.id, avatarURL: nil)))
    }

    @Test func notFoundNetworkFailureBadStatusAndDecoding() async {
        #expect(await service(FakeHTTPClient(status: 404, body: Data())).fetchProfile(pubky: pubky) == .notFound)
        #expect(await service(FakeHTTPClient { _ in .failure }).fetchProfile(pubky: pubky) == .failure(.network))
        #expect(await service(FakeHTTPClient(status: 500, body: Data())).fetchProfile(pubky: pubky) == .failure(.badStatus(500)))
        #expect(await service(FakeHTTPClient(status: 200, body: Data("{}".utf8))).fetchProfile(pubky: pubky) == .failure(.decoding))
    }

    @Test func mismatchedIdentityIsRejected() async {
        let http = FakeHTTPClient(status: 200, body: FakeHTTPClient.userDetailsJSON(id: "someone-else"))
        #expect(await service(http).fetchProfile(pubky: pubky) == .failure(.identityMismatch))
    }
}
