import Foundation
import Testing
@testable import PubkyApp

/// The Tagged tab lists every tag of the profile a page at a time (web `useTagged`, `USER_TAGS_PER_PAGE`), not only
/// the five the user view carries.
@MainActor
struct ProfileTagsModelTests {
    private let pubky = SDKFixtures.pubky
    private let perPage = NexusPolicy.userTagsPerPage

    private func tagsPage(_ labels: some Sequence<String>) -> Data {
        NexusFixtures.data(labels.map { ["label": $0, "taggers": [NexusFixtures.author], "taggers_count": 1, "relationship": false] as [String: Any] })
    }

    private func query(_ request: URLRequest, _ name: String) -> String? {
        request.url.flatMap { URLComponents(url: $0, resolvingAgainstBaseURL: false) }?.queryItems?.first { $0.name == name }?.value
    }

    private func tagRequests(_ http: FakeHTTPClient) -> [URLRequest] {
        http.requests.filter { $0.url?.path.hasSuffix("/v0/user/\(pubky)/tags") == true }
    }

    /// Answers `v0/user/{id}/tags` by offset: `pages[skip]`, or a failure for an offset it has no page for.
    private func model(_ pages: [Int: Data]) -> (ProfileTagsModel, FakeHTTPClient) {
        let path = "/v0/user/\(pubky)/tags"
        let http = FakeHTTPClient { request in
            guard let url = request.url, url.path.hasSuffix(path) else { return NexusFixtures.responder()(request) }
            let skip = URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems?.first { $0.name == "skip_tags" }?.value.flatMap(Int.init) ?? 0
            return pages[skip].map { .http(status: 200, body: $0) } ?? .failure
        }
        let repository = NexusRepository(client: NexusClient(http: http), endpoints: NexusEndpoints(configuration: .production), cache: .inMemoryOnly())
        return (ProfileTagsModel(repository: repository, pubky: pubky, viewer: NexusFixtures.author), http)
    }

    @Test func theFirstPageAsksForTwentyTagsAsTheViewer() async throws {
        let (model, http) = model([0: tagsPage((0..<10).map { "t\($0)" })])
        await model.onAppear()

        let request = try #require(tagRequests(http).first)
        #expect(query(request, "skip_tags") == "0")
        #expect(query(request, "limit_tags") == "20")
        #expect(query(request, "viewer_id") == NexusFixtures.author)
        #expect(model.hasLoaded)
        #expect(model.tags.count == 10)
        #expect(model.reachedEnd, "a short page is the end")
    }

    @Test func theLastRowLoadsTheNextPageByOffsetUntilAShortPage() async {
        let (model, http) = model([
            0: tagsPage((0..<perPage).map { "a\($0)" }),
            perPage: tagsPage((0..<3).map { "b\($0)" }),
        ])
        await model.onAppear()
        #expect(!model.reachedEnd, "a full page is not the end")

        await model.loadMoreIfNeeded(currentLabel: "a0")
        #expect(tagRequests(http).count == 1, "only the last row asks for more")

        await model.loadMoreIfNeeded(currentLabel: "a\(perPage - 1)")
        #expect(model.tags.map(\.label) == (0..<perPage).map { "a\($0)" } + ["b0", "b1", "b2"])
        #expect(tagRequests(http).compactMap { query($0, "skip_tags") } == ["0", "\(perPage)"])
        #expect(model.reachedEnd)

        await model.loadMore()
        #expect(tagRequests(http).count == 2, "nothing is asked after the end")
    }

    @Test func aLabelThatMovedIntoTheNextPageIsNotListedTwice() async {
        // "a19" gained taggers between the requests and shows again at the top of the second page.
        let (model, _) = model([
            0: tagsPage((0..<perPage).map { "a\($0)" }),
            perPage: tagsPage(["a\(perPage - 1)", "b0"]),
        ])
        await model.onAppear()
        await model.loadMore()
        #expect(model.tags.count == perPage + 1)
        #expect(model.tags.last?.label == "b0")
    }

    @Test func aFailedFirstPageIsNotTheEnd() async {
        let (failing, _) = model([:])
        await failing.onAppear()
        #expect(!failing.hasLoaded)
        #expect(failing.pagingError == .network)
        #expect(!failing.reachedEnd)
        #expect(!failing.isLoadingMore)
    }

    @Test func onAppearLoadsTheFirstPageOnce() async {
        let (model, http) = model([0: tagsPage((0..<perPage).map { "a\($0)" })])
        await model.onAppear()
        await model.onAppear()
        #expect(tagRequests(http).count == 1)
    }
}
