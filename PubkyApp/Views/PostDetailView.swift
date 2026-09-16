import SwiftUI

struct PostDetailView: View {
    @Bindable var model: PostDetailModel
    let endpoints: NexusEndpoints

    @Environment(\.postLinkHandler) private var linkHandler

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
            if model.items.isEmpty {
                Text(collection.items.isEmpty ? "This collection is empty." : "The posts in this collection aren't available.")
                    .font(PubkyFont.body)
                    .foregroundStyle(Color.baseMutedForeground)
                    .padding(.vertical, Spacing.s2)
            } else {
                ForEach(model.items) { item in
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
            if model.replies.isEmpty {
                Text("No replies yet.")
                    .font(PubkyFont.body)
                    .foregroundStyle(Color.baseMutedForeground)
                    .padding(.vertical, Spacing.s2)
            } else {
                ForEach(model.replies) { reply in
                    PostCardView(post: reply, endpoints: endpoints)
                        .contentShape(Rectangle())
                        .onTapGesture { linkHandler.open(.post(author: reply.details.author, id: reply.details.id)) }
                }
            }
        }
    }

    private var repliesTitle: String {
        if case .loaded = model.repliesPhase, !model.replies.isEmpty {
            return "Replies · \(model.replies.count)"
        }
        return "Replies"
    }
}
