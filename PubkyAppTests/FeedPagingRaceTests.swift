import Foundation
import os
import Testing
@testable import PubkyApp

private let author = SDKFixtures.pubky

/// Ten posts `<prefix>00…09`, newest first from `base`, the size of one Nexus page.
private func page(_ prefix: String, base: Int64) -> Data {
    NexusFixtures.data((0..<10).map { index in
        NexusFixtures.postJSON(id: "\(prefix)\(index)", author: author, content: "\(prefix) \(index)", indexedAt: base - Int64(index))
    })
}

private func ids(_ prefix: String) -> [String] { (0..<10).map { "\(author):\(prefix)\($0)" } }

/// One page of users `<prefix>0…`, the size of a Nexus users page.
private func userPage(_ prefix: String) -> Data {
    NexusFixtures.data((0..<NexusPolicy.usersPerPage).map { NexusFixtures.userJSON(id: "\(prefix)\($0)", name: "\(prefix) \($0)") })
}

private func isOlderPageRequest(_ request: URLRequest) -> Bool {
    guard let url = request.url, url.path.hasSuffix("/v0/stream/posts") else { return false }
    let names = URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems?.map(\.name) ?? []
    return names.contains("start") || names.contains("skip")
}

/// A Nexus whose first page is `NEW…`, whose later first pages (refreshes) are `FRESH…`, and whose older pages
/// are `OLD…`. Everything else (users, files) is the fixtures'.
private func pagedNexus() -> FakeHTTPClient {
    let firstPages = OSAllocatedUnfairLock(initialState: 0)
    return FakeHTTPClient { request in
        guard let url = request.url, url.path.hasSuffix("/v0/stream/posts") else { return NexusFixtures.responder()(request) }
        if isOlderPageRequest(request) { return .http(status: 200, body: page("OLD", base: 1_000_000)) }
        let count = firstPages.withLock { value -> Int in
            value += 1
            return value
        }
        return .http(status: 200, body: count == 1 ? page("NEW", base: 3_000_000) : page("FRESH", base: 4_000_000))
    }
}

@MainActor
private func makeModel(_ http: FakeHTTPClient, filter: FeedFilter = FeedFilter(reach: .all)) -> HomeTimelineModel {
    let repository = NexusRepository(client: NexusClient(http: http), endpoints: NexusEndpoints(configuration: .production), cache: .inMemoryOnly())
    return HomeTimelineModel(repository: repository, viewer: SDKFixtures.pubky, filter: filter)
}

/// Paging asks for "the page after the last post I have"; that stops being true when the list is replaced
/// while the request is out.
@MainActor
struct FeedPagingRaceTests {
    @Test(.timeLimit(.minutes(1))) func aPageRequestedBeforeARefreshIsDroppedWhenItLandsAfterIt() async {
        let http = pagedNexus()
        let model = makeModel(http)
        await model.onAppear()
        #expect(model.posts.map(\.id) == ids("NEW"))

        http.hold(matching: isOlderPageRequest)
        let paging = Task { await model.loadMore() }
        await http.waitUntilHeld(1)
        #expect(model.isLoadingMore)

        await model.refresh()
        #expect(model.posts.map(\.id) == ids("FRESH"), "the refresh replaced the list")
        #expect(!model.isLoadingMore, "the page in flight no longer holds up paging of the new list")

        http.releaseHeld()
        await paging.value

        #expect(model.posts.map(\.id) == ids("FRESH"), "the older page was for the old list: appended, it would leave a gap")
        #expect(model.lastError == nil)
        #expect(!model.reachedEnd)
    }

    @Test(.timeLimit(.minutes(1))) func theNewListCanPageWhileTheStaleRequestIsStillOut() async {
        let http = pagedNexus()
        let model = makeModel(http)
        await model.onAppear()

        http.hold(matching: isOlderPageRequest)
        let stale = Task { await model.loadMore() }
        await http.waitUntilHeld(1)
        await model.refresh()

        // Held, like the first: this one belongs to the new list.
        let current = Task { await model.loadMore() }
        await http.waitUntilHeld(2)
        #expect(model.isLoadingMore)

        http.releaseHeld()
        await stale.value
        await current.value

        #expect(model.posts.map(\.id) == ids("FRESH") + ids("OLD"), "one older page, from the new list's own request")
        #expect(!model.isLoadingMore)
    }

    @Test(.timeLimit(.minutes(1))) func aPageRequestedBeforeAFilterRoundTripIsDroppedEvenThoughTheFilterMatchesAgain() async {
        let http = pagedNexus()
        let filter = FeedFilter(reach: .all)
        let model = makeModel(http, filter: filter)
        await model.onAppear()

        http.hold(matching: isOlderPageRequest)
        let paging = Task { await model.loadMore() }
        await http.waitUntilHeld(1)

        // Away and back: the filter the page was asked for is the filter again, but the list was replaced twice.
        await model.apply(filter: FeedFilter(reach: .all, sort: .popularity))
        await model.apply(filter: filter)
        http.releaseHeld()
        await paging.value

        #expect(model.posts.count == 10, "no older page was appended to the reloaded list: \(model.posts.map(\.id))")
        #expect(!model.posts.contains { $0.details.id.hasPrefix("OLD") })
    }

    @Test(.timeLimit(.minutes(1))) func aRowThatGoesAwayLeavesThePageToLandWithoutASecondRequest() async {
        let http = pagedNexus()
        let model = makeModel(http)
        await model.onAppear()

        // The row that starts the load scrolls away (or is re-created): its task is cancelled, the page is not.
        http.hold(matching: isOlderPageRequest)
        let paging = Task { await model.loadMore() }
        await http.waitUntilHeld(1)
        paging.cancel()

        // The row asks again when it comes back, while the page is still out: no second request.
        await model.loadMore()
        #expect(http.requests.filter(isOlderPageRequest).count == 1)

        http.releaseHeld()
        await paging.value
        #expect(model.lastError == nil, "nothing failed: no \"Couldn't reach Pubky\" over a good list")
        #expect(!model.isLoadingMore)
        #expect(!model.reachedEnd)
        #expect(model.posts.map(\.id) == ids("NEW") + ids("OLD"))
    }

    @Test func aRealNetworkFailureOfAPageStillShowsTheError() async {
        let firstPages = OSAllocatedUnfairLock(initialState: 0)
        let http = FakeHTTPClient { request in
            if isOlderPageRequest(request) { return .failure }
            let count = firstPages.withLock { value -> Int in
                value += 1
                return value
            }
            return count == 1 ? .http(status: 200, body: page("NEW", base: 3_000_000)) : NexusFixtures.responder()(request)
        }
        let model = makeModel(http)
        await model.onAppear()
        await model.loadMore()
        #expect(model.lastError == .network)
        #expect(model.posts.map(\.id) == ids("NEW"))
    }
}

/// `HTTPClient` that always throws `error`.
private struct ThrowingHTTPClient: HTTPClient {
    let error: any Error
    func data(for request: URLRequest) async throws -> (Data, HTTPURLResponse) { throw error }
}

struct NexusCancellationMappingTests {
    private let url = URL(string: "https://nexus.example/v0/stream/posts")!

    @Test func cancellationIsNotANetworkFailure() async {
        for error: any Error in [CancellationError(), URLError(.cancelled)] {
            let client = NexusClient(http: ThrowingHTTPClient(error: error))
            await #expect(throws: NexusError.cancelled) { try await client.get([String].self, from: url) }
            await #expect(throws: NexusError.cancelled) { try await client.post([String].self, to: url, body: ["a"]) }
        }
    }

    @Test func realTransportFailuresStayNetworkErrors() async {
        for code in [URLError.notConnectedToInternet, .timedOut, .networkConnectionLost, .cannotFindHost] {
            let client = NexusClient(http: ThrowingHTTPClient(error: URLError(code)))
            await #expect(throws: NexusError.network) { try await client.get([String].self, from: url) }
        }
    }
}

/// Paging is asked for by a row's `.task`, which SwiftUI cancels when it re-creates the row (a `List` does that to
/// a row on screen when its height changes, e.g. a link preview's cover arriving). The page must survive it:
/// the row stays on screen and would never ask again (seen on device: the feed stopped after nine posts).
@MainActor
struct PagingSurvivesRowCancellationTests {
    @Test(.timeLimit(.minutes(1))) func aTimelinePageLandsEvenWhenTheRowThatAskedIsCancelled() async {
        let http = pagedNexus()
        let model = makeModel(http)
        await model.onAppear()

        http.hold(matching: isOlderPageRequest)
        let row = Task { await model.loadMore() }
        await http.waitUntilHeld(1)
        row.cancel()
        http.releaseHeld()
        await row.value

        #expect(model.posts.map(\.id) == ids("NEW") + ids("OLD"), "the page was appended, not dropped as cancelled")
        #expect(!model.isLoadingMore)
        #expect(model.lastError == nil)
    }

    @Test(.timeLimit(.minutes(1))) func aUserListPageLandsEvenWhenTheRowThatAskedIsCancelled() async throws {
        let isOlderUsers: @Sendable (URLRequest) -> Bool = { request in
            guard let url = request.url, url.path.hasSuffix("/v0/stream/users") else { return false }
            return URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems?.contains { $0.name == "skip" } == true
        }
        let http = FakeHTTPClient { request in
            guard let url = request.url, url.path.hasSuffix("/v0/stream/users") else { return NexusFixtures.responder()(request) }
            return .http(status: 200, body: isOlderUsers(request) ? userPage("older") : userPage("first"))
        }
        let repository = NexusRepository(client: NexusClient(http: http), endpoints: NexusEndpoints(configuration: .production), cache: .inMemoryOnly())
        let model = UserListModel(repository: repository, source: .followers, pubky: author, viewer: author)
        await model.onAppear()
        let last = try #require(model.users.last)

        http.hold(matching: isOlderUsers)
        let row = Task { await model.loadMoreIfNeeded(currentItem: last) }
        await http.waitUntilHeld(1)
        row.cancel()
        http.releaseHeld()
        await row.value

        #expect(model.users.count == 2 * NexusPolicy.usersPerPage, "the page was appended")
        #expect(!model.reachedEnd, "a cancelled request is not the end of the list")
        #expect(!model.isLoadingMore)
    }
}
