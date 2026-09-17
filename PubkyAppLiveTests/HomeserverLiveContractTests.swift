import Foundation
import Testing
@testable import PubkyApp

/// Public-storage reads through `pubky-core-ffi` for the live account: feeds, settings and mutes
/// must list and parse the way the web app writes them.
@Suite(.serialized)
struct HomeserverLiveContractTests {
    static let account = NexusLiveContractTests.account

    let sdk = LivePubkySDKClient()

    @Test func customFeedsListAndParse() async throws {
        let repository = CustomFeedsRepository(sdk: sdk, cache: .inMemoryOnly())
        let feeds = try await repository.fetch(Self.account)
        // Compare against the raw listing so a parse regression shows as a dropped feed.
        let listed = await sdk.listPublic(url: CustomFeedsRepository.directory(for: Self.account))
        guard listed.count == 2, listed[0] == "false", let data = listed[1].data(using: .utf8) else { return }
        let urls = try JSONDecoder().decode([String].self, from: data)
        #expect(feeds.count == urls.count, "\(urls.count - feeds.count) feed file(s) failed to parse")
    }

    @Test func settingsDocumentParses() async throws {
        let service = PreferencesSyncService(sdk: sdk, store: InMemorySessionStore(), pubky: Self.account)
        let document = try await service.fetchSettings()
        // An account that never saved settings legitimately has none.
        if let document {
            #expect(document.version >= 1)
            #expect(document.updatedAt > 0)
        }
        let mutes = try await service.fetchMutes()
        #expect(mutes.allSatisfy { $0.count == 52 }, "mute entries should be bare pubkys")
    }
}
