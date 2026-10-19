import Foundation

/// What the reply composer shows of the post being answered, decided once from the `TimelinePost` so the
/// view only draws it and tests can pin every case. The web's `PostPreviewCard` renders the parent's
/// text, link embed and attachments through `PostContentBase`; here each is cut down to a compact form
/// (a thumbnail strip, a file chip, the small link card) so the text field keeps its room.
struct ComposerParentContent: Equatable {
    enum Body: Equatable {
        /// The tombstone: nothing else of the post is shown (web `isPostDeleted` in `PostPreviewCard`).
        case deleted
        case text(String)
        /// `kind: long`: `content` is a JSON envelope; the first paragraph stands for the body.
        case article(title: String, excerpt: String)
        /// `kind: collection`: `content` is a JSON envelope; its name is what a reader sees.
        case collection(name: String)
        /// A plain repost has nothing of its own to quote.
        case repost
        /// Attachments only: the media below is the content.
        case empty
    }

    /// What Nexus keeps as the content of a deleted post.
    static let deletedMarker = "[DELETED]"
    /// Web `PostUnavailable` copy for a deleted post.
    static let deletedMessage = "This post has been deleted by its author."
    /// Thumbnails in the strip; more become a "+N" on the last one.
    static let maxThumbnails = 4
    /// File chips shown; the rest are counted in the spoken summary only.
    static let maxFiles = 2

    let body: Body
    /// Images and videos, in the post's order.
    let visuals: [NexusFileDetails]
    /// Audio and every other file type: never played or opened from here.
    let files: [NexusFileDetails]
    /// Attachments the post lists that Nexus has not returned yet (no file details to draw).
    let unresolvedAttachmentCount: Int
    /// The first external link of a regular post, which the feed shows as a preview card.
    let link: URL?

    init(_ post: TimelinePost) {
        let content = post.details.content
        if content == Self.deletedMarker {
            body = .deleted
            (visuals, files, unresolvedAttachmentCount, link) = ([], [], 0, nil)
            return
        }
        switch post.details.kind {
        case "long":
            if let article = ArticleContent.parse(content) {
                body = .article(title: article.title, excerpt: article.excerpt)
                (visuals, files, unresolvedAttachmentCount, link) = ([], [], 0, nil)
                return
            }
        case "collection":
            if let collection = CollectionContent.parse(content) {
                body = .collection(name: collection.name)
                (visuals, files, unresolvedAttachmentCount, link) = ([], [], 0, nil)
                return
            }
        default:
            break
        }

        let hasText = !content.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        if hasText {
            body = .text(content)
        } else {
            body = post.post.relationships.reposted != nil ? .repost : .empty
        }
        visuals = post.attachments.filter { $0.isImage || $0.isVideo }
        files = post.attachments.filter { !$0.isImage && !$0.isVideo }
        unresolvedAttachmentCount = post.attachments.isEmpty ? (post.details.attachments?.count ?? 0) : 0
        link = hasText ? PostContentParser.firstExternalURL(in: content) : nil
    }

    var isDeleted: Bool { body == .deleted }

    /// The thumbnails drawn, and how many more there are behind the last one.
    var thumbnails: [NexusFileDetails] { Array(visuals.prefix(Self.maxThumbnails)) }
    var hiddenThumbnailCount: Int { max(0, visuals.count - Self.maxThumbnails) }
    var shownFiles: [NexusFileDetails] { Array(files.prefix(Self.maxFiles)) }

    /// What VoiceOver reads for the parent, media included (the visual pieces are hidden from it).
    var spokenSummary: String {
        var parts: [String] = []
        switch body {
        case .deleted: return Self.deletedMessage
        case .text(let text): parts.append(text)
        case .article(let title, let excerpt): parts.append(excerpt.isEmpty ? "Article: \(title)" : "Article: \(title). \(excerpt)")
        case .collection(let name): parts.append("Collection: \(name)")
        case .repost: parts.append("Reposted a post")
        case .empty: break
        }
        let images = visuals.filter(\.isImage).count
        let videos = visuals.count - images
        if images > 0 { parts.append(images == 1 ? "1 image" : "\(images) images") }
        if videos > 0 { parts.append(videos == 1 ? "1 video" : "\(videos) videos") }
        if !files.isEmpty { parts.append(files.count == 1 ? "File: \(files[0].name)" : "\(files.count) files") }
        if unresolvedAttachmentCount > 0 { parts.append(Self.attachmentCountLabel(unresolvedAttachmentCount)) }
        if let link { parts.append("Link: \(PostContentParser.compactLabel(for: link))") }
        return parts.joined(separator: ". ")
    }

    /// What VoiceOver reads for the post a composer shows, read-only, as one element: what the composer does with it
    /// ("Replying to", "Reposting"), its author and `spokenSummary`; a deleted post is only the deleted message. A
    /// nameless author is `unnamed`, what the preview shows for them. A `moderated` post (flagged by the moderation
    /// account and not shown yet) says only that, as the picture does; deleted wins.
    static func spokenLabel(_ action: String, for post: TimelinePost, unnamed: String = "Unnamed", moderated: Bool = false) -> String {
        let content = ComposerParentContent(post)
        guard !content.isDeleted else { return content.spokenSummary }
        let name = post.author?.name.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let said = moderated ? ModeratedContentView.Kind(postKind: post.details.kind).label : content.spokenSummary
        return "\(action) \(name.isEmpty ? unnamed : name): \(said)"
    }

    /// `spokenLabel` for the repost's preview, `RepostPreviewCard`, which shows a nameless author's short pubky.
    static func spokenRepostLabel(for original: TimelinePost, moderated: Bool = false) -> String {
        spokenLabel("Reposting", for: original, unnamed: original.details.author.shortPubky, moderated: moderated)
    }

    static func attachmentCountLabel(_ count: Int) -> String {
        "\(count) attachment\(count == 1 ? "" : "s")"
    }
}
