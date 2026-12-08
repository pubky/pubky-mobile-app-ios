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

/// The tab that shows as selected is the saved feed whose id was chosen (the web's route `/feed/<id>`), not the
/// feed whose filter happens to equal the list's: layout and profile tags are not in a filter, so two feeds can list
/// the same posts, and a feed can list what the drawer does.
struct FeedTabSelectionTests {
    @Test func theDrawerTabIsSelectedWhileNoFeedIs() {
        #expect(FeedTabSelection(feeds: savedFeeds(), selectedFeedID: nil) == .drawer)
    }

    @Test func aSavedFeedsTabIsSelectedByItsID() throws {
        let feeds = savedFeeds()
        let mining = try #require(feeds.first)
        #expect(FeedTabSelection(feeds: feeds, selectedFeedID: mining.id) == .feed(id: mining.id))
        // Still true after Home has appeared again: nothing but the chosen id decides it.
        #expect(FeedTabSelection(feeds: feeds, selectedFeedID: mining.id) == .feed(id: mining.id))
    }

    @Test func anIDThatIsNotListedFallsBackToTheDrawerTab() {
        #expect(FeedTabSelection(feeds: savedFeeds(), selectedFeedID: "FEEDGONE") == .drawer)
        #expect(FeedTabSelection(feeds: [], selectedFeedID: "FEED0000000000000000000004") == .drawer, "the feeds have not loaded, or the feed was deleted elsewhere")
    }

    @Test func feedsWithEqualFiltersAreSelectedByID() throws {
        func feed(_ id: String, layout: String) throws -> CustomFeed {
            try #require(CustomFeed.parse(id: id, json: #"{"name":"\#(id)","icon":"tags","created_at":1,"feed":{"tags":["same"],"reach":"all","sort":"recent","layout":"\#(layout)","content":null}}"#))
        }
        let first = try feed("FEEDA", layout: "columns")
        let second = try feed("FEEDB", layout: "cards")
        #expect(first.filter == second.filter, "only the layout differs, and a filter has none")

        #expect(FeedTabSelection(feeds: [first, second], selectedFeedID: "FEEDB") == .feed(id: "FEEDB"), "the one chosen, not the first with that filter")
        #expect(FeedTabSelection(feeds: [first, second], selectedFeedID: "FEEDA") == .feed(id: "FEEDA"))
    }
}

/// Choosing a tab moves the selection; only a different filter reloads the list.
@MainActor
struct SelectedFeedTests {
    private func makeRig(filter: FeedFilter = .default) -> (model: HomeTimelineModel, http: FakeHTTPClient) {
        let http = FakeHTTPClient(NexusFixtures.responder())
        let repository = NexusRepository(client: NexusClient(http: http), endpoints: NexusEndpoints(configuration: .production), cache: .inMemoryOnly())
        return (HomeTimelineModel(repository: repository, viewer: SDKFixtures.pubky, filter: filter), http)
    }

    @Test func aFeedEqualToTheDrawersFilterIsSelectedWhenTapped() async throws {
        let feeds = savedFeeds()
        let mining = try #require(feeds.first)
        let (model, _) = makeRig(filter: mining.filter)
        #expect(model.drawerFilter == mining.filter, "the drawer lists what Mining lists")
        #expect(FeedTabSelection(feeds: feeds, selectedFeedID: model.selectedFeedID) == .drawer)

        await model.apply(filter: mining.filter, feedID: mining.id)

        #expect(model.selectedFeedID == mining.id)
        #expect(FeedTabSelection(feeds: feeds, selectedFeedID: model.selectedFeedID) == .feed(id: mining.id), "the tapped tab is selected, as the web's route selects it")
    }

    @Test func tappingAFeedWithTheShownFilterMovesOnlyTheSelection() async throws {
        let mining = try #require(savedFeeds().first)
        let (model, http) = makeRig(filter: mining.filter)
        await model.onAppear()
        let requests = http.requests.count
        #expect(requests > 0)

        await model.apply(filter: mining.filter, feedID: mining.id)
        #expect(model.selectedFeedID == mining.id)
        #expect(http.requests.count == requests, "the list was not reloaded")

        await model.apply(filter: model.drawerFilter)
        #expect(model.selectedFeedID == nil, "the drawer's tab again")
        #expect(http.requests.count == requests, "still the same list")
    }

    @Test func aDrawerEditSelectsTheDrawerTab() async throws {
        let mining = try #require(savedFeeds().first)
        let (model, _) = makeRig()
        await model.apply(filter: mining.filter, feedID: mining.id)
        #expect(model.selectedFeedID == mining.id)

        model.drawerFilter.reach = .me
        await model.apply(filter: model.drawerFilter)
        #expect(model.selectedFeedID == nil)
    }

    @Test func anEditedOrDeletedFeedMovesTheSelection() async throws {
        let feeds = savedFeeds()
        let mining = try #require(feeds.first)
        let bitcoin = try #require(feeds.last)
        let (model, _) = makeRig()
        await model.apply(filter: mining.filter, feedID: mining.id)

        // Edited under a new id (its config changed): the selection and the list follow it.
        let moved = try #require(CustomFeed.parse(id: "FEEDMOVED", json: #"{"name":"Mining news","icon":"pickaxe","created_at":9,"feed":{"tags":["mining","hashrate"],"reach":"all","sort":"popularity","layout":"columns","content":null}}"#))
        await model.followFeedEdit(oldID: mining.id, to: moved)
        #expect(model.selectedFeedID == "FEEDMOVED")
        #expect(model.filter == moved.filter)

        // Another feed's edit does not move it.
        await model.followFeedEdit(oldID: bitcoin.id, to: bitcoin)
        #expect(model.selectedFeedID == "FEEDMOVED")
        #expect(model.filter == moved.filter)

        // Deleted: the drawer's tab and the drawer's filter.
        await model.followFeedEdit(oldID: "FEEDMOVED", to: nil)
        #expect(model.selectedFeedID == nil)
        #expect(model.filter == model.drawerFilter)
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
