import SwiftUI

/// Web `/collections` (`CollectionsSections`): My Collections (pinned Bookmarks card + your own
/// `kind: collection` posts), Followed Collections (collections you bookmarked) and Discover
/// Collections (engagement-sorted global collections), each with a "Show more" (web
/// `COLLECTIONS_SECTION_PAGE_SIZE` paging). New Collection opens the creation sheet with
/// `FeatureFlags.collectionWrites`, and is a disabled "coming soon" card without it.
@MainActor
@Observable
final class CollectionsModel {
    let mine: HomeTimelineModel
    let followed: HomeTimelineModel
    let discover: HomeTimelineModel
    private(set) var bookmarkCount: Int?

    private let repository: NexusRepository
    private let viewer: String

    init(repository: NexusRepository, viewer: String) {
        self.repository = repository
        self.viewer = viewer
        var mine = FeedFilter.default
        mine.author = viewer
        mine.kind = .collections
        self.mine = HomeTimelineModel(repository: repository, viewer: viewer, filter: mine)
        var followed = FeedFilter(reach: .all, kind: .collections)
        followed.bookmarks = true
        self.followed = HomeTimelineModel(repository: repository, viewer: viewer, filter: followed)
        self.discover = HomeTimelineModel(repository: repository, viewer: viewer, filter: FeedFilter(reach: .all, sort: .popularity, kind: .collections))
    }

    func onAppear() async {
        async let a: Void = mine.onAppear()
        async let b: Void = followed.onAppear()
        async let c: Void = discover.onAppear()
        async let d: Void = loadBookmarkCount()
        _ = await (a, b, c, d)
    }

    func refresh() async {
        async let a: Void = mine.refresh()
        async let b: Void = followed.refresh()
        async let c: Void = discover.refresh()
        async let d: Void = loadBookmarkCount()
        _ = await (a, b, c, d)
    }

    private func loadBookmarkCount() async {
        if case .fresh(let user) = await repository.cachedUser(viewer, viewer: viewer) {
            bookmarkCount = user.counts.bookmarks
            return
        }
        bookmarkCount = try? await repository.fetchUser(viewer, viewer: viewer).counts.bookmarks
    }
}

struct CollectionsView: View {
    @Bindable var model: CollectionsModel
    let endpoints: NexusEndpoints
    /// The viewer's profile, for the avatar beside "My Collections".
    let profile: ProfileState
    let openBookmarks: () -> Void

    @Environment(BookmarkModel.self) private var bookmarks: BookmarkModel?
    @Environment(LocalCollectionsModel.self) private var localCollections: LocalCollectionsModel?
    @Environment(DeletedPostsModel.self) private var deletedPosts: DeletedPostsModel?
    @Environment(PublishNoticeCenter.self) private var notices: PublishNoticeCenter?
    @Environment(\.postLinkHandler) private var linkHandler
    @Environment(LocalProfileModel.self) private var localProfile: LocalProfileModel?

    /// The New Collection sheet, with whether it starts on the intro.
    @State private var newCollection: NewCollectionRequest?

    private struct NewCollectionRequest: Identifiable {
        let id = UUID()
        /// Somebody with no collections of their own sees the intro first (web `needsIntro`).
        let needsIntro: Bool
    }

    var body: some View {
        VStack(spacing: 0) {
            // Figma "Collections - 375px": Home's navbar with the logo; the bar is the way out, so there is no Back.
            PubkyNavbar {
                EmptyView()
            }
            .padding(.bottom, Spacing.s6)
            list
        }
        .background(Color.baseBackground)
        .navigationTitle("Collections")
        .toolbar(.hidden, for: .navigationBar)
        .task { await model.onAppear() }
        .sheet(item: $newCollection) { request in
            if let localCollections {
                NewCollectionSheet(needsIntro: request.needsIntro, collections: localCollections) { collection in
                    newCollection = nil
                    notices?.confirm("Collection created")
                    linkHandler.open(.post(author: collection.details.author, id: collection.details.id))
                }
            }
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(AccessibilityID.collectionsScreen)
    }

    private var list: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: Spacing.s6) {
                VStack(alignment: .leading, spacing: Spacing.s3) {
                    myCollectionsTitle
                    BookmarksCard(count: bookmarkCount, open: openBookmarks)
                    section(model.mine)
                    newCollectionCTA
                }
                VStack(alignment: .leading, spacing: Spacing.s3) {
                    SectionTitle(text: "Followed Collections")
                    section(model.followed)
                }
                VStack(alignment: .leading, spacing: Spacing.s3) {
                    SectionTitle(text: "Discover Collections")
                    section(model.discover, empty: "No collections to discover yet.")
                }
            }
            .padding(.horizontal, Spacing.s4)
            .padding(.bottom, Spacing.s6)
            // The last "Show more" scrolls clear of the floating bottom bar.
            .clearsBottomBar()
        }
        .refreshable { await model.refresh() }
    }

    /// Figma "Pubky / CollectionsOverview": "My Collections", the viewer's 32pt avatar and a small secondary "New" button
    /// (with `FeatureFlags.collectionWrites`), 12pt apart.
    private var myCollectionsTitle: some View {
        HStack(spacing: Spacing.s3) {
            SectionTitle(text: "My Collections")
            AvatarView(url: viewerAvatarURL, name: viewerName, size: 32, pubky: localProfile?.viewer)
            if FeatureFlags.collectionWrites, localCollections != nil {
                Button(action: openNewCollection) {
                    Label {
                        Text("New").font(.custom(PubkyFont.Family.bold, size: 12, relativeTo: .caption))
                    } icon: {
                        Image(.iconPlus)
                    }
                }
                .buttonStyle(.pubky(.secondary, size: .small, fullWidth: false))
                .disabled(isLoadingMine)
                .accessibilityLabel("New Collection")
                .accessibilityIdentifier(AccessibilityID.collectionsNewButton)
            }
        }
    }

    private var viewerAvatarURL: URL? {
        if case .loaded(let user) = profile { return user.avatarURL }
        return nil
    }

    private var viewerName: String? {
        if case .loaded(let user) = profile { return user.name }
        return nil
    }

    /// New Collection waits for the viewer's collections, to know whether to start on the intro.
    private var isLoadingMine: Bool {
        model.mine.phase == .idle || model.mine.phase == .loading
    }

    private func openNewCollection() {
        guard let localCollections else { return }
        newCollection = NewCollectionRequest(needsIntro: localCollections.ownCollections.isEmpty)
    }

    /// The Bookmarks card's count, preferring synced homeserver bookmarks when available (`FeatureFlags.bookmarks`).
    private var bookmarkCount: Int? {
        guard FeatureFlags.bookmarks, let bookmarks else { return model.bookmarkCount }
        if let synced = bookmarks.syncedIDs {
            return bookmarks.displayedBookmarkCount(reported: synced.count)
        }
        return model.bookmarkCount.map { bookmarks.displayedBookmarkCount(reported: $0) }
    }

    /// What a section lists. The Followed section gets the collections the viewer just followed first and not the ones they
    /// just unfollowed (`FeatureFlags.bookmarks`). With `FeatureFlags.collectionWrites` My Collections is the viewer's
    /// collections as `LocalCollectionsModel` has them, the ones they created this session included, and the others leave
    /// out the ones they deleted.
    private func shown(_ feed: HomeTimelineModel) -> [TimelinePost] {
        var posts = feed.posts
        if FeatureFlags.bookmarks, feed.filter.bookmarks, let bookmarks {
            posts = bookmarks.addedOnTop(for: feed.filter, excluding: feed.posts) + bookmarks.visible(feed.posts, in: feed.filter)
        }
        guard FeatureFlags.collectionWrites else { return posts }
        if feed === model.mine, let localCollections { return localCollections.ownCollections }
        return deletedPosts?.visible(posts) ?? posts
    }

    /// A section's cards and its "Show more". An empty section shows `empty`, or nothing when it is nil: My Collections
    /// has the New Collection card under it and Followed its title, so neither needs the line.
    @ViewBuilder
    private func section(_ feed: HomeTimelineModel, empty: String? = nil) -> some View {
        switch feed.phase {
        case .idle, .loading:
            HStack { Spacer(); ProgressView().tint(Color.baseBrand); Spacer() }.frame(height: 80)
        case .failed(let error):
            Text(PostListView.message(for: error))
                .font(PubkyFont.caption)
                .foregroundStyle(Color.baseMutedForeground)
        case .loaded:
            let posts = shown(feed)
            if posts.isEmpty {
                if let empty {
                    Text(empty)
                        .font(PubkyFont.body)
                        .foregroundStyle(Color.baseMutedForeground)
                }
            } else {
                LazyVStack(spacing: Spacing.s3) {
                    ForEach(posts) { post in
                        PostCardView(post: post, endpoints: endpoints)
                    }
                }
                if !feed.reachedEnd {
                    Button {
                        Task { await feed.loadMore() }
                    } label: {
                        if feed.isLoadingMore { ProgressView().tint(Color.baseMutedForeground) } else { Text("Show more") }
                    }
                    .buttonStyle(.pubky(.outline, size: .small))
                    .disabled(feed.isLoadingMore)
                }
            }
        }
    }

    /// Figma "Pubky / Collection / Add": dashed card of at least 156pt with a "New Collection" button. With
    /// `FeatureFlags.collectionWrites` it opens the New Collection sheet once the viewer's collections have loaded or
    /// failed to (the web opens nothing before its own read of them ends, which a failed Nexus load does not hold up);
    /// without it, a disabled "coming soon" card.
    @ViewBuilder
    private var newCollectionCTA: some View {
        let card = HStack(spacing: Spacing.s2) {
            Image(.iconPlus).resizable().frame(width: 16, height: 16)
            Text("New Collection").font(.custom(PubkyFont.Family.bold, size: 14, relativeTo: .subheadline))
        }
        .foregroundStyle(Color.baseForeground)
        .frame(maxWidth: .infinity)
        .frame(minHeight: 156)
        .overlay(RoundedRectangle(cornerRadius: 8).strokeBorder(Color.baseMutedForeground.opacity(0.6), style: StrokeStyle(lineWidth: 1, dash: [4])))
        if FeatureFlags.collectionWrites, localCollections != nil {
            Button(action: openNewCollection) {
                card.contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .disabled(isLoadingMine)
            .opacity(isLoadingMine ? 0.5 : 1)
            .accessibilityLabel("New Collection")
            .accessibilityIdentifier(AccessibilityID.collectionsNew)
        } else {
            card
                .opacity(0.5)
                .accessibilityLabel("New Collection (coming soon)")
        }
    }
}

/// Figma "Pubky / Post / Collection" (Bookmarks variant): bookmark icon, "Bookmarks", the saved
/// count and "Everything you saved for later."
struct BookmarksCard: View {
    let count: Int?
    let open: () -> Void

    var body: some View {
        Button(action: open) {
            VStack(alignment: .leading, spacing: Spacing.s3) {
                HStack(spacing: Spacing.s2) {
                    Image(.iconBookmark).resizable().frame(width: 24, height: 24)
                    Text("Bookmarks").font(.custom(PubkyFont.Family.bold, size: 20, relativeTo: .title3))
                }
                .foregroundStyle(Color.baseForeground)
                HStack(spacing: Spacing.s1) {
                    Image(.iconStickyNote).resizable().frame(width: 16, height: 16)
                    Text(count.map { "\($0) POST\($0 == 1 ? "" : "S")" } ?? "SAVED POSTS")
                        .font(PubkyFont.label)
                        .tracking(1.2)
                }
                .foregroundStyle(Color.baseMutedForeground)
                .padding(.horizontal, Spacing.s2)
                .padding(.vertical, 2)
                .frame(minHeight: 24)
                .background(Color.baseBackground, in: Capsule())
                Text("Everything you saved for later.")
                    .font(.custom(PubkyFont.Family.medium, size: 16, relativeTo: .body))
                    .foregroundStyle(Color.baseSecondaryForeground)
            }
            .padding(Spacing.s6)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(Color.baseCard, in: RoundedRectangle(cornerRadius: 8))
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityIdentifier(AccessibilityID.bookmarksCard)
    }
}
