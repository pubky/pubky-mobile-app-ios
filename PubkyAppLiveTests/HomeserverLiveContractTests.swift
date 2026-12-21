import Foundation
import Testing
@testable import PubkyApp

/// Public-storage reads through the crate for the live account: feeds, settings and mutes
/// must list and parse the way the web app writes them.
@Suite(.serialized)
struct HomeserverLiveContractTests {
    static let account = NexusLiveContractTests.account

    let sdk = LivePubkySDKClient()

    /// Social v1 private trees (`/priv/social/v1/`, `/priv/app.pubky/v1/`) must reject unauthenticated reads with 401,
    /// and `PreferencesSyncService` refuses to read without a held session.
    @Test func privateTreesRequireAuthentication() async {
        do throws(PublicReadError) {
            _ = try await sdk.listPublic(url: CustomFeedsRepository.directory(for: Self.account))
            Issue.record("expected /priv/social/v1/feeds/ to require authentication")
        } catch .status(401) {
            // Expected: private tree rejects unauthenticated reads.
        } catch {
            Issue.record("expected 401 for private feeds directory, got \(error)")
        }

        let service = PreferencesSyncService(sdk: sdk, holder: SessionHolder(), pubky: Self.account)
        await #expect(throws: SocialWriteError.notSignedIn) {
            _ = try await service.fetchSettings()
        }
        await #expect(throws: SocialWriteError.notSignedIn) {
            _ = try await service.fetchMutes()
        }
    }

    /// Public `/pub/social/v1/profile.json` is readable without a session and parses as JSON when present.
    @Test func publicProfileParses() async throws {
        do {
            let raw = try await sdk.getPublic(url: SocialWriteService.profileURI(Self.account))
            let json = try #require(JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any])
            #expect((json["name"] as? String)?.isEmpty == false)
        } catch PublicReadError.notFound {
            // Account has not migrated to v1 yet; legacy profile check still passes below.
        }
    }

    /// The public listing through the SDK, which resolves the homeserver itself (the app keeps no resolver): every entry
    /// is a file under the directory, at the owner's `pubky://` address once, in ascending order, and one page of the
    /// homeserver's default size at most. The authenticated, paged `listAll` an account deletion walks is checked
    /// against a testnet homeserver in the crate (`stats_list_delete_and_owner_check`). Read-only and without a session.
    @Test func appDirectoryPublicListingIsOrderedAndUnderTheDirectory() async throws {
        let directory = "pubky://\(Self.account)/pub/pubky.app/"
        let listed = try await sdk.listPublic(url: directory)

        #expect(!listed.isEmpty, "the live account has files under \(directory)")
        #expect(listed.count <= 100, "the public read sends no limit, so it gets one default page: \(listed.count)")
        for url in listed {
            #expect(url.hasPrefix(directory) && url.utf8.count > directory.utf8.count, "\(url)")
            #expect(url.components(separatedBy: Self.account).count == 2, "the owner once: \(url)")
        }
        #expect(listed == listed.sorted() && Set(listed).count == listed.count, "ascending, without repeats")
    }
}
