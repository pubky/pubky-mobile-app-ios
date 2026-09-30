import Foundation
import Testing
@testable import PubkyApp

@MainActor
private func makeModel(filter: FeedFilter = .default) -> HomeTimelineModel {
    let repository = NexusRepository(client: NexusClient(http: FakeHTTPClient(NexusFixtures.responder())), endpoints: NexusEndpoints(configuration: .production), cache: .inMemoryOnly())
    return HomeTimelineModel(repository: repository, viewer: SDKFixtures.pubky, filter: filter)
}

private func savedFeeds() -> [CustomFeed] {
    let dir = CustomFeedsRepository.directory(for: SDKFixtures.pubky)
    return NexusFixtures.customFeedFiles.compactMap { url, json in CustomFeed.parse(id: String(url.dropFirst(dir.count)), json: json) }
        .sorted { $0.createdAt < $1.createdAt }
}

/// The Filters drawer and the saved-feed tabs both change what the list shows, but only the drawer edits
/// the drawer's filter. Choosing a saved feed used to end up in it (the view copied the list's filter back
/// whenever Home appeared again), which made the first tab look like the feed and the feed's tab unselected.
@MainActor
struct HomeDrawerFilterTests {
    @Test func theDrawerStartsFromTheListsFilter() {
        #expect(makeModel().drawerFilter == .default)
        let following = FeedFilter(reach: .following, sort: .popularity)
        #expect(makeModel(filter: following).drawerFilter == following)
    }

    @Test func choosingASavedFeedKeepsTheDrawersFilter() async throws {
        let model = makeModel()
        model.drawerFilter = FeedFilter(reach: .friends, sort: .popularity)
        let feed = try #require(savedFeeds().first)

        await model.apply(filter: feed.filter)

        #expect(model.filter == feed.filter, "the list shows the saved feed")
        #expect(model.drawerFilter == FeedFilter(reach: .friends, sort: .popularity), "the drawer's choice is untouched")
        #expect(model.drawerFilter.tags.isEmpty, "and carries none of the feed's tags")
    }

    @Test func theDrawerTabReturnsToTheDrawersFilterAfterASavedFeed() async throws {
        let model = makeModel()
        let drawer = FeedFilter(reach: .friends, sort: .popularity)
        model.drawerFilter = drawer
        await model.apply(filter: drawer)
        await model.apply(filter: try #require(savedFeeds().first).filter)

        await model.apply(filter: model.drawerFilter)

        #expect(model.filter == drawer)
    }

    @Test func aDrawerEditIsNotAFeedSelection() async {
        let model = makeModel()
        model.drawerFilter.reach = .me
        await model.apply(filter: model.drawerFilter)
        #expect(model.filter.reach == .me)
        #expect(model.drawerFilter.reach == .me)
    }
}

struct FeedTabSelectionTests {
    private let drawer = FeedFilter(reach: .friends, sort: .popularity)

    @Test func theDrawerTabIsSelectedWhileTheListShowsTheDrawersFilter() {
        #expect(FeedTabSelection(drawerFilter: drawer, feeds: savedFeeds(), selected: drawer) == .drawer)
    }

    @Test func aSavedFeedsTabIsSelectedWhileTheListShowsItsFilterAndTheDrawerKeepsItsOwn() throws {
        let feeds = savedFeeds()
        let mining = try #require(feeds.first)
        #expect(FeedTabSelection(drawerFilter: drawer, feeds: feeds, selected: mining.filter) == .feed(id: mining.id))
        // Still true after Home has appeared again: nothing but the list's filter and the drawer's decides it.
        #expect(FeedTabSelection(drawerFilter: drawer, feeds: feeds, selected: mining.filter) == .feed(id: mining.id))
    }

    @Test func aFilterThatBelongsToNoTabFallsBackToTheDrawerTab() {
        #expect(FeedTabSelection(drawerFilter: drawer, feeds: savedFeeds(), selected: FeedFilter(reach: .me)) == .drawer)
    }

    @Test func whenASavedFeedEqualsTheDrawersFilterTheDrawerTabWins() throws {
        let feeds = savedFeeds()
        let mining = try #require(feeds.first)
        #expect(FeedTabSelection(drawerFilter: mining.filter, feeds: feeds, selected: mining.filter) == .drawer)
    }
}

/// Which drawers are open, as the bottom bar reads it: open while any is, whatever order they close in.
@MainActor
struct DrawerPresenceTests {
    @Test func openWhileAnyDrawerIsOpen() {
        let presence = DrawerPresence()
        let filters = UUID(), discovery = UUID()
        #expect(!presence.isAnyOpen)

        presence.set(filters, isOpen: true)
        presence.set(discovery, isOpen: true)
        presence.set(filters, isOpen: false)
        #expect(presence.isAnyOpen, "the other drawer is still open")

        presence.set(discovery, isOpen: false)
        #expect(!presence.isAnyOpen)
    }

    @Test func closingTwiceOrAnUnknownDrawerChangesNothing() {
        let presence = DrawerPresence()
        let drawer = UUID()
        presence.set(drawer, isOpen: true)
        presence.set(drawer, isOpen: true)
        presence.set(drawer, isOpen: false)
        presence.set(drawer, isOpen: false)
        #expect(!presence.isAnyOpen, "one close is enough after two opens of the same drawer")

        presence.set(UUID(), isOpen: false)
        #expect(!presence.isAnyOpen)
    }
}
