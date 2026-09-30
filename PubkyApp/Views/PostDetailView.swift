import SwiftUI

struct PostDetailView: View {
    @Bindable var model: PostDetailModel
    let endpoints: NexusEndpoints
    /// The viewer, for the reply bar's avatar.
    var viewer: UserProfile?
    /// Room the reply bar leaves below itself for the floating bottom bar `MainView` overlays. That bar's own
    /// inset reaches scrolling content but not a bar pinned to the bottom edge, which would sit under it.
    var bottomInset: CGFloat = 0

    @Environment(\.postLinkHandler) private var linkHandler
    @Environment(LocalPostsModel.self) private var localPosts: LocalPostsModel?
    @Environment(DeletedPostsModel.self) private var deletedPosts: DeletedPostsModel?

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
                if let collection = model.collection {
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
            PostCardView(post: post, endpoints: endpoints, isExpanded: true)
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
            let items = deletedPosts?.visible(model.items) ?? model.items
            if items.isEmpty {
                Text(collection.items.isEmpty ? "This collection is empty." : "The posts in this collection aren't available.")
                    .font(PubkyFont.body)
                    .foregroundStyle(Color.baseMutedForeground)
                    .padding(.vertical, Spacing.s2)
            } else {
                ForEach(items) { item in
                    PostCardView(post: item, endpoints: endpoints)
                        .contentShape(Rectangle())
                        .onTapGesture { linkHandler.open(.post(author: item.details.author, id: item.details.id)) }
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
                        .contentShape(Rectangle())
                        .onTapGesture { linkHandler.open(.post(author: reply.details.author, id: reply.details.id)) }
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
