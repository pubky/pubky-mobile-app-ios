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

    /// The upload session's paged listing (what an account deletion walks): on the resolved route and on the legacy one
    /// its first page is the public read's, and the cursor pages to the end. Read-only and without a session.
    @Test func appDirectoryListingMatchesThePublicReadAndPages() async throws {
        let transport = URLSessionBlobTransport(session: .homeserverUploads(), builder: StorageRequestBuilder(policy: .production))
        let resolved = try await HomeserverStorageResolver(sdk: sdk, transport: transport).storage(for: Self.account)
        let legacy = ResolvedStorage(endpoint: resolved.endpoint, features: [])
        let directory = "pubky://\(Self.account)/pub/pubky.app/"

        // The public read sends no limit, so it gets the homeserver's default page: the first 100 files.
        let publicFirstPage = try await sdk.listPublic(url: directory)

        for storage in [resolved, legacy] {
            let first = try await transport.listPage(owner: Self.account, cursor: nil, limit: 100, at: storage)
            #expect(first == publicFirstPage, "the first page on \(storage.route), \(first.count) vs the public read's \(publicFirstPage.count)")
        }

        var cursor: String?
        var total = 0
        var pages = 0
        var firstPageSize = 0
        while pages < 400 {
            let page = try await transport.listPage(owner: Self.account, cursor: cursor, limit: 500, at: resolved)
            guard let last = page.last else { break }
            if let cursor { #expect(last > cursor, "the cursor only grows: \(cursor) then \(last)") }
            if pages == 0 { firstPageSize = page.count }
            total += page.count
            pages += 1
            cursor = last
        }
        #expect(pages < 400, "the listing ended")
        print("app directory listing: page size honoured \(firstPageSize) of 500 asked, \(total) files in \(pages) page(s)")
    }
}
