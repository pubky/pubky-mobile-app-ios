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

    /// The upload session's paged listing (what an account deletion walks): on the resolved route and on the legacy one
    /// its first page is the FFI's, and the cursor pages to the end. Read-only and without a session.
    @Test func appDirectoryListingMatchesTheFFIAndPages() async throws {
        let transport = URLSessionBlobTransport(session: .homeserverUploads(), builder: StorageRequestBuilder(policy: .production))
        let resolved = try await HomeserverStorageResolver(sdk: sdk, transport: transport).storage(for: Self.account)
        let legacy = ResolvedStorage(endpoint: resolved.endpoint, features: [])
        let directory = "pubky://\(Self.account)/pub/pubky.app/"

        // The FFI lists the homeserver's default page: the first 100 files.
        let listed = await sdk.listPublic(url: directory)
        let data = try #require(listed.count == 2 && listed[0] == "false" ? listed[1].data(using: .utf8) : nil, "the FFI lists the directory: \(listed)")
        let ffiFirstPage = try JSONDecoder().decode([String].self, from: data)

        for storage in [resolved, legacy] {
            let first = try await transport.listPage(owner: Self.account, cursor: nil, limit: 100, at: storage)
            #expect(first == ffiFirstPage, "the first page on \(storage.route), \(first.count) vs the FFI's \(ffiFirstPage.count)")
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
