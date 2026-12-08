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
        http.requests.filter { $0.url?.path.hasSuffix("/v1/user/\(pubky)/tags") == true }
    }

    /// Answers a tags route by offset: `pages[skip]`, or a failure for an offset it has no page for.
    private func fakeHTTP(answering path: String, _ pages: [Int: Data]) -> FakeHTTPClient {
        FakeHTTPClient { request in
            guard let url = request.url, url.path.hasSuffix(path) else { return NexusFixtures.responder()(request) }
            let skip = URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems?.first { $0.name == "skip_tags" }?.value.flatMap(Int.init) ?? 0
            return pages[skip].map { .http(status: 200, body: $0) } ?? .failure
        }
    }

    private func repository(_ http: FakeHTTPClient) -> NexusRepository {
        NexusRepository(client: NexusClient(http: http), endpoints: NexusEndpoints(configuration: .production), cache: .inMemoryOnly())
    }

    /// Answers `v0/user/{id}/tags` by offset.
    private func model(_ pages: [Int: Data]) -> (ProfileTagsModel, FakeHTTPClient) {
        let http = fakeHTTP(answering: "/v1/user/\(pubky)/tags", pages)
        return (ProfileTagsModel(repository: repository(http), pubky: pubky, viewer: NexusFixtures.author), http)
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

    /// A post's tags page the same way on the post's own route (web `NexusPostService.getPostTags`), for the card's
    /// expanded tags.
    @Test func aPostsTagsPageOnThePostsRouteAsTheViewer() async throws {
        let author = NexusFixtures.author
        let id = "0035Q4D3H1SF0"
        let path = "/v1/post/\(author)/\(id)/tags"
        let size = NexusPolicy.postTagsPerPage
        let http = fakeHTTP(answering: path, [
            0: tagsPage((0..<size).map { "a\($0)" }),
            size: tagsPage(["b0"]),
        ])
        let model = ProfileTagsModel(repository: repository(http), postAuthor: author, postID: id, viewer: pubky)

        await model.onAppear()
        #expect(model.hasLoaded)
        #expect(!model.reachedEnd, "a full page is not the end")

        await model.loadMoreIfNeeded(currentLabel: "a\(size - 1)")
        #expect(model.tags.count == size + 1)
        #expect(model.reachedEnd, "a short page is the end")

        let requests = http.requests.filter { $0.url?.path.hasSuffix(path) == true }
        #expect(requests.compactMap { query($0, "skip_tags") } == ["0", "\(size)"])
        #expect(requests.compactMap { query($0, "limit_tags") } == ["\(size)", "\(size)"])
        let first = try #require(requests.first)
        #expect(query(first, "viewer_id") == pubky)
    }
}
