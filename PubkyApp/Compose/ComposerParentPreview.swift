import SwiftUI

/// The post a reply answers, compact and read-only, above the reply field: avatar, name, the first lines of
/// its text as the feed renders them, and the thread connector running down to the replier's avatar (the
/// row below it, directly beneath, so the line is continuous).
struct ComposerParentPreview: View {
    let post: TimelinePost
    let endpoints: NexusEndpoints

    /// Lines of the parent's text before it is cut off.
    static let lineLimit = 3

    var body: some View {
        HStack(alignment: .top, spacing: Spacing.s3) {
            VStack(spacing: Spacing.s1) {
                AvatarView(url: avatarURL, name: post.author?.name, size: 40)
                ThreadConnector()
            }
            VStack(alignment: .leading, spacing: Spacing.s1) {
                HStack(spacing: Spacing.s2) {
                    Text(displayName)
                        .font(.custom(PubkyFont.Family.bold, size: 16, relativeTo: .body))
                        .foregroundStyle(Color.baseForeground)
                        .lineLimit(1)
                    Text(post.details.author.shortPubky.uppercased())
                        .font(PubkyFont.label)
                        .tracking(1.2)
                        .foregroundStyle(Color.baseMutedForeground)
                        .lineLimit(1)
                }
                .frame(minHeight: 40, alignment: .leading)
                summary
            }
            .padding(.bottom, Spacing.s4)
            Spacer(minLength: 0)
        }
        // Read-only: links in the text must not navigate behind the sheet.
        .allowsHitTesting(false)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel("Replying to \(displayName): \(Self.plainSummary(of: post))")
        .accessibilityIdentifier(AccessibilityID.composerParentPreview)
    }

    /// The parent's text rendered like the feed does. Articles and collections keep JSON in `content`: they
    /// show their title.
    @ViewBuilder
    private var summary: some View {
        if let title = Self.envelopeTitle(of: post) ?? Self.placeholderText(of: post) {
            Text(title)
                .font(PostTextView.compactFont)
                .foregroundStyle(Color.baseSecondaryForeground)
                .lineLimit(Self.lineLimit)
        } else {
            PostTextView(content: post.details.content, lineLimit: Self.lineLimit)
        }
    }

    private var displayName: String {
        let name = post.author?.name.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        return name.isEmpty ? "Unnamed" : name
    }

    private var avatarURL: URL? {
        guard let author = post.author, author.image != nil else { return nil }
        return endpoints.avatarURL(pubky: author.id, indexedAt: author.indexedAt)
    }

    /// The title of an article or collection, whose `content` is a JSON envelope.
    static func envelopeTitle(of post: TimelinePost) -> String? {
        switch post.details.kind {
        case "long": return ArticleContent.parse(post.details.content)?.title
        case "collection": return CollectionContent.parse(post.details.content)?.name
        default: return nil
        }
    }

    /// A stand-in for a post with nothing to render: a plain repost or attachments only.
    static func placeholderText(of post: TimelinePost) -> String? {
        guard post.details.content.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return nil }
        if post.post.relationships.reposted != nil { return "Reposted a post" }
        return post.attachments.isEmpty && (post.details.attachments ?? []).isEmpty ? nil : "Attachment"
    }

    /// The text VoiceOver reads for the parent.
    static func plainSummary(of post: TimelinePost) -> String {
        envelopeTitle(of: post) ?? placeholderText(of: post) ?? post.details.content
    }
}

/// The line that joins two avatars in a thread: fills the height its row gives it.
struct ThreadConnector: View {
    var body: some View {
        RoundedRectangle(cornerRadius: 1)
            .fill(Color.baseBorder)
            .frame(width: 2)
            .frame(maxHeight: .infinity)
            .padding(.bottom, Spacing.s1)
            .accessibilityHidden(true)
    }
}
