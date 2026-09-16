import SwiftUI

/// Figma "Pubky / Post / Collection": library icon + name, a "N POSTS" stat pill with the owner's
/// avatar, the description and the collection's tags, over the cover image when there is one.
struct CollectionCardView: View {
    let collection: CollectionContent
    let post: TimelinePost
    let endpoints: NexusEndpoints

    @Environment(\.postLinkHandler) private var linkHandler

    var body: some View {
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
                .frame(height: 24)
                .background(Color.baseBackground, in: Capsule())

                Button {
                    linkHandler.open(.profile(pubky: post.details.author))
                } label: {
                    AvatarView(url: avatarURL, name: post.author?.name, size: 24)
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

            if !post.post.tags.isEmpty {
                FlowLayout(spacing: Spacing.s2) {
                    ForEach(post.post.tags, id: \.label) { tag in
                        TagChipView(label: tag.label, count: tag.taggersCount, isHighlighted: tag.relationship) {
                            linkHandler.open(.tag(label: tag.label))
                        }
                    }
                }
            }
        }
        .padding(Spacing.s6)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background { cover }
        .clipShape(RoundedRectangle(cornerRadius: 8))
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(AccessibilityID.postCard)
    }

    /// Card fill, with the cover image under a left-to-right `card 90% → 50%` wash when present.
    @ViewBuilder
    private var cover: some View {
        if let url = collection.coverURL(endpoints: endpoints) {
            ZStack {
                Color.baseCard
                AsyncImage(url: url) { phase in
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
