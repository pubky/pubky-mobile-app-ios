import Foundation
import os
import Testing
@testable import PubkyApp

struct ProfileTabQueryTests {
    @Test func repliesTabUsesAuthorRepliesSource() {
        var filter = FeedFilter.default
        filter.author = "abc"
        filter.authorReplies = true
        let items = filter.query(viewer: SDKFixtures.pubky).queryItems
        #expect(items.contains(URLQueryItem(name: "source", value: "author_replies")))
        #expect(items.contains(URLQueryItem(name: "author_id", value: "abc")))
        #expect(filter.cacheKeyComponent != { var f = filter; f.authorReplies = false; return f.cacheKeyComponent }())
    }

    @Test func bookmarksFilterQueriesTheViewersBookmarks() {
        var filter = FeedFilter(reach: .following, kind: .collections)
        filter.bookmarks = true
        let items = filter.query(viewer: SDKFixtures.pubky).queryItems
        #expect(items.contains(URLQueryItem(name: "source", value: "bookmarks")))
        #expect(items.contains(URLQueryItem(name: "observer_id", value: SDKFixtures.pubky)))
        #expect(items.contains(URLQueryItem(name: "kind", value: "collection")))
        #expect(filter.cacheKeyComponent.hasPrefix("bookmarks:"))
    }

    @Test func userStreamPagesByOffset() {
        let endpoints = NexusEndpoints(configuration: .production)
        let url = endpoints.userStream(source: .followers, userID: "abc", viewerID: SDKFixtures.pubky, limit: 10, skip: 20)
        let items = URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems ?? []
        #expect(url.path.hasSuffix("/v0/stream/users"))
        #expect(items.contains(URLQueryItem(name: "source", value: "followers")))
        #expect(items.contains(URLQueryItem(name: "user_id", value: "abc")))
        #expect(items.contains(URLQueryItem(name: "skip", value: "20")))
    }

    @Test func tabCountsMapToNexusCounts() throws {
        let counts = try JSONDecoder().decode(NexusUserCounts.self, from: Data(#"{"tagged":7,"tags":3,"unique_tags":2,"posts":128,"replies":11,"collections":4,"following":40,"followers":12,"friends":8,"bookmarks":0}"#.utf8))
        #expect(ProfileTab.posts.count(in: counts) == 128)
        #expect(ProfileTab.replies.count(in: counts) == 11)
        #expect(ProfileTab.followers.count(in: counts) == 12)
        #expect(ProfileTab.following.count(in: counts) == 40)
        #expect(ProfileTab.friends.count(in: counts) == 8)
        #expect(ProfileTab.tagged.count(in: counts) == 2)
        #expect(ProfileTab.collections.count(in: counts) == 4)
    }
}

@MainActor
struct UserListModelTests {
    private func make(http: FakeHTTPClient, source: UserStreamSource = .followers) -> (UserListModel, NexusRepository) {
        let repo = NexusRepository(client: NexusClient(http: http), endpoints: NexusEndpoints(configuration: .production), cache: .inMemoryOnly())
        return (UserListModel(repository: repo, source: source, pubky: NexusFixtures.author, viewer: SDKFixtures.pubky), repo)
    }

    @Test func loadsFollowersAndCachesFirstPage() async {
        let http = FakeHTTPClient(NexusFixtures.responder())
        let (model, repo) = make(http: http)
        await model.onAppear()
        #expect(model.phase == .loaded)
        #expect(model.users.map(\.details.name) == ["Metamick"])
        #expect(model.reachedEnd, "one user is less than a page")
        let requests = http.requests.count

        let again = UserListModel(repository: repo, source: .followers, pubky: NexusFixtures.author, viewer: SDKFixtures.pubky)
        await again.onAppear()
        #expect(again.users.count == 1)
        #expect(http.requests.count == requests, "fresh cache hit makes no request")
    }

    @Test func emptyFriendsListIsLoadedNotFailed() async {
        let http = FakeHTTPClient(NexusFixtures.responder())
        let (model, _) = make(http: http, source: .friends)
        await model.onAppear()
        #expect(model.phase == .loaded)
        #expect(model.users.isEmpty)
    }

    @Test func networkFailureWithoutCacheFails() async {
        let http = FakeHTTPClient { _ in .failure }
        let (model, _) = make(http: http)
        await model.onAppear()
        #expect(model.phase == .failed(.network))
    }
}

@MainActor
struct ProfileScreenModelTests {
    @Test func ownProfileIsDetectedAndTabModelsAreReused() {
        let repo = NexusRepository(client: NexusClient(http: FakeHTTPClient(NexusFixtures.responder())), endpoints: NexusEndpoints(configuration: .production), cache: .inMemoryOnly())
        let own = ProfileScreenModel(repository: repo, pubky: SDKFixtures.pubky, viewer: SDKFixtures.pubky)
        let other = ProfileScreenModel(repository: repo, pubky: NexusFixtures.author, viewer: SDKFixtures.pubky)
        #expect(own.isOwnProfile)
        #expect(!other.isOwnProfile)
        #expect(other.feed(for: .posts) === other.feed(for: .posts))
        #expect(other.feed(for: .replies).filter.authorReplies)
        #expect(other.feed(for: .collections).filter.kind == .collections)
        #expect(other.list(for: .followers, tab: .followers) === other.list(for: .followers, tab: .followers))
    }

    /// The views call `feed(for:)` and `list(for:tab:)` from `body`. Creating a tab's model there writes the cache
    /// the call read, which invalidates every other view that read it: one tab's first appearance must not
    /// notify a view that only asked for another tab's model.
    @Test func creatingATabModelFromBodyDoesNotInvalidateAViewThatReadAnotherTabs() {
        let repo = NexusRepository(client: NexusClient(http: FakeHTTPClient(NexusFixtures.responder())), endpoints: NexusEndpoints(configuration: .production), cache: .inMemoryOnly())
        let model = ProfileScreenModel(repository: repo, pubky: NexusFixtures.author, viewer: SDKFixtures.pubky)
        let invalidated = OSAllocatedUnfairLock(initialState: false)
        withObservationTracking {
            _ = model.feed(for: .posts)
            _ = model.list(for: .followers, tab: .followers)
        } onChange: {
            invalidated.withLock { $0 = true }
        }
        _ = model.feed(for: .replies)
        _ = model.list(for: .following, tab: .following)
        #expect(!invalidated.withLock { $0 }, "the caches are bookkeeping, not state a view depends on")
        #expect(model.feed(for: .posts) === model.feed(for: .posts), "and they still hand out one model per tab")
    }
}
