import SwiftUI

/// What a post's "More" menu offers and the strings it copies (web `usePostMenuActions`). Pure, so the
/// rules are tested without a view. The menu holds only what iOS can do today: copying, editing and deleting your
/// own posts, and reporting somebody else's; Follow and Mute come with their flows.
struct PostMenuActions: Equatable {
    /// `https://pubky.app/post/<author>/<id>`, the shape `InAppLinkResolver` parses.
    let link: String
    /// What "Copy text of post" copies; nil hides the item. Articles and collections keep a JSON envelope
    /// in `content`, which is no use on the pasteboard (the web hides the item for both), and a post
    /// without text (a plain repost, an image alone) has nothing to copy.
    let text: String?
    /// Only the viewer's own posts, never a collection (its cover file goes with it on the web, which iOS
    /// does not do yet) and never one that is already deleted.
    let canDelete: Bool
    /// Edit post (web `usePostMenuActions`): only the viewer's own posts, of a kind the composer writes (a collection has
    /// its own editor on the web, which iOS does not have), not one that is deleted, and not a lock post (it would lose its
    /// lock link: iOS has no locks). A repost is edited only with its original loaded, as the web would drop the embed
    /// without it. Behind `FeatureFlags.postEditing`.
    let canEdit: Bool
    /// Web usePostMenuActions: "Report post" on somebody else's post, never one that is already deleted. The rule
    /// ignores the kind, as the web's hook does; the item shows only where the menu is drawn, and collection cards draw none.
    let canReport: Bool

    init(post: TimelinePost, viewer: String?, isDeleted: Bool = false, editingEnabled: Bool = FeatureFlags.postEditing, webURL: URL) {
        let details = post.details
        link = webURL.appendingPathComponent("post").appendingPathComponent(details.author).appendingPathComponent(details.id).absoluteString
        let postKind = PostKind(wireValue: details.kind)
        let isEnvelope = postKind == .collection || (postKind == .article && PostRenderCache.shared.article(details.content) != nil)
        let hasText = !details.content.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        text = isEnvelope || !hasText || isDeleted ? nil : details.content
        canDelete = !isDeleted && postKind != .collection && viewer != nil && viewer == details.author
        let isOwn = viewer != nil && viewer == details.author
        // A kind the composer writes: `PostKind` knows a collection too, which has its own editor on the web.
        let composerWritesKind = postKind.map { $0 != .collection } ?? false
        let embedIsLoaded = post.post.relationships.reposted == nil || post.original != nil
        canEdit = editingEnabled && !isDeleted && isOwn && composerWritesKind && details.lock == nil && embedIsLoaded
        canReport = !isDeleted && viewer != nil && viewer != details.author
    }
}

/// The card's "More" pill (the same 32pt secondary capsule as the other action pills, `PostActionPill`), opening the
/// Figma "Pubky / Dropdown / Menu More" as a popover: copy link, copy text and, on the viewer's own posts, edit and delete
/// or, on somebody else's, report. A popover, not a native `Menu`: a menu draws in the system's colours and tints its
/// icons with the brand, where the design has the `base/popover` panel with muted items.
struct PostMenuButton: View {
    let post: TimelinePost
    let endpoints: NexusEndpoints

    @Environment(DeletedPostsModel.self) private var deletedPosts: DeletedPostsModel?
    @Environment(\.compose) private var compose
    @Environment(\.support) private var support
    /// The pill shows a check for a moment after something was copied, like the profile's copy pill.
    @State private var didCopy = false
    @State private var copyFeedback = 0
    @State private var confirmsDelete = false
    @State private var showsMenu = false
    /// What a chosen item does once the popover is gone: a sheet or dialog cannot present while it is still closing.
    @State private var pendingAction: (() -> Void)?

    private var actions: PostMenuActions {
        PostMenuActions(post: post, viewer: deletedPosts?.pubky, isDeleted: deletedPosts?.isDeleted(post) ?? post.isTombstone, webURL: endpoints.configuration.webURL)
    }

    var body: some View {
        Button {
            showsMenu = true
        } label: {
            Image(didCopy ? .iconCheck : .iconEllipsis)
                .resizable()
                .frame(width: 16, height: 16)
                .foregroundStyle(Color.baseMutedForeground)
                .padding(.horizontal, 14)
                .frame(height: 32)
                .background(Color.baseSecondary, in: Capsule())
                .contentShape(Capsule())
        }
        .buttonStyle(.plain)
        .accessibilityLabel("More")
        .accessibilityHint(hint)
        .accessibilityIdentifier(AccessibilityID.postMenu)
        .popover(isPresented: $showsMenu) {
            menu
                .presentationCompactAdaptation(.popover)
                .presentationBackground(Color.baseBackground)
        }
        .onChange(of: showsMenu) { _, isShown in
            guard !isShown, let action = pendingAction else { return }
            pendingAction = nil
            action()
        }
        .confirmationDialog("Delete post?", isPresented: $confirmsDelete, titleVisibility: .visible) {
            Button("Delete", role: .destructive) {
                Task { await deletedPosts?.delete(post) }
            }
            .accessibilityIdentifier(AccessibilityID.deletePostConfirmButton)
            // iOS 26 shows this dialog as a popover, which leaves out cancel-role buttons (as in the composer's
            // discard dialog): a plain button keeps "Cancel" on screen there, the role keeps it apart before.
            if #available(iOS 26, *) {
                Button("Cancel") {}
                    .accessibilityIdentifier(AccessibilityID.deletePostCancelButton)
            } else {
                Button("Cancel", role: .cancel) {}
                    .accessibilityIdentifier(AccessibilityID.deletePostCancelButton)
            }
        } message: {
            Text("This action cannot be undone. The post will be permanently deleted.")
        }
        .sensoryFeedback(.success, trigger: copyFeedback)
        .task(id: didCopy) {
            guard didCopy else { return }
            try? await Task.sleep(for: .seconds(1.5))
            didCopy = false
        }
    }

    /// Figma "Pubky / Dropdown / Menu More": 16pt padding, items 10pt apart, a 16pt icon 8pt before `text-base/medium`,
    /// all in `base/muted-foreground`; Delete post in `base/destructive` under a rule.
    private var menu: some View {
        VStack(alignment: .leading, spacing: 0) {
            item("Copy link to post", icon: .iconLink) { copy(actions.link, announcement: "Link copied") }
            if let text = actions.text {
                item("Copy text of post", icon: .iconFileText) { copy(text, announcement: "Text copied") }
            }
            if actions.canEdit {
                item("Edit post", icon: .iconSquarePen, afterClosing: true) { compose(.edit(post)) }
            }
            if FeatureFlags.reportPost, actions.canReport {
                item("Report post", icon: .iconFlag, afterClosing: true) { support(.reportPost(postURL: actions.link)) }
            }
            if actions.canDelete {
                Rectangle().fill(Color.baseBorder).frame(height: 1).padding(.vertical, 5)
                item("Delete post", icon: .iconTrash2, color: .baseDestructive, afterClosing: true) { confirmsDelete = true }
            }
        }
        .padding(.horizontal, Spacing.s4)
        .padding(.vertical, Spacing.s4 - 5)
        .frame(minWidth: 200, alignment: .leading)
        .fixedSize()
    }

    /// One row. `afterClosing` waits for the popover to go before acting, for what presents something of its own.
    private func item(_ title: String, icon: ImageResource, color: Color = .baseMutedForeground, afterClosing: Bool = false, action: @escaping () -> Void) -> some View {
        Button {
            if afterClosing { pendingAction = action } else { action() }
            showsMenu = false
        } label: {
            HStack(spacing: Spacing.s2) {
                Image(icon).resizable().frame(width: 16, height: 16)
                Text(title)
                    .font(.custom(PubkyFont.Family.medium, size: 16, relativeTo: .body))
                    .lineLimit(1)
            }
            .foregroundStyle(color)
            // The rows' 10pt gap, split above and below each, so all of it can be tapped.
            .padding(.vertical, 5)
            .frame(maxWidth: .infinity, minHeight: 34, alignment: .leading)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(title)
    }

    private var hint: String {
        if actions.canEdit && actions.canDelete { return "Copy link or text, edit or delete this post" }
        if actions.canDelete { return "Copy link or text, or delete this post" }
        if FeatureFlags.reportPost, actions.canReport { return "Copy link or text, or report this post" }
        return "Copy link or text"
    }

    private func copy(_ string: String, announcement: String) {
        UIPasteboard.general.string = string
        didCopy = true
        copyFeedback += 1
        AccessibilityNotification.Announcement(announcement).post()
    }
}
