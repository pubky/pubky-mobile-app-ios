import SwiftUI

/// Figma "Pubky / Post": `base/card` surface, radius 8, 24pt padding, 16pt gaps.
struct PostCardView: View {
    /// The post as the list loaded it; `post` is what the card shows.
    private let loaded: TimelinePost
    let endpoints: NexusEndpoints
    /// Detail mode: full content, absolute timestamp.
    var isExpanded = false

    @Environment(\.postLinkHandler) private var linkHandler
    @Environment(\.compose) private var compose
    @Environment(LocalPostsModel.self) private var localPosts: LocalPostsModel?
    @Environment(DeletedPostsModel.self) private var deletedPosts: DeletedPostsModel?
    @Environment(EditedPostsModel.self) private var editedPosts: EditedPostsModel?
    @Environment(LocalProfileModel.self) private var localProfile: LocalProfileModel?
    @Environment(ModerationModel.self) private var moderation: ModerationModel?
    @Environment(LocalCollectionsModel.self) private var localCollections: LocalCollectionsModel?
    @Environment(TagModel.self) private var tagWrites: TagModel?

    /// Whether the tag pill has revealed the post's tags (web `PostInlineTagsActions.tagsExpanded`).
    @State private var tagsExpanded = false
    @State private var tagsPanel: PostTagsPanelModel?

    /// On a collection's own page, the hero's actions (Follow / Unfollow, Delete), drawn inside its card.
    private let collectionActions: AnyView?

    init(post: TimelinePost, endpoints: NexusEndpoints, isExpanded: Bool = false, collectionActions: AnyView? = nil) {
        loaded = post
        self.endpoints = endpoints
        self.isExpanded = isExpanded
        self.collectionActions = collectionActions
    }

    /// `loaded`, with the text of an edit the homeserver accepted while Nexus has not indexed it yet.
    private var post: TimelinePost { editedPosts?.shown(loaded) ?? loaded }

    /// Parsed `{title, body}` for `article` / legacy `long` posts; nil renders the content as a regular post.
    private var article: ArticleContent? {
        guard PostKind(wireValue: post.details.kind) == .article else { return nil }
        return PostRenderCache.shared.article(post.details.content)
    }

    /// Parsed collection envelope for `kind: collection` posts: the one the viewer last wrote, else the snapshot's.
    private var collection: CollectionContent? {
        guard post.details.kind == "collection" else { return nil }
        return PostRenderCache.shared.collection(localCollections?.content(of: post) ?? post.details.content)
    }

    /// Deleted by its author, as Nexus reports it or as the viewer just did: the body becomes a placeholder and
    /// the card loses its tags and actions.
    private var isDeleted: Bool { deletedPosts?.isDeleted(post) ?? post.isTombstone }

    /// Flagged by the moderation account and not shown yet: the content becomes a placeholder (web `PostContentBlurred`).
    private var isBlurred: Bool { moderation?.isBlurred(post) ?? false }

    var body: some View {
        // A collection the viewer just deleted shows the placeholder, not its card.
        if let collection, !isDeleted {
            if isBlurred {
                blurredCollection
            } else {
                CollectionCardView(collection: collection, post: post, endpoints: endpoints, opensCollection: !isExpanded, isHero: isExpanded, actions: collectionActions)
            }
        } else {
            regularCard
        }
    }

    /// The web's "Collection content moderated." card, in place of the collection card.
    private var blurredCollection: some View {
        ModeratedContentView(kind: .collection) { moderation?.unblur(post.id) }
            .padding(Spacing.s6)
            .background(Color.baseCard, in: RoundedRectangle(cornerRadius: 8))
            .accessibilityElement(children: .contain)
            .accessibilityIdentifier(AccessibilityID.postCard)
    }

    private var regularCard: some View {
        VStack(alignment: .leading, spacing: Spacing.s4) {
            // The tap gesture covers what is read, not the controls under it (tags, pills, menu): a control that
            // changes the view under the finger, like the "+" of the tag editor, must not also open the post.
            content
                .tapOpens(!isExpanded, action: openPost)

            if !isDeleted {
                interactRow
            }
        }
        .padding(Spacing.s6)
        // The card opens the post, except in the detail, which is the post.
        .cardOpenButton(!isExpanded, label: openLabel, action: openPost)
        .background(Color.baseCard, in: RoundedRectangle(cornerRadius: 8))
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(AccessibilityID.postCard)
    }

    /// The card from the repost line to the link preview: everything but the tags and actions.
    private var content: some View {
        VStack(alignment: .leading, spacing: Spacing.s4) {
            if post.post.relationships.reposted != nil, !isDeleted {
                repostHeader
            }

            header

            // While the files recorded when the viewer published it are kept, they are shown instead of Nexus's
            // (web `PostAttachments`), also for an article's cover.
            let files = localPosts?.shownAttachments(for: post) ?? post.attachments

            if isDeleted {
                PostTombstoneView(message: PostTombstone.message(for: post))
            } else if isBlurred {
                // The header and the actions stay; nothing of the content is built, so nothing of it is fetched.
                ModeratedContentView(kind: .post) { moderation?.unblur(post.id) }
                if post.post.relationships.reposted != nil {
                    RepostPreviewCard(original: post.original, endpoints: endpoints)
                }
            } else if let article {
                if isExpanded {
                    ArticleDetailView(article: article, attachments: files, attachmentURIs: post.details.attachments, endpoints: endpoints)
                } else {
                    ArticleCardView(article: article, attachments: files, attachmentURIs: post.details.attachments, endpoints: endpoints)
                }
            } else {
                if !post.details.content.isEmpty {
                    PostTextView(content: post.details.content, lineLimit: isExpanded ? nil : 12)
                }

                if post.post.relationships.reposted != nil {
                    RepostPreviewCard(original: post.original, endpoints: endpoints)
                }

                if !files.isEmpty {
                    MediaAttachmentsView(files: files, endpoints: endpoints, showsAll: isExpanded)
                } else if let attachments = post.details.attachments, !attachments.isEmpty {
                    HStack(spacing: Spacing.s2) {
                        Image(.iconPaperclip).resizable().frame(width: 16, height: 16)
                        Text("\(attachments.count) attachment\(attachments.count == 1 ? "" : "s")")
                    }
                    .font(PubkyFont.caption)
                    .foregroundStyle(Color.baseMutedForeground)
                }

                if let url = PostRenderCache.shared.firstExternalURL(in: post.details.content) {
                    LinkPreviewView(url: url)
                }
            }

            if isExpanded {
                Text(RelativeTime.accessibleString(fromMilliseconds: post.details.indexedAt))
                    .font(PubkyFont.label)
                    .foregroundStyle(Color.baseMutedForeground)
            }
        }
    }

    private func openPost() {
        linkHandler.open(Self.link(opening: post, actionTarget: actionTarget))
    }

    /// What the card opens: the post its actions act on, as the web's `handlePostClick(displayedPostId)` does, so the
    /// viewer's own plain repost opens its original; the card's own post when there is no such target.
    nonisolated static func link(opening post: TimelinePost, actionTarget: TimelinePost?) -> PostLink {
        let target = actionTarget ?? post
        return .post(author: target.details.author, id: target.details.id)
    }

    /// What VoiceOver says for the card as a button; the text and the controls are read after it, each on its own.
    private var openLabel: String {
        let noun = isDeleted ? "Deleted post" : (post.post.relationships.reposted != nil ? "Repost" : "Post")
        return "\(noun) by \(displayName), \(RelativeTime.accessibleString(fromMilliseconds: post.details.indexedAt))"
    }

    // MARK: Header

    private var repostHeader: some View {
        HStack(spacing: Spacing.s2) {
            Image(.iconRepeat).resizable().frame(width: 16, height: 16)
            Text("Reposted")
                .font(.custom(PubkyFont.Family.bold, size: 16, relativeTo: .body))
            Spacer()
        }
        .foregroundStyle(Color.baseForeground)
    }

    private var header: some View {
        PostCardHeader(authorID: post.details.author, displayName: displayName, avatarName: shownAuthor?.name, avatarURL: avatarURL, timestamp: isExpanded ? nil : post.details.indexedAt)
    }

    // MARK: Interact row

    private var interactRow: some View {
        VStack(alignment: .leading, spacing: Spacing.s4) {
            if let target = actionTarget {
                TagsEditor(uri: SocialWriteService.postURI(author: target.details.author, id: target.details.id), nexusTags: target.post.tags, panel: tagsExpanded ? tagsPanel : nil)
            }
            // One row starting at the tags' left edge while the pills fit (web `PostMain`'s `justify-start` on a
            // phone); at large text sizes they wrap onto a second row instead of squeezing the counts until they clip.
            // No Spacer in the row: its spacing would count towards the row's ideal width and give way to the wrapping
            // layout 8pt before the pills stop fitting.
            ViewThatFits(in: .horizontal) {
                HStack(spacing: Spacing.s2) { actionPills }
                FlowLayout(spacing: Spacing.s2) { actionPills }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
    }

    @ViewBuilder
    private var actionPills: some View {
        if let target = actionTarget {
            let replies = replyCount(of: target)
            // A repost the viewer just made counts at once (see `displayedRepostCount`).
            let reposts = localPosts?.displayedRepostCount(for: target) ?? target.post.counts.reposts
            PostActionPill(icon: .iconTag, count: target.post.counts.uniqueTags, accessibilityLabel: "\(target.post.counts.uniqueTags) tags", hint: tagsExpanded ? "Hide this post's tags" : "Show this post's tags", identifier: AccessibilityID.tagPill) {
                toggleTags(of: target)
            }
            // Replies the viewer just wrote count at once, and once (see `displayedReplyCount`).
            PostActionPill(icon: .iconMessageCircle, count: replies, accessibilityLabel: "\(replies) replies", hint: "Reply to this post", identifier: AccessibilityID.replyPill) {
                compose(.reply(to: target))
            }
            PostActionPill(icon: .iconRepeat, count: reposts, accessibilityLabel: "\(reposts) reposts", hint: "Repost this post", identifier: AccessibilityID.repostPill) {
                compose(.repost(of: target))
            }
            // Acts on the card's own post, not `target`: the web saves `postId`, not the displayed original.
            if FeatureFlags.bookmarks || FeatureFlags.collectionWrites {
                PostSavePill(post: post)
            } else {
                PostActionPill(icon: .iconLibrary, accessibilityLabel: "Collect")
            }
        }
        // The menu stays on the card's own post: deleting a repost is how iOS undoes one (the web has Undo).
        PostMenuButton(post: post, endpoints: endpoints)
    }

    /// What the tags, reply and repost act on, with their counts (`TimelinePost.actionTarget`): the original of the
    /// viewer's own plain repost, else this post; nil, and only the menu, when that original is deleted, missing or a
    /// collection.
    private var actionTarget: TimelinePost? {
        post.actionTarget(viewer: deletedPosts?.pubky) { deletedPosts?.isDeleted($0) ?? $0.isTombstone }
    }

    private func toggleTags(of target: TimelinePost) {
        if tagsPanel == nil {
            tagsPanel = tagWrites?.postTagsPanel(author: target.details.author, id: target.details.id)
        }
        tagsExpanded.toggle()
    }

    private func replyCount(of target: TimelinePost) -> Int {
        let shown = localPosts?.displayedReplyCount(for: target) ?? target.post.counts.replies
        return deletedPosts?.replyCount(shown, ofPost: target.id) ?? shown
    }

    private var shownAuthor: NexusUserDetails? {
        Self.shownAuthor(post.author, localProfile: localProfile)
    }

    /// `author`, with the profile the viewer saved this session when it is theirs (the web's cards follow its local
    /// user row).
    static func shownAuthor(_ author: NexusUserDetails?, localProfile: LocalProfileModel?) -> NexusUserDetails? {
        author.map { localProfile?.details($0) ?? $0 }
    }

    private var displayName: String {
        let name = shownAuthor?.name.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        return name.isEmpty ? "Unnamed" : name
    }

    private var avatarURL: URL? {
        guard let author = post.author, author.image != nil else { return nil }
        return endpoints.avatarURL(pubky: author.id, indexedAt: author.indexedAt)
    }
}

/// The author row of a card: avatar, name, short pubky and, in the feed, how long ago. At the accessibility text
/// sizes the row reflows (the time goes under the author and the name may wrap) instead of truncating the name to
/// "Fix…" and breaking the date over two lines beside it.
private struct PostCardHeader: View {
    let authorID: String
    let displayName: String
    let avatarName: String?
    let avatarURL: URL?
    /// `nil` in the detail, which shows the absolute time under the post.
    let timestamp: NexusTimestamp?

    @Environment(\.postLinkHandler) private var linkHandler
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize

    private var reflows: Bool { dynamicTypeSize.isAccessibilitySize }

    var body: some View {
        if reflows {
            VStack(alignment: .leading, spacing: Spacing.s2) {
                author
                if let timestamp { time(timestamp) }
            }
        } else {
            HStack(alignment: .top, spacing: Spacing.s2) {
                author
                Spacer(minLength: Spacing.s2)
                if let timestamp { time(timestamp) }
            }
        }
    }

    private var author: some View {
        Button {
            linkHandler.open(.profile(pubky: authorID))
        } label: {
            HStack(spacing: Spacing.s2) {
                AvatarView(url: avatarURL, name: avatarName, size: 40, pubky: authorID)
                VStack(alignment: .leading, spacing: 0) {
                    Text(displayName)
                        .font(.custom(PubkyFont.Family.bold, size: 16, relativeTo: .body))
                        .foregroundStyle(Color.baseForeground)
                        .lineLimit(reflows ? nil : 1)
                        .multilineTextAlignment(.leading)
                        .accessibilityIdentifier(AccessibilityID.postAuthor)
                    Text(authorID.shortPubky.uppercased())
                        .font(PubkyFont.label)
                        .tracking(1.2)
                        .foregroundStyle(Color.baseMutedForeground)
                        .lineLimit(reflows ? nil : 1)
                }
            }
        }
        .buttonStyle(.plain)
        .accessibilityLabel("Open profile of \(displayName)")
    }

    private func time(_ timestamp: NexusTimestamp) -> some View {
        HStack(spacing: Spacing.s1) {
            Image(.iconClock).resizable().frame(width: 16, height: 16)
            Text(RelativeTime.string(fromMilliseconds: timestamp))
                .font(PubkyFont.label)
                .tracking(1.2)
                .lineLimit(reflows ? nil : 1)
        }
        // Beside the author it keeps its width (the name gives way), under it there is room to wrap.
        .fixedSize(horizontal: !reflows, vertical: false)
        .foregroundStyle(Color.baseMutedForeground)
        // Said by the open button ("Post by …, <time>").
        .accessibilityHidden(true)
    }
}

/// Left-aligned wrapping row, for tag chips (Figma `flex-wrap`). A chip that is wider than the row on its own is
/// given the row's width to fit in (its label truncates or wraps), instead of overflowing the card.
struct FlowLayout: Layout {
    var spacing: CGFloat = 8

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        let width = proposal.width ?? .infinity
        var x: CGFloat = 0, y: CGFloat = 0, rowHeight: CGFloat = 0
        for subview in subviews {
            let size = Self.fittedSize(of: subview, maxWidth: width)
            if x > 0, x + size.width > width {
                x = 0
                y += rowHeight + spacing
                rowHeight = 0
            }
            x += size.width + spacing
            rowHeight = max(rowHeight, size.height)
        }
        return CGSize(width: width == .infinity ? x : width, height: y + rowHeight)
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        var x = bounds.minX, y = bounds.minY, rowHeight: CGFloat = 0
        for subview in subviews {
            let size = Self.fittedSize(of: subview, maxWidth: bounds.width)
            if x > bounds.minX, x + size.width > bounds.maxX {
                x = bounds.minX
                y += rowHeight + spacing
                rowHeight = 0
            }
            subview.place(at: CGPoint(x: x, y: y), proposal: ProposedViewSize(size))
            x += size.width + spacing
            rowHeight = max(rowHeight, size.height)
        }
    }

    /// The subview's ideal size, or, when that is wider than the row, its size when proposed the row's width.
    private static func fittedSize(of subview: LayoutSubview, maxWidth: CGFloat) -> CGSize {
        let ideal = subview.sizeThatFits(.unspecified)
        guard maxWidth.isFinite, ideal.width > maxWidth else { return ideal }
        let fitted = subview.sizeThatFits(ProposedViewSize(width: maxWidth, height: nil))
        return CGSize(width: min(fitted.width, maxWidth), height: fitted.height)
    }
}

/// Web `PostPreviewCard` (`bg-muted`): the reposted post nested in the repost, read-only and
/// tappable into the original. Collections render their collection card. A missing original shows
/// the web's "Post not found." row.
struct RepostPreviewCard: View {
    let original: EmbeddedPost?
    let endpoints: NexusEndpoints

    @Environment(\.postLinkHandler) private var linkHandler
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @Environment(DeletedPostsModel.self) private var deletedPosts: DeletedPostsModel?
    @Environment(ModerationModel.self) private var moderation: ModerationModel?

    /// At the accessibility sizes the author lines wrap and stack instead of truncating to "Sat…".
    private var reflows: Bool { dynamicTypeSize.isAccessibilitySize }

    var body: some View {
        Group {
            if let original, deletedPosts?.isDeleted(original.asTimelinePost) ?? original.isTombstone {
                // Like the web's preview of a deleted post: the placeholder alone, still opening the original.
                unavailable(PostTombstone.message, opening: original)
            } else if let original {
                let post = original.asTimelinePost
                VStack(alignment: .leading, spacing: Spacing.s3) {
                    HStack(alignment: .center, spacing: Spacing.s2) {
                        AvatarView(url: avatarURL(post), name: post.author?.name, size: 32, pubky: post.details.author)
                        VStack(alignment: .leading, spacing: 0) {
                            Text(post.author?.name.isEmpty == false ? post.author!.name : post.details.author.shortPubky.uppercased())
                                .font(.custom(PubkyFont.Family.bold, size: 14, relativeTo: .subheadline))
                                .foregroundStyle(Color.baseForeground)
                                .lineLimit(reflows ? nil : 1)
                            let handle = Text(post.details.author.shortPubky.uppercased())
                            let age = HStack(spacing: Spacing.s1) {
                                Image(.iconClock).resizable().frame(width: 12, height: 12)
                                Text(RelativeTime.string(fromMilliseconds: post.details.indexedAt))
                            }
                            Group {
                                if reflows {
                                    VStack(alignment: .leading, spacing: 0) { handle; age }
                                } else {
                                    HStack(spacing: Spacing.s2) { handle; age }
                                }
                            }
                            .font(PubkyFont.label)
                            .tracking(1.2)
                            .foregroundStyle(Color.baseMutedForeground)
                            .lineLimit(reflows ? nil : 1)
                        }
                        Spacer(minLength: 0)
                    }

                    if moderation?.isBlurred(post) == true {
                        ModeratedContentView(kind: ModeratedContentView.Kind(postKind: post.details.kind)) { moderation?.unblur(post.id) }
                    } else if post.details.kind == "collection", let collection = PostRenderCache.shared.collection(post.details.content) {
                        CollectionCardView(collection: collection, post: post, endpoints: endpoints)
                    } else if PostKind(wireValue: post.details.kind) == .article, let article = PostRenderCache.shared.article(post.details.content) {
                        ArticleCardView(article: article, attachments: post.attachments, attachmentURIs: post.details.attachments, endpoints: endpoints)
                    } else {
                        if !post.details.content.isEmpty {
                            PostTextView(content: post.details.content, lineLimit: 8)
                        }
                        if !post.attachments.isEmpty {
                            MediaAttachmentsView(files: post.attachments, endpoints: endpoints)
                        }
                        if let url = PostRenderCache.shared.firstExternalURL(in: post.details.content) {
                            LinkPreviewView(url: url)
                        }
                    }
                }
                .padding(Spacing.s4)
                .frame(maxWidth: .infinity, alignment: .leading)
                .opensAsCard(label: "Original post by \(name(of: post))", hint: "Opens the original post") { open(original) }
                .background(Color.baseSecondary.opacity(0.5), in: RoundedRectangle(cornerRadius: 8))
                .accessibilityElement(children: .contain)
                .accessibilityIdentifier(AccessibilityID.repostPreview)
            } else {
                unavailable("Post not found.", opening: nil)
            }
        }
    }

    /// The one-line body of a preview with nothing to show: a deleted original, which still opens (its thread
    /// is there), or one Nexus does not have.
    private func unavailable(_ message: String, opening original: EmbeddedPost?) -> some View {
        Text(message)
            .font(PubkyFont.caption)
            .foregroundStyle(Color.baseMutedForeground)
            .padding(Spacing.s4)
            .frame(maxWidth: .infinity, alignment: .leading)
            .opensAsCard(original != nil, label: "Deleted original post", hint: "Opens the original post") {
                if let original { open(original) }
            }
            .background(Color.baseSecondary.opacity(0.5), in: RoundedRectangle(cornerRadius: 8))
            .accessibilityIdentifier(AccessibilityID.repostPreview)
    }

    private func open(_ original: EmbeddedPost) {
        linkHandler.open(.post(author: original.post.details.author, id: original.post.details.id))
    }

    private func name(of post: TimelinePost) -> String {
        let name = post.author?.name.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        return name.isEmpty ? post.details.author.shortPubky : name
    }

    private func avatarURL(_ post: TimelinePost) -> URL? {
        guard let author = post.author, author.image != nil else { return nil }
        return endpoints.avatarURL(pubky: author.id, indexedAt: author.indexedAt)
    }
}
