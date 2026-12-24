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
    guard let url = request.url, url.path.hasSuffix("/v1/stream/posts") else { return false }
    let names = URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems?.map(\.name) ?? []
    return names.contains("start") || names.contains("skip")
}

/// A Nexus whose first page is `NEW…`, whose later first pages (refreshes) are `FRESH…`, and whose older pages
/// are `OLD…`. Everything else (users, files) is the fixtures'.
private func pagedNexus() -> FakeHTTPClient {
    let firstPages = OSAllocatedUnfairLock(initialState: 0)
    return FakeHTTPClient { request in
        guard let url = request.url, url.path.hasSuffix("/v1/stream/posts") else { return NexusFixtures.responder()(request) }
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
        #expect(model.pagingError == nil)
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
        #expect(model.pagingError == nil, "nothing failed: no retry row under a good list")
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
        #expect(model.pagingError == .network, "the retry row shows")
        #expect(model.lastError == nil, "a page failing is not a failed refresh")
        #expect(model.posts.map(\.id) == ids("NEW"))
    }
}

/// A post at `place` in Nexus's list, which an edit leaves as it is, and the later time it `reports` since.
private struct PlacedPost {
    let id: String
    let place: Int64
    let reports: Int64
}

/// Answers as Nexus does for a list of `posts`: newest first, ordered and cut by their places, whatever they report.
private func nexus(listing posts: [PlacedPost]) -> FakeHTTPClient {
    FakeHTTPClient { request in
        guard let url = request.url, url.path.hasSuffix("/v1/stream/posts") || isKeysRequest(request) else { return NexusFixtures.responder()(request) }
        let start = queryValue(request, "start").flatMap { Int64($0) } ?? .max
        let answer = posts.filter { $0.place <= start }.sorted { $0.place > $1.place }.prefix(NexusPolicy.postsPerPage)
        if isKeysRequest(request) { return .http(status: 200, body: keys(lastPostScore: answer.last?.place)) }
        return .http(status: 200, body: NexusFixtures.data(answer.map { NexusFixtures.postJSON(id: $0.id, author: author, content: $0.id, indexedAt: $0.reports) }))
    }
}

private func isKeysRequest(_ request: URLRequest) -> Bool {
    request.url?.path.hasSuffix("/v1/stream/posts/keys") == true
}

private func keys(lastPostScore: Int64?) -> Data {
    Data(#"{"post_keys":[],"last_post_score":\#(lastPostScore.map { String($0) } ?? "null")}"#.utf8)
}

private func queryValue(_ request: URLRequest, _ name: String) -> String? {
    request.url.flatMap { URLComponents(url: $0, resolvingAgainstBaseURL: false) }?.queryItems?.first { $0.name == name }?.value
}

/// Nexus orders and cuts a list by the time a post was first indexed; an edit raises the time the post reports.
@MainActor
struct EditedPostPagingTests {
    /// Loads `http`'s list and pages it to its end, or gives up.
    private func pagedToTheEnd(_ http: FakeHTTPClient) async -> HomeTimelineModel {
        let model = makeModel(http)
        await model.onAppear()
        for _ in 0..<10 { await model.loadMore() }
        #expect(model.reachedEnd)
        #expect(model.pagingError == nil)
        return model
    }

    /// P9, the last post of the first page, was edited: by its new time it would stand above the whole page.
    @Test(.timeLimit(.minutes(1))) func anEditedLastPostNeitherRepeatsAPageNorStopsPaging() async {
        let posts = (0..<34).map { index in
            PlacedPost(id: "P\(index)", place: 10_000 - Int64(index), reports: index == 9 ? 20_000 : 10_000 - Int64(index))
        }
        let http = nexus(listing: posts)
        let model = await pagedToTheEnd(http)

        #expect(model.posts.map(\.details.id) == posts.map(\.id), "each post once, in Nexus's order")
        let starts = http.requests.filter(isOlderPageRequest).compactMap { queryValue($0, "start") }
        #expect(starts == ["9991", "9981", "9971"], "the smallest time listed, less one")
        #expect(!http.requests.contains(where: isKeysRequest), "nothing more to ask Nexus")
    }

    /// As a list of collections, which every addition edits: no time listed says where the first two pages end.
    @Test(.timeLimit(.minutes(1))) func aListWhosePostsWereAllEditedGoesOnFromWhereNexusHasThem() async {
        let posts = (0..<34).map { index in
            PlacedPost(id: "P\(index)", place: 10_000 - Int64(index), reports: index < 25 ? 20_000 + Int64(index) : 10_000 - Int64(index))
        }
        let http = nexus(listing: posts)
        let model = await pagedToTheEnd(http)

        #expect(model.posts.map(\.details.id) == posts.map(\.id), "each post once, in Nexus's order")
        #expect(http.requests.contains(where: isKeysRequest), "Nexus is asked where a page ends")
    }
}

/// `HTTPClient` that always throws `error`.
private struct ThrowingHTTPClient: HTTPClient {
    let error: any Error
    func data(for request: URLRequest) async throws -> (Data, HTTPURLResponse) { throw error }
}

struct NexusCancellationMappingTests {
    private let url = URL(string: "https://nexus.example/v1/stream/posts")!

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
        #expect(model.pagingError == nil)
    }

    @Test(.timeLimit(.minutes(1))) func aUserListPageLandsEvenWhenTheRowThatAskedIsCancelled() async throws {
        let isOlderUsers: @Sendable (URLRequest) -> Bool = { request in
            guard let url = request.url, url.path.hasSuffix("/v1/stream/users") else { return false }
            return URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems?.contains { $0.name == "skip" } == true
        }
        let http = FakeHTTPClient { request in
            guard let url = request.url, url.path.hasSuffix("/v1/stream/users") else { return NexusFixtures.responder()(request) }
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

private func notificationsPage(_ indices: Range<Int>) -> Data {
    NexusFixtures.data(indices.map { ["timestamp": 1_789_600_000_000 - Int64($0) * 1_000, "body": ["type": "follow", "followed_by": author]] as [String: Any] })
}

/// Only a short page from Nexus is the end of a list. A dropped request is not, and neither is a full page that
/// repeats what is already shown (engagement ranking shifts between requests); the next row that asks tries again,
/// and nothing asks in a loop.
@MainActor
struct PagingErrorTests {
    private let perPage = NexusPolicy.postsPerPage

    /// Older pages of a timeline: `answer` decides per request (1 is the first).
    private func nexus(first: Data = page("NEW", base: 3_000_000), older answer: @escaping @Sendable (Int, URLRequest) -> FakeHTTPClient.Response) -> FakeHTTPClient {
        let olderRequests = OSAllocatedUnfairLock(initialState: 0)
        return FakeHTTPClient { request in
            // Where the page of repeats ends: at its last post, no lower than what was asked for.
            if isKeysRequest(request) { return .http(status: 200, body: keys(lastPostScore: 2_999_991)) }
            guard let url = request.url, url.path.hasSuffix("/v1/stream/posts") else { return NexusFixtures.responder()(request) }
            guard isOlderPageRequest(request) else { return .http(status: 200, body: first) }
            let count = olderRequests.withLock { value -> Int in
                value += 1
                return value
            }
            return answer(count, request)
        }
    }

    // MARK: Post lists

    @Test(.timeLimit(.minutes(1))) func aFailedPageDoesNotEndPagingAndTheNextAskRetries() async {
        let http = nexus { count, _ in count == 1 ? .failure : .http(status: 200, body: page("OLD", base: 1_000_000)) }
        let model = makeModel(http)
        await model.onAppear()

        await model.loadMore()
        #expect(model.pagingError == .network)
        #expect(!model.reachedEnd, "a transient failure is not the end of the list")
        #expect(model.posts.map(\.id) == ids("NEW"))

        await model.loadMore()
        #expect(model.posts.map(\.id) == ids("NEW") + ids("OLD"))
        #expect(model.pagingError == nil)
        #expect(http.requests.filter(isOlderPageRequest).count == 2)
    }

    @Test(.timeLimit(.minutes(1))) func aNewListForgetsThePagingErrorOfTheOldOne() async {
        let http = nexus { _, _ in .failure }
        let model = makeModel(http)
        await model.onAppear()
        await model.loadMore()
        #expect(model.pagingError == .network)

        await model.refresh()
        #expect(model.pagingError == nil, "no retry row under a list that has not failed to page")
    }

    @Test(.timeLimit(.minutes(1))) func aFullPageOfRepeatsDoesNotEndPagingAndIsNotAskedForInALoop() async {
        let http = nexus { _, _ in .http(status: 200, body: page("NEW", base: 3_000_000)) }
        let model = makeModel(http)
        await model.onAppear()

        await model.loadMore()
        #expect(model.posts.map(\.id) == ids("NEW"), "nothing new to add")
        #expect(!model.reachedEnd, "a full page is not the end, repeats or not")
        #expect(model.pagingError == nil)
        #expect(!model.isLoadingMore)
        #expect(http.requests.filter(isOlderPageRequest).count == 1, "one request per ask, never a loop")
    }

    @Test(.timeLimit(.minutes(1))) func aShortPageIsTheEnd() async {
        let http = nexus { _, _ in .http(status: 200, body: NexusFixtures.data((0..<3).map { NexusFixtures.postJSON(id: "LAST\($0)", author: author, content: "last", indexedAt: 500 - Int64($0)) })) }
        let model = makeModel(http)
        await model.onAppear()
        await model.loadMore()
        #expect(model.posts.count == perPage + 3)
        #expect(model.reachedEnd)
        await model.loadMore()
        #expect(http.requests.filter(isOlderPageRequest).count == 1, "the end is final")
    }

    @Test(.timeLimit(.minutes(1))) func anOffsetFeedAdvancesByWhatNexusReturnedNotByWhatItKept() async {
        // Popularity pages by offset. The second page repeats four posts of the first (the ranking shifted): six are new.
        let shifted = NexusFixtures.data((6..<16).map { index in
            NexusFixtures.postJSON(id: index < 10 ? "NEW\(index)" : "MORE\(index)", author: author, content: "p \(index)", indexedAt: 3_000_000 - Int64(index))
        })
        let http = nexus { count, _ in count == 1 ? .http(status: 200, body: shifted) : .http(status: 200, body: page("OLD", base: 1_000_000)) }
        let model = makeModel(http, filter: FeedFilter(reach: .all, sort: .popularity))
        await model.onAppear()

        await model.loadMore()
        #expect(model.posts.count == perPage + 6, "the repeats are not listed twice")
        #expect(!model.reachedEnd)
        await model.loadMore()
        let skips = http.requests.filter(isOlderPageRequest).compactMap { queryValue($0, "skip") }
        #expect(skips == ["10", "20"], "the second ask skips the 20 Nexus has returned, not the 16 shown")
    }

    // MARK: User lists

    private func usersNexus(older answer: @escaping @Sendable (Int) -> FakeHTTPClient.Response) -> FakeHTTPClient {
        let olderRequests = OSAllocatedUnfairLock(initialState: 0)
        return FakeHTTPClient { request in
            guard let url = request.url, url.path.hasSuffix("/v1/stream/users") else { return NexusFixtures.responder()(request) }
            guard URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems?.contains(where: { $0.name == "skip" }) == true else {
                return .http(status: 200, body: userPage("first"))
            }
            let count = olderRequests.withLock { value -> Int in
                value += 1
                return value
            }
            return answer(count)
        }
    }

    private func userList(_ http: FakeHTTPClient) -> UserListModel {
        let repository = NexusRepository(client: NexusClient(http: http), endpoints: NexusEndpoints(configuration: .production), cache: .inMemoryOnly())
        return UserListModel(repository: repository, source: .followers, pubky: author, viewer: author)
    }

    @Test(.timeLimit(.minutes(1))) func aFailedUserPageDoesNotEndPagingAndTheRetryWorks() async {
        let http = usersNexus { count in count == 1 ? .failure : .http(status: 200, body: userPage("older")) }
        let model = userList(http)
        await model.onAppear()
        await model.loadMore()
        #expect(model.pagingError == .network)
        #expect(!model.reachedEnd)
        #expect(model.users.count == NexusPolicy.usersPerPage)
        #expect(!model.isLoadingMore)

        await model.loadMore()
        #expect(model.pagingError == nil)
        #expect(model.users.count == 2 * NexusPolicy.usersPerPage)
    }

    @Test(.timeLimit(.minutes(1))) func aUserPageThatRepeatsSomeUsersAdvancesTheOffsetByWhatNexusReturned() async {
        // The second page repeats the last four of the first.
        let second = NexusFixtures.data((6..<16).map { NexusFixtures.userJSON(id: $0 < 10 ? "first\($0)" : "second\($0)", name: "u\($0)") })
        let http = usersNexus { count in count == 1 ? .http(status: 200, body: second) : .http(status: 200, body: userPage("third")) }
        let model = userList(http)
        await model.onAppear()
        await model.loadMore()
        #expect(model.users.count == NexusPolicy.usersPerPage + 6)
        #expect(!model.reachedEnd, "a full page that repeats is not the end")
        await model.loadMore()
        let skips = http.requests.compactMap { queryValue($0, "skip") }
        #expect(skips == ["10", "20"])
    }

    // MARK: Notifications

    private func notificationsModel(_ http: FakeHTTPClient) -> NotificationsModel {
        let repository = NexusRepository(client: NexusClient(http: http), endpoints: NexusEndpoints(configuration: .production), cache: .inMemoryOnly())
        return NotificationsModel(repository: repository, pubky: SDKFixtures.pubky, defaults: nil)
    }

    @Test(.timeLimit(.minutes(1))) func aFailedNotificationsPageDoesNotEndPagingAndTheRetryWorks() async {
        let per = NexusPolicy.notificationsPerPage
        let olderRequests = OSAllocatedUnfairLock(initialState: 0)
        let http = FakeHTTPClient { request in
            guard request.url?.path.hasSuffix("/notifications") == true else { return NexusFixtures.responder()(request) }
            guard request.url?.query?.contains("start=") == true else { return .http(status: 200, body: notificationsPage(0..<per)) }
            let count = olderRequests.withLock { value -> Int in
                value += 1
                return value
            }
            return count == 1 ? .failure : .http(status: 200, body: notificationsPage((per - 1)..<(2 * per - 1)))
        }
        let model = notificationsModel(http)
        await model.onAppear()
        await model.loadMore()
        #expect(model.pagingError == .network)
        #expect(!model.reachedEnd, "a dropped request is not the end of the stream")
        #expect(model.items.count == per)

        await model.loadMore()
        #expect(model.pagingError == nil)
        #expect(model.items.count == 2 * per - 1, "the page starts with the last one listed")
    }

    /// Under a type filter `loadMore` keeps asking until a row it shows lands; a page that brings nothing new would
    /// be asked for again and again (the cursor cannot move).
    @Test(.timeLimit(.minutes(1))) func aFilteredListDoesNotLoopOnAFullPageOfRepeats() async {
        let per = NexusPolicy.notificationsPerPage
        let http = FakeHTTPClient { request in
            guard request.url?.path.hasSuffix("/notifications") == true else { return NexusFixtures.responder()(request) }
            return .http(status: 200, body: notificationsPage(0..<per))
        }
        let model = notificationsModel(http)
        await model.onAppear()
        model.typeFilter = "repost"
        #expect(model.visible.isEmpty)

        await model.fillVisibleRows()
        #expect(model.items.count == per, "nothing new")
        #expect(!model.reachedEnd, "a full page is not the end")
        #expect(http.requests.filter { $0.url?.path.hasSuffix("/notifications") == true }.count == 2, "the first page and one more, not a loop")
    }

    @Test(.timeLimit(.minutes(1))) func aFilteredListStopsWhenAPageFails() async {
        let per = NexusPolicy.notificationsPerPage
        let http = FakeHTTPClient { request in
            guard request.url?.path.hasSuffix("/notifications") == true else { return NexusFixtures.responder()(request) }
            return request.url?.query?.contains("start=") == true ? .failure : .http(status: 200, body: notificationsPage(0..<per))
        }
        let model = notificationsModel(http)
        await model.onAppear()
        model.typeFilter = "repost"

        await model.fillVisibleRows()
        #expect(model.pagingError == .network)
        #expect(!model.reachedEnd)
        #expect(http.requests.filter { $0.url?.path.hasSuffix("/notifications") == true }.count == 2, "one failed ask, no loop")
    }
}
