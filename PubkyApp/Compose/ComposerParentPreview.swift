import SwiftUI

/// The post a reply answers, compact and read-only, above the reply field: avatar, name, the first lines of
/// its text as the feed renders them, its media in a compact form (`ComposerParentContent` decides which),
/// and the thread connector running down to the replier's avatar (the row below it, directly beneath, so
/// the line is continuous). Web `PostPreviewCard`, cut down so the text field and keyboard keep their room:
/// heights are capped, nothing plays, and it answers no taps.
struct ComposerParentPreview: View, Equatable {
    let post: TimelinePost
    let endpoints: NexusEndpoints

    @Environment(ModerationModel.self) private var moderation: ModerationModel?

    /// Lines of the parent's text before it is cut off.
    static let lineLimit = 3

    /// The composer re-renders on every keystroke; the parent never changes while it is open. `endpoints`
    /// is fixed for the session, so the post alone decides whether this needs drawing again.
    nonisolated static func == (lhs: ComposerParentPreview, rhs: ComposerParentPreview) -> Bool {
        lhs.post == rhs.post
    }

    var body: some View {
        let content = ComposerParentContent(post)
        // Flagged by the moderation account and not shown yet: the card behind the sheet is where it is shown.
        let moderated = moderation?.isBlurred(post) == true
        HStack(alignment: .top, spacing: Spacing.s3) {
            VStack(spacing: Spacing.s1) {
                AvatarView(url: avatarURL, name: post.author?.name, size: 40, pubky: post.details.author)
                ThreadConnector()
            }
            VStack(alignment: .leading, spacing: Spacing.s2) {
                if content.isDeleted {
                    // Web `PostPreviewCard`: the header goes too; the avatar column stays so the thread connector
                    // still reaches the reply.
                    Text(ComposerParentContent.deletedMessage)
                        .font(PubkyFont.caption)
                        .foregroundStyle(Color.baseMutedForeground)
                        .frame(minHeight: 40, alignment: .leading)
                } else {
                    header
                    if moderated {
                        moderatedNote
                    } else {
                        parts(of: content)
                    }
                }
            }
            .padding(.bottom, Spacing.s4)
            Spacer(minLength: 0)
        }
        // Read-only: links in the text must not navigate behind the sheet.
        .allowsHitTesting(false)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(ComposerParentContent.spokenLabel("Replying to", for: post, moderated: moderated))
        .accessibilityIdentifier(AccessibilityID.composerParentPreview)
    }

    private var header: some View {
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
    }

    /// What stands for the content of a moderated parent (web `ModerationBlurOverlay`).
    private var moderatedNote: some View {
        HStack(spacing: Spacing.s2) {
            Image(.iconEyeOff).resizable().frame(width: 16, height: 16)
            Text(ModeratedContentView.Kind(postKind: post.details.kind).label)
        }
        .font(PubkyFont.caption)
        .foregroundStyle(Color.baseMutedForeground)
    }

    /// The text, then the media: thumbnails, files, the attachments Nexus has not described yet, and the
    /// link card, each only when the post has it.
    @ViewBuilder
    private func parts(of content: ComposerParentContent) -> some View {
        switch content.body {
        case .deleted, .empty:
            EmptyView()
        case .text(let text):
            PostTextView(content: text, lineLimit: Self.lineLimit)
        case .article(let title, let excerpt):
            Text(title)
                .font(.custom(PubkyFont.Family.bold, size: 16, relativeTo: .body))
                .foregroundStyle(Color.baseForeground)
                .lineLimit(2)
            if !excerpt.isEmpty {
                Text(excerpt)
                    .font(PostTextView.compactFont)
                    .foregroundStyle(Color.baseSecondaryForeground)
                    .lineLimit(2)
            }
        case .collection(let name):
            Text(name)
                .font(PostTextView.compactFont)
                .foregroundStyle(Color.baseSecondaryForeground)
                .lineLimit(Self.lineLimit)
        case .repost:
            Text("Reposted a post")
                .font(PostTextView.compactFont)
                .foregroundStyle(Color.baseSecondaryForeground)
                .lineLimit(Self.lineLimit)
        }
        if !content.visuals.isEmpty {
            ComposerParentThumbnails(content: content, endpoints: endpoints)
        }
        ForEach(content.shownFiles, id: \.uri) { file in
            ComposerParentFileChip(file: file)
        }
        if content.unresolvedAttachmentCount > 0 {
            HStack(spacing: Spacing.s2) {
                Image(.iconPaperclip).resizable().frame(width: 16, height: 16)
                Text(ComposerParentContent.attachmentCountLabel(content.unresolvedAttachmentCount))
            }
            .font(PubkyFont.caption)
            .foregroundStyle(Color.baseMutedForeground)
        }
        if let link = content.link {
            LinkPreviewView(url: link, style: .compact)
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
