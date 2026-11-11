import SwiftUI

/// Figma "Pubky / Post / Collection": library icon + name, a "N POSTS" stat pill with the owner's
/// avatar, the description and the collection's tags, over the cover image when there is one. On the collection's page
/// the card also holds the page's actions under its tags.
struct CollectionCardView: View {
    let collection: CollectionContent
    let post: TimelinePost
    let endpoints: NexusEndpoints
    /// The card is a button that opens the collection's page (`CardOpenButton`). Off where something else
    /// already opens it: the page itself, and a collection previewed inside a repost.
    var opensCollection = false
    /// The card heads the collection's own page: its tags stay on one row, which scrolls, to keep the hero compact.
    var isHero = false
    /// What the page puts at the foot of its hero (`CollectionHeroActions`), inside the card.
    var actions: AnyView? = nil

    @Environment(\.postLinkHandler) private var linkHandler
    @Environment(LocalPostsModel.self) private var localPosts: LocalPostsModel?

    var body: some View {
        VStack(alignment: .leading, spacing: Spacing.s3) {
            // The tap gesture covers what is read, not the tag editor under it (see `tapOpens`).
            content
                .tapOpens(opensCollection, action: open)

            TagsEditor(uri: SocialWriteService.postURI(author: post.details.author, id: post.details.id), nexusTags: post.post.tags, singleRow: isHero)

            if let actions {
                actions
            }
        }
        .padding(Spacing.s6)
        .frame(maxWidth: .infinity, alignment: .leading)
        .cardOpenButton(opensCollection, label: "Collection \(collection.name), \(collection.items.count) post\(collection.items.count == 1 ? "" : "s")", hint: "Opens the collection", action: open)
        .background { cover }
        .clipShape(RoundedRectangle(cornerRadius: 8))
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(AccessibilityID.postCard)
    }

    /// The name, the stats and the description: everything but the tags.
    private var content: some View {
        VStack(alignment: .leading, spacing: Spacing.s3) {
            HStack(spacing: Spacing.s2) {
                Image(.iconLibrary)
                    .resizable()
                    .frame(width: 24, height: 24)
                    .foregroundStyle(Color.baseForeground)
                Text(collection.name)
                    .font(.custom(PubkyFont.Family.bold, size: 20, relativeTo: .title3))
                    .foregroundStyle(Color.baseForeground)
                    .lineLimit(1)
                    .truncationMode(.tail)
            }
            .accessibilityAddTraits(.isHeader)

            HStack(spacing: Spacing.s2) {
                HStack(spacing: Spacing.s1) {
                    Image(.iconStickyNote).resizable().frame(width: 16, height: 16)
                    Text("\(collection.items.count) POST\(collection.items.count == 1 ? "" : "S")")
                        .font(PubkyFont.label)
                        .tracking(1.2)
                }
                .foregroundStyle(Color.baseMutedForeground)
                .padding(.horizontal, Spacing.s2)
                .padding(.vertical, 2)
                .frame(minHeight: 24)
                .background(Color.baseBackground, in: Capsule())

                Button {
                    linkHandler.open(.profile(pubky: post.details.author))
                } label: {
                    AvatarView(url: avatarURL, name: post.author?.name, size: 24, pubky: post.details.author)
                }
                .buttonStyle(.plain)
                .accessibilityLabel("Open profile of \(post.author?.name ?? post.details.author.shortPubky)")

                Spacer(minLength: 0)

                HStack(spacing: Spacing.s1) {
                    Image(.iconClock).resizable().frame(width: 16, height: 16)
                    Text(RelativeTime.string(fromMilliseconds: post.details.indexedAt))
                        .font(PubkyFont.label)
                        .tracking(1.2)
                }
                .foregroundStyle(Color.baseMutedForeground)
                .accessibilityLabel(RelativeTime.accessibleString(fromMilliseconds: post.details.indexedAt))
            }

            if let description = collection.description, !description.isEmpty {
                Text(description)
                    .font(.custom(PubkyFont.Family.medium, size: 16, relativeTo: .body))
                    .foregroundStyle(Color.baseSecondaryForeground)
                    .fixedSize(horizontal: false, vertical: true)
            }
        }
    }

    private func open() {
        linkHandler.open(.post(author: post.details.author, id: post.details.id))
    }

    /// Card fill, with the cover image under a left-to-right `card 90% → 50%` wash when present. A cover the viewer just
    /// uploaded shows from the file they picked while the CDN catches up (web: the local cover of a new collection).
    @ViewBuilder
    private var cover: some View {
        if let url = localPosts?.localFileURL(for: collection.coverImage ?? "") ?? collection.coverURL(endpoints: endpoints) {
            ZStack {
                Color.baseCard
                CachedAsyncImage(url: url) { phase in
                    if case .success(let image) = phase { image.resizable().scaledToFill() } else { Color.clear }
                }
                LinearGradient(colors: [Color.baseCard.opacity(0.9), Color.baseCard.opacity(0.5)], startPoint: .leading, endPoint: .trailing)
            }
        } else {
            Color.baseCard
        }
    }

    private var avatarURL: URL? {
        guard let author = post.author, author.image != nil else { return nil }
        return endpoints.avatarURL(pubky: author.id, indexedAt: author.indexedAt)
    }
}
