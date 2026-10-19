import SwiftUI

/// The short confirmation after a post, reply or repost was published, with the way to look at it: "Post published" /
/// "Reply published" / "Reposted" (the web's toast), or, when some tags did not land, the post's tag failure (the post
/// itself is out). After an edit of a post, "Post updated", after an Edit profile save, "Profile updated", and any other
/// plain confirmation (`text`), each with nothing to view.
struct PublishNotice: Identifiable, Equatable {
    enum Kind: Equatable { case post, reply, repost, profile, edited, text(String) }

    /// Distinguishes one notice from the next so the auto-dismiss timer restarts for each.
    let id = UUID()
    let kind: Kind
    let someTagsFailed: Bool
    /// What "View" opens: the new post (a plain repost's original, which its card opens), or the thread a reply belongs
    /// to. Nil for a saved profile: no "View".
    let target: AppRoute?

    var message: String {
        // Only a publish can have failed tags: a profile notice never does.
        if someTagsFailed { return "Posted, but some tags couldn't be added." }
        switch kind {
        case .post: return "Post published"
        case .reply: return "Reply published"
        case .repost: return "Reposted"
        case .profile: return "Profile updated"
        case .edited: return "Post updated"
        case .text(let message): return message
        }
    }

    /// The web's toast after a profile save, which then opens the profile: text only.
    static func profileUpdated() -> PublishNotice {
        PublishNotice(kind: .profile, someTagsFailed: false, target: nil)
    }

    /// A confirmation that is only text, such as "Post saved to bookmarks": nothing to view.
    static func text(_ message: String) -> PublishNotice {
        PublishNotice(kind: .text(message), someTagsFailed: false, target: nil)
    }

    private init(kind: Kind, someTagsFailed: Bool, target: AppRoute?) {
        self.kind = kind
        self.someTagsFailed = someTagsFailed
        self.target = target
    }

    /// The notice for a publish from `context`, viewed from `viewer`'s own homeserver.
    init(published: ComposerModel.Published, context: ComposeContext) {
        someTagsFailed = published.someTagsFailed
        if context.isEdit {
            // The web's toast has no action: the edited post is where it was.
            kind = .edited
            target = nil
        } else if let parent = context.parent {
            kind = .reply
            target = .post(author: parent.details.author, id: parent.details.id)
        } else if let original = context.original, published.post.isPlainRepost {
            kind = .repost
            target = .post(author: original.details.author, id: original.details.id)
        } else {
            kind = context.isRepost ? .repost : .post
            target = .post(author: published.post.details.author, id: published.post.details.id)
        }
    }

    /// A reply is already in front of the reader when the thread it joined is on top of the stack.
    func isVisible(onTopOf route: AppRoute?) -> Bool {
        kind == .reply && route == target
    }

    /// What the banner shows over `route`: nothing when the reply is already in front of the reader and nothing else
    /// needs saying; else this notice, without "View" when its target is the route on top (`Router.push` ignores it).
    func shown(onTopOf route: AppRoute?) -> PublishNotice? {
        if isVisible(onTopOf: route) && !someTagsFailed { return nil }
        return route == target ? PublishNotice(kind: kind, someTagsFailed: someTagsFailed, target: nil) : self
    }
}

/// Same placement and look as `WriteErrorBanner`: a card at the top of the screen, dismissable, with the
/// **View** action on it when the notice has something to view.
struct PublishNoticeBanner: View {
    let notice: PublishNotice
    let view: () -> Void
    let dismiss: () -> Void

    var body: some View {
        HStack(spacing: Spacing.s3) {
            Image(.iconCheck)
                .resizable()
                .frame(width: 16, height: 16)
                .foregroundStyle(Color.baseBrand)
                .accessibilityHidden(true)
            Text(notice.message)
                .font(PubkyFont.caption)
                .foregroundStyle(Color.baseForeground)
                .fixedSize(horizontal: false, vertical: true)
            Spacer(minLength: 0)
            if notice.target != nil {
                Button("View", action: view)
                    .font(PubkyFont.buttonLabel)
                    .foregroundStyle(Color.baseBrand)
                    .buttonStyle(.plain)
                    .accessibilityIdentifier(AccessibilityID.publishNoticeView)
            }
            Button(action: dismiss) {
                Image(.iconX).resizable().frame(width: 16, height: 16).foregroundStyle(Color.baseMutedForeground)
            }
            .buttonStyle(.plain)
            .accessibilityLabel("Dismiss")
        }
        .padding(Spacing.s4)
        .background(Color.baseCard, in: RoundedRectangle(cornerRadius: 8))
        .overlay(RoundedRectangle(cornerRadius: 8).strokeBorder(Color.baseBorder, lineWidth: 1))
        .padding(.horizontal, Spacing.s4)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(AccessibilityID.publishNotice)
    }
}
