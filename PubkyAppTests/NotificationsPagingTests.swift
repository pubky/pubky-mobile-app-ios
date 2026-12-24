import Foundation
import Testing
@testable import PubkyApp

private let viewer = SDKFixtures.pubky
private let author = NexusFixtures.author

/// A notification stream with `total` entries, newest first, `perPage` per request, served like Nexus does:
/// `start` is the newest timestamp to return and `end` the oldest, both included, so `end` alone gives the newest page
/// again. `type(index)` picks each entry's type, `time(index)` its timestamp.
private final class NotificationStream: @unchecked Sendable {
    let total: Int
    private let type: @Sendable (Int) -> String
    private let time: @Sendable (Int) -> Int64
    private let followedBy: String

    init(total: Int, type: @escaping @Sendable (Int) -> String = { _ in "follow" }, time: @escaping @Sendable (Int) -> Int64 = { NotificationStream.timestamp($0) }, followedBy: String = author) {
        self.total = total
        self.type = type
        self.time = time
        self.followedBy = followedBy
    }

    static func timestamp(_ index: Int) -> Int64 { 1_789_600_000_000 - Int64(index) * 1_000 }

    private func entry(_ index: Int) -> [String: Any] {
        let kind = type(index)
        switch kind {
        case "follow": return ["timestamp": time(index), "body": ["type": kind, "followed_by": followedBy]]
        default: return ["timestamp": time(index), "body": ["type": kind, "mentioned_by": author, "post_uri": "pubky://\(viewer)/pub/pubky.app/posts/P\(index)", "post_kind": "short"]]
        }
    }

    func page(start: Int64?, end: Int64?) -> Data {
        let rows = (0..<total).filter { time($0) <= start ?? .max && time($0) >= end ?? .min }.prefix(NexusPolicy.notificationsPerPage)
        return NexusFixtures.data(rows.map(entry))
    }

    func responder() -> @Sendable (URLRequest) -> FakeHTTPClient.Response {
        let base = NexusFixtures.responder()
        return { request in
            guard let url = request.url, url.path.hasSuffix("/notifications") else { return base(request) }
            return .http(status: 200, body: self.page(start: timestampParameter(request, "start"), end: timestampParameter(request, "end")))
        }
    }
}

private func timestampParameter(_ request: URLRequest, _ name: String) -> Int64? {
    request.url.flatMap { URLComponents(url: $0, resolvingAgainstBaseURL: false) }?.queryItems?.first { $0.name == name }?.value.flatMap { Int64($0) }
}

private func notificationRequests(_ http: FakeHTTPClient) -> Int {
    http.requests.filter { $0.url?.path.hasSuffix("/notifications") == true }.count
}

private func actorRequests(_ http: FakeHTTPClient) -> Int {
    requestedActorIDs(http).count
}

/// The `user_ids` of each `users/by_ids` request, in order.
private func requestedActorIDs(_ http: FakeHTTPClient) -> [[String]] {
    http.requests
        .filter { $0.url?.path.hasSuffix("/v1/stream/users/by_ids") == true }
        .map { request in
            let body = request.httpBody.flatMap { try? JSONSerialization.jsonObject(with: $0) as? [String: Any] }
            return body?["user_ids"] as? [String] ?? []
        }
}

@MainActor
private func makeModel(_ http: FakeHTTPClient) -> NotificationsModel {
    let repository = NexusRepository(client: NexusClient(http: http), endpoints: NexusEndpoints(configuration: .production), cache: .inMemoryOnly())
    return NotificationsModel(repository: repository, pubky: viewer, defaults: nil)
}

@MainActor
struct NotificationsPagingTests {
    private let perPage = NexusPolicy.notificationsPerPage

    /// What `pages` pages list: each one after the first starts with the last one listed.
    private func listed(pages: Int) -> Int { pages * perPage - (pages - 1) }

    @Test func pagingReachesTheEndWithEachNotificationOnceAndInOrder() async {
        let total = 3 * perPage + 5
        let http = FakeHTTPClient(NotificationStream(total: total).responder())
        let model = makeModel(http)
        await model.onAppear()
        for _ in 0..<10 { await model.loadMore() }

        #expect(model.items.map(\.timestamp) == (0..<total).map(NotificationStream.timestamp))
        #expect(model.reachedEnd)
        #expect(model.pagingError == nil)
        #expect(notificationRequests(http) == 4, "one request a page, none after the end")
    }

    @Test func notificationsOfOneMillisecondAcrossAPageBoundaryAreAllListed() async {
        // Five share a time: two end the first page, three did not fit on it.
        let total = 2 * perPage
        let tied = (perPage - 2)...(perPage + 2)
        let stream = NotificationStream(total: total, type: { _ in "mention" }, time: { NotificationStream.timestamp(tied.contains($0) ? tied.lowerBound : $0) })
        let model = makeModel(FakeHTTPClient(stream.responder()))
        await model.onAppear()
        for _ in 0..<10 { await model.loadMore() }

        #expect(model.items.map(\.body.postURI) == (0..<total).map { "pubky://\(viewer)/pub/pubky.app/posts/P\($0)" }, "none skipped, none twice")
        #expect(model.reachedEnd)
    }

    @Test func onlyTheLastVisibleRowPages() async {
        let http = FakeHTTPClient(NotificationStream(total: 3 * perPage).responder())
        let model = makeModel(http)
        await model.onAppear()
        #expect(model.items.count == perPage)
        #expect(notificationRequests(http) == 1)

        for item in model.items.dropLast() { await model.loadMoreIfNeeded(currentItem: item) }
        #expect(notificationRequests(http) == 1, "rows above the last one never page")
        #expect(model.items.count == perPage)

        await model.loadMoreIfNeeded(currentItem: model.items[model.items.count - 1])
        #expect(notificationRequests(http) == 2)
        #expect(model.items.count == listed(pages: 2))
        #expect(!model.reachedEnd)
    }

    @Test func aFilteredViewPagesFromItsOwnLastRowNotFromTheLoadedTail() async throws {
        // Every 4th entry is a follow; the loaded tail (a mention) is hidden by the follow filter.
        let http = FakeHTTPClient(NotificationStream(total: 3 * perPage, type: { $0 % 4 == 0 ? "follow" : "mention" }).responder())
        let model = makeModel(http)
        await model.onAppear()
        model.typeFilter = "follow"
        let lastVisible = try #require(model.visible.last)
        let tail = try #require(model.items.last)
        #expect(tail.id != lastVisible.id && tail.body.type == "mention")

        await model.loadMoreIfNeeded(currentItem: tail)
        #expect(notificationRequests(http) == 1, "a row the filter hides never asks for a page")
        await model.loadMoreIfNeeded(currentItem: model.visible[0])
        #expect(notificationRequests(http) == 1, "nor does a visible row above the last one")

        await model.loadMoreIfNeeded(currentItem: lastVisible)
        #expect(notificationRequests(http) == 2, "the last visible row does, so a filtered list keeps going")
        #expect(model.items.count == listed(pages: 2))
        #expect(model.visible.count == model.items.filter { $0.body.type == "follow" }.count)
    }

    @Test func aFilteredRowKeepsFetchingPastPagesThatShowNothingNew() async throws {
        // Follows only at the very top and at index 50; pages 2 and 3 hold one page of nothing, then the match.
        let http = FakeHTTPClient(NotificationStream(total: 4 * perPage, type: { $0 < 4 || $0 == 2 * perPage + 10 ? "follow" : "mention" }).responder())
        let model = makeModel(http)
        await model.onAppear()
        model.typeFilter = "follow"
        #expect(model.visible.count == 4)

        await model.loadMoreIfNeeded(currentItem: try #require(model.visible.last))
        #expect(model.visible.count == 5, "it went on until the next row the filter shows")
        #expect(notificationRequests(http) == 3, "page 2 added nothing visible, page 3 brought the follow; then it stopped")
        #expect(!model.reachedEnd)
    }

    @Test func aFilterThatShowsNothingYetPagesOnByItselfUntilARowLands() async {
        // One "repost", in the third page; nothing before it matches the filter.
        let http = FakeHTTPClient(NotificationStream(total: 4 * perPage, type: { $0 == 2 * perPage + 5 ? "repost" : "mention" }).responder())
        let model = makeModel(http)
        await model.onAppear()
        model.typeFilter = "repost"
        #expect(model.visible.isEmpty)

        await model.fillVisibleRows()
        #expect(model.visible.count == 1)
        #expect(model.items.count == listed(pages: 3))
        #expect(notificationRequests(http) == 3)

        await model.fillVisibleRows()
        #expect(notificationRequests(http) == 3, "with a row on screen the rows page, not the fill")
    }

    @Test func aFilterThatMatchesNothingStopsAtTheEndOfTheStream() async {
        let http = FakeHTTPClient(NotificationStream(total: 3 * perPage).responder())
        let model = makeModel(http)
        await model.onAppear()
        model.typeFilter = "repost"

        await model.fillVisibleRows()
        #expect(model.visible.isEmpty)
        #expect(model.reachedEnd)
        #expect(model.items.count == 3 * perPage)
        let requests = notificationRequests(http)
        #expect(requests == 4, "three full pages and the short one that ends the stream")

        await model.fillVisibleRows()
        #expect(notificationRequests(http) == requests, "the end is final")
    }

    @Test func aFilterThatStillShowsRowsLeavesPagingToTheRows() async {
        let http = FakeHTTPClient(NotificationStream(total: 3 * perPage, type: { $0 % 4 == 0 ? "follow" : "mention" }).responder())
        let model = makeModel(http)
        await model.onAppear()
        model.typeFilter = "follow"
        await model.fillVisibleRows()
        #expect(notificationRequests(http) == 1, "nothing fetches on its own while the list has rows")
        #expect(model.items.count == perPage)
    }

    @Test func noFilterNeverFetchesWithoutARow() async {
        let http = FakeHTTPClient(NotificationStream(total: 5 * perPage).responder())
        let model = makeModel(http)
        await model.onAppear()
        await model.fillVisibleRows()
        await model.fillVisibleRows()
        #expect(notificationRequests(http) == 1, "opening the tab loads one page, not the history")
    }

    @Test func reachedEndStopsPaging() async {
        let http = FakeHTTPClient(NotificationStream(total: perPage + 5).responder())
        let model = makeModel(http)
        await model.onAppear()
        #expect(!model.reachedEnd, "a full first page may have more")

        await model.loadMoreIfNeeded(currentItem: model.items[model.items.count - 1])
        #expect(model.items.count == perPage + 5)
        #expect(model.reachedEnd, "a short page is the end")
        let requests = notificationRequests(http)

        await model.loadMoreIfNeeded(currentItem: model.items[model.items.count - 1])
        await model.loadMore()
        await model.fillVisibleRows()
        #expect(notificationRequests(http) == requests, "nothing more is requested once the stream ended")
    }

    @Test func aPageWithNothingNewAfterTheLastOneEndsPagingToo() async {
        let http = FakeHTTPClient(NotificationStream(total: perPage).responder())
        let model = makeModel(http)
        await model.onAppear()
        await model.loadMore()
        #expect(model.reachedEnd)
        #expect(model.items.count == perPage)
    }

    @Test func aRowThatScrollsAwayMidRequestDoesNotEndPagingOrLoseThePage() async throws {
        let stream = NotificationStream(total: 3 * perPage)
        let http = HoldingHTTPClient(FakeHTTPClient(stream.responder()))
        let repository = NexusRepository(client: NexusClient(http: http), endpoints: NexusEndpoints(configuration: .production), cache: .inMemoryOnly())
        let model = NotificationsModel(repository: repository, pubky: viewer, defaults: nil)
        await model.onAppear()

        http.holdNotificationPages = true
        let last = model.items[model.items.count - 1]
        let rowTask = Task { await model.loadMoreIfNeeded(currentItem: last) }
        try await http.waitUntilHeld()
        rowTask.cancel() // the lazy row left the screen
        http.release()
        await rowTask.value

        #expect(model.items.count == listed(pages: 2), "the page still landed")
        #expect(!model.reachedEnd, "a cancelled row is not the end of the stream")
        #expect(!model.isLoadingMore)
    }

    @Test func actorsAreLoadedOncePerNewActorNotOncePerPage() async {
        let http = FakeHTTPClient(NotificationStream(total: 4 * perPage).responder())
        let model = makeModel(http)
        await model.onAppear()
        #expect(actorRequests(http) == 1)
        #expect(model.actors[author]?.name == "Fixture Author")

        await model.loadMore()
        await model.loadMore()
        #expect(model.items.count == listed(pages: 3))
        #expect(actorRequests(http) == 1, "every page shows the same actor: no further request")
    }

    @Test func anActorNexusDoesNotKnowIsNotAskedForAgain() async {
        let unknown = "zm5a38z6ijwqhwmhgbnt91a8bb5hg9fir39rqmxmi1jc5uitezxy"
        let base = NotificationStream(total: 3 * perPage).responder()
        let http = FakeHTTPClient { request in
            guard let url = request.url else { return base(request) }
            if url.path.hasSuffix("/notifications") {
                // The same unknown actor on every entry.
                guard case .http(let status, let body) = base(request), var rows = (try? JSONSerialization.jsonObject(with: body)) as? [[String: Any]] else { return base(request) }
                for index in rows.indices { rows[index]["body"] = ["type": "follow", "followed_by": unknown] }
                return .http(status: status, body: NexusFixtures.data(rows))
            }
            if url.path.hasSuffix("/v1/stream/users/by_ids") { return .http(status: 200, body: NexusFixtures.data([Any]())) }
            return base(request)
        }
        let model = makeModel(http)
        await model.onAppear()
        await model.loadMore()
        await model.loadMore()
        #expect(actorRequests(http) == 1)
        #expect(model.items.count == listed(pages: 3))
    }

    @Test func actorsAreLoadedForTheRowsTheFilterShowsAndLaterForTheOthers() async {
        let stream = NotificationStream(total: perPage, type: { $0 % 2 == 0 ? "follow" : "mention" }, followedBy: viewer).responder()
        // Answer only the users asked for, as Nexus does.
        let http = FakeHTTPClient { request in
            guard request.url?.path.hasSuffix("/v1/stream/users/by_ids") == true,
                  let body = request.httpBody.flatMap({ try? JSONSerialization.jsonObject(with: $0) as? [String: Any] }),
                  let ids = body["user_ids"] as? [String]
            else { return stream(request) }
            return .http(status: 200, body: NexusFixtures.data(ids.map { NexusFixtures.userJSON(id: $0, name: "User \($0.prefix(4))") }))
        }
        let model = makeModel(http)
        model.typeFilter = "follow"
        await model.onAppear()
        #expect(requestedActorIDs(http) == [[viewer]], "hidden mentions are by another actor, not asked for yet")

        model.typeFilter = nil
        await model.fillVisibleRows()
        #expect(requestedActorIDs(http) == [[viewer], [author]], "showing everything asks for the rest once")
        await model.fillVisibleRows()
        #expect(actorRequests(http) == 2)
    }

    @Test func markSeenDoesNotMoveWhenOnlyOlderPagesArrive() async {
        let defaults = UserDefaults(suiteName: "notifications-paging-\(UUID().uuidString)")
        let repository = NexusRepository(client: NexusClient(http: FakeHTTPClient(NotificationStream(total: 3 * perPage).responder())), endpoints: NexusEndpoints(configuration: .production), cache: .inMemoryOnly())
        let model = NotificationsModel(repository: repository, pubky: viewer, defaults: defaults)
        await model.onAppear()
        model.markSeen()
        let seen = model.lastSeen
        #expect(seen == NotificationStream.timestamp(0))

        await model.loadMore()
        model.markSeen()
        #expect(model.lastSeen == seen)
        #expect(model.unreadCount == 0, "older pages are never unread")
    }
}

/// Holds notification-page responses (after the first) until released, so a test can cancel the caller while the
/// request is in flight. Like `URLSession`, a cancelled caller sees `URLError.cancelled`.
private final class HoldingHTTPClient: HTTPClient, @unchecked Sendable {
    private let inner: FakeHTTPClient
    private let lock = NSLock()
    private var continuations: [CheckedContinuation<Void, Never>] = []
    private var hold = false

    init(_ inner: FakeHTTPClient) { self.inner = inner }

    var holdNotificationPages: Bool {
        get { lock.withLock { hold } }
        set { lock.withLock { hold = newValue } }
    }

    func data(for request: URLRequest) async throws -> (Data, HTTPURLResponse) {
        if holdNotificationPages, request.url?.path.hasSuffix("/notifications") == true {
            await withCheckedContinuation { continuation in lock.withLock { continuations.append(continuation) } }
            if Task.isCancelled { throw URLError(.cancelled) }
        }
        return try await inner.data(for: request)
    }

    func waitUntilHeld() async throws {
        for _ in 0..<400 {
            if lock.withLock({ !continuations.isEmpty }) { return }
            try await Task.sleep(for: .milliseconds(5))
        }
        Issue.record("the request never reached the client")
    }

    func release() {
        let held = lock.withLock { () -> [CheckedContinuation<Void, Never>] in
            hold = false
            defer { continuations = [] }
            return continuations
        }
        for continuation in held { continuation.resume() }
    }
}
