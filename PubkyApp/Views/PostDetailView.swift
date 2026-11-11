import SwiftUI

struct PostDetailView: View {
    @Bindable var model: PostDetailModel
    let endpoints: NexusEndpoints
    /// The viewer, for the reply bar's avatar.
    var viewer: UserProfile?
    /// Room the reply bar leaves below itself for the floating bottom bar `MainView` overlays, whose own inset does
    /// not reach this screen: the reply bar would sit under it. The thread scrolls above the reply bar, so it clears
    /// the floating bar too; without a reply bar the page keeps that room itself.
    var bottomInset: CGFloat = 0

    @Environment(LocalPostsModel.self) private var localPosts: LocalPostsModel?
    @Environment(DeletedPostsModel.self) private var deletedPosts: DeletedPostsModel?
    @Environment(LocalCollectionsModel.self) private var localCollections: LocalCollectionsModel?

    /// The collection as the viewer last wrote it, else as Nexus has it; nil when the post is not a collection.
    private var shownCollection: CollectionContent? {
        guard model.collection != nil, let post = model.post else { return nil }
        return CollectionContent.parse(localCollections?.content(of: post) ?? post.details.content)
    }

    /// A collection's posts as the page lists them: the loaded ones with the viewer's additions and removals laid over
    /// (`LocalCollectionsModel.items(of:loaded:)`).
    private var shownItems: [TimelinePost] {
        guard let post = model.post else { return model.items }
        return localCollections?.items(of: post, loaded: model.items) ?? model.items
    }

    /// The loaded replies, then the viewer's own that Nexus has not returned yet (replies load ascending),
    /// without the ones the viewer just deleted.
    private var displayedReplies: [TimelinePost] {
        let replies = model.replies + (localPosts?.replies(to: model.compositeID, excluding: model.replies) ?? [])
        return deletedPosts?.visible(replies) ?? replies
    }

    var body: some View {
        ScrollView {
            LazyVStack(alignment: .leading, spacing: Spacing.s3) {
                postSection
                if let collection = shownCollection {
                    itemsSection(collection)
                } else {
                    repliesSection
                }
            }
            .padding(.horizontal, Spacing.s4)
            .padding(.vertical, Spacing.s3)
        }
        .background(Color.baseBackground)
        .refreshable { await model.refresh() }
        .safeAreaInset(edge: .bottom, spacing: 0) {
            // A deleted post takes no reply: its thread stays, the bar goes.
            if let post = model.post, model.collection == nil, !(deletedPosts?.isDeleted(post) ?? post.isTombstone) {
                ReplyBar(post: post, viewer: viewer)
                    .padding(.bottom, bottomInset)
                    .background(Color.baseBackground)
            } else {
                // No reply bar (a collection, a deleted post): the end of the page still clears the floating bar.
                Color.clear.frame(height: bottomInset)
            }
        }
        // Forget the local replies Nexus now returns (here, not in `body`: it changes observable state).
        .onChange(of: model.replies, initial: true) { _, replies in
            localPosts?.reconcile(with: replies)
            deletedPosts?.reconcile(with: replies)
        }
        .navigationTitle(model.collection == nil ? "Post" : "Collection")
        .navigationBarTitleDisplayMode(.inline)
        .toolbarBackground(Color.baseBackground, for: .navigationBar)
        .task { await model.onAppear() }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(AccessibilityID.postDetailScreen)
    }

    @ViewBuilder
    private var postSection: some View {
        if let post = model.post {
            // A collection's Follow / Unfollow (or Delete) sits inside its card, under the tags.
            let actions = model.collection != nil ? AnyView(CollectionHeroActions(post: post, items: shownItems)) : nil
            PostCardView(post: post, endpoints: endpoints, isExpanded: true, collectionActions: actions)
        } else {
            switch model.postPhase {
            case .failed(let error):
                Text(PostListView.message(for: error))
                    .font(PubkyFont.body)
                    .foregroundStyle(Color.baseMutedForeground)
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, Spacing.s8)
            default:
                HStack { Spacer(); ProgressView().tint(Color.baseBrand); Spacer() }
                    .padding(.vertical, Spacing.s8)
            }
        }
    }

    /// The collection's member posts, in envelope order.
    @ViewBuilder
    private func itemsSection(_ collection: CollectionContent) -> some View {
        SectionTitle(text: "Posts (\(collection.items.count))")
            .padding(.top, Spacing.s3)
            .accessibilityIdentifier(AccessibilityID.collectionItems)

        switch model.itemsPhase {
        case .idle, .loading:
            HStack { Spacer(); ProgressView().tint(Color.baseBrand); Spacer() }
                .padding(.vertical, Spacing.s4)
        case .failed(let error):
            Text(PostListView.message(for: error))
                .font(PubkyFont.caption)
                .foregroundStyle(Color.baseMutedForeground)
        case .loaded:
            // Posts the viewer added or removed show at once, whatever Nexus has listed.
            let items = deletedPosts?.visible(shownItems) ?? shownItems
            if items.isEmpty {
                Text(collection.items.isEmpty ? "This collection is empty." : "The posts in this collection aren't available.")
                    .font(PubkyFont.body)
                    .foregroundStyle(Color.baseMutedForeground)
                    .padding(.vertical, Spacing.s2)
            } else {
                ForEach(items) { item in
                    PostCardView(post: item, endpoints: endpoints)
                }
            }
        }
    }

    @ViewBuilder
    private var repliesSection: some View {
        Text(repliesTitle)
            .font(PubkyFont.label)
            .tracking(1.2)
            .textCase(.uppercase)
            .foregroundStyle(Color.baseMutedForeground)
            .padding(.top, Spacing.s3)
            .accessibilityIdentifier(AccessibilityID.postDetailReplies)

        switch model.repliesPhase {
        case .idle, .loading:
            HStack { Spacer(); ProgressView().tint(Color.baseBrand); Spacer() }
                .padding(.vertical, Spacing.s4)
        case .failed(let error):
            Text(PostListView.message(for: error))
                .font(PubkyFont.caption)
                .foregroundStyle(Color.baseMutedForeground)
        case .loaded:
            let replies = displayedReplies
            if replies.isEmpty {
                Text("No replies yet.")
                    .font(PubkyFont.body)
                    .foregroundStyle(Color.baseMutedForeground)
                    .padding(.vertical, Spacing.s2)
            } else {
                ForEach(replies) { reply in
                    PostCardView(post: reply, endpoints: endpoints)
                }
            }
        }
    }

    private var repliesTitle: String {
        let count = displayedReplies.count
        if case .loaded = model.repliesPhase, count > 0 {
            return "Replies · \(count)"
        }
        return "Replies"
    }
}
