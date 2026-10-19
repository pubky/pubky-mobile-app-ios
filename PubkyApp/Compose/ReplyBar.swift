import SwiftUI

/// The bar pinned to the bottom of a post's detail (web `QuickReply`): the viewer's avatar and a capsule
/// prompt, "Reply to {name}…". It does not take input itself; tapping it opens the reply composer, which
/// keeps one composer for every way in.
struct ReplyBar: View {
    let post: TimelinePost
    /// The viewer as far as the session profile says; the avatar falls back to their initial.
    let viewer: UserProfile?

    @Environment(\.compose) private var compose
    @Environment(EditedPostsModel.self) private var editedPosts: EditedPostsModel?

    var body: some View {
        Button {
            // The reply's parent preview shows the text the thread shows, edited or not.
            compose(.reply(to: editedPosts?.shown(post) ?? post))
        } label: {
            HStack(spacing: Spacing.s3) {
                AvatarView(url: viewer?.avatarURL, name: viewer?.name, size: 40, pubky: viewer?.pubky)
                // 44pt at the default size; the prompt wraps and the capsule grows with it at larger ones.
                Text("Reply to \(name)…")
                    .font(PubkyFont.caption)
                    .foregroundStyle(Color.baseMutedForeground)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding(.horizontal, Spacing.s4)
                    .padding(.vertical, Spacing.s3)
                    .frame(minHeight: 44)
                    .background(Color.baseSecondary.opacity(0.6), in: Capsule())
                    .overlay(Capsule().strokeBorder(Color.baseBorder, lineWidth: 1))
            }
            .padding(.horizontal, Spacing.s4)
            .padding(.vertical, Spacing.s2)
            .frame(maxWidth: .infinity)
            .background(Color.baseBackground)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel("Reply to \(name)")
        .accessibilityAddTraits(.isButton)
        .accessibilityIdentifier(AccessibilityID.replyBar)
    }

    private var name: String {
        let name = post.author?.name.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        return name.isEmpty ? "this post" : name
    }
}
