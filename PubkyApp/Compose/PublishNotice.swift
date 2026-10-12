import SwiftUI

/// The short confirmation after a post, reply or repost was published, with the way to look at it: "Post published" /
/// "Reply published" / "Reposted" (the web's toast), or, when some tags did not land, the post's tag failure (the post
/// itself is out).
struct PublishNotice: Identifiable, Equatable {
    enum Kind: Equatable { case post, reply, repost }

    /// Distinguishes one notice from the next so the auto-dismiss timer restarts for each.
    let id = UUID()
    let kind: Kind
    let someTagsFailed: Bool
    /// What "View" opens: the new post, or the thread a reply belongs to.
    let target: AppRoute

    var message: String {
        if someTagsFailed { return "Posted, but some tags couldn't be added." }
        switch kind {
        case .post: return "Post published"
        case .reply: return "Reply published"
        case .repost: return "Reposted"
        }
    }

    /// The notice for a publish from `context`, viewed from `viewer`'s own homeserver.
    init(published: ComposerModel.Published, context: ComposeContext) {
        someTagsFailed = published.someTagsFailed
        if let parent = context.parent {
            kind = .reply
            target = .post(author: parent.details.author, id: parent.details.id)
        } else {
            kind = context.isRepost ? .repost : .post
            target = .post(author: published.post.details.author, id: published.post.details.id)
        }
    }

    /// A reply is already in front of the reader when the thread it joined is on top of the stack.
    func isVisible(onTopOf route: AppRoute?) -> Bool {
        kind == .reply && route == target
    }
}

/// Same placement and look as `WriteErrorBanner`: a card at the top of the screen, dismissable, with the
/// **View** action on it.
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
            Button("View", action: view)
                .font(PubkyFont.buttonLabel)
                .foregroundStyle(Color.baseBrand)
                .buttonStyle(.plain)
                .accessibilityIdentifier(AccessibilityID.publishNoticeView)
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
