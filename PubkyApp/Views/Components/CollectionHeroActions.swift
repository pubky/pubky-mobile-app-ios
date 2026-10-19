import SwiftUI

/// The actions under a collection page's header (web `CollectionHero`). For somebody else's collection: Follow /
/// Unfollow. Following a collection is bookmarking it (the Followed Collections list is the bookmarks stream filtered
/// to collections), so the toggle is `BookmarkModel`'s, with the hero's copy.
struct CollectionHeroActions: View {
    let post: TimelinePost

    @Environment(BookmarkModel.self) private var bookmarks: BookmarkModel?
    @Environment(PublishNoticeCenter.self) private var notices: PublishNoticeCenter?

    var body: some View {
        if FeatureFlags.bookmarks, let bookmarks, post.details.author != bookmarks.pubky {
            followButton(bookmarks)
                .frame(maxWidth: .infinity, alignment: .leading)
        }
    }

    private func followButton(_ bookmarks: BookmarkModel) -> some View {
        let isFollowing = bookmarks.isBookmarked(post)
        return Button {
            Task {
                let outcome = await bookmarks.toggle(post, copy: .collection)
                report(outcome)
            }
        } label: {
            if isFollowing {
                Label { Text("Unfollow") } icon: { Image(.iconMinus).resizable() }
            } else {
                Label { Text("Follow") } icon: { Image(.iconPlus).resizable() }
            }
        }
        .buttonStyle(.pubky(.secondary, size: .small, fullWidth: false))
        .disabled(bookmarks.isPending(post))
        .accessibilityLabel(isFollowing ? "Unfollow" : "Follow")
        .accessibilityIdentifier(AccessibilityID.collectionFollow)
    }

    /// The web's toast, in the app's banner.
    private func report(_ outcome: BookmarkOutcome) {
        switch outcome {
        case .added(let message), .removed(let message): notices?.confirm(message)
        case .failed(let message): notices?.fail(message)
        case .ignored: break
        }
    }
}
