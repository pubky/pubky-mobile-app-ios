import SwiftUI

/// The actions under a collection page's header (web `CollectionHero`). For somebody else's collection: Follow /
/// Unfollow. Following a collection is bookmarking it (the Followed Collections list is the bookmarks stream filtered
/// to collections), so the toggle is `BookmarkModel`'s, with the hero's copy. For the viewer's own: Delete.
struct CollectionHeroActions: View {
    let post: TimelinePost
    /// The posts the page lists, for the counts a delete takes off (`LocalCollectionsModel.delete(_:items:)`).
    var items: [TimelinePost] = []

    @Environment(BookmarkModel.self) private var bookmarks: BookmarkModel?
    @Environment(LocalCollectionsModel.self) private var localCollections: LocalCollectionsModel?
    @Environment(DeletedPostsModel.self) private var deletedPosts: DeletedPostsModel?
    @Environment(PublishNoticeCenter.self) private var notices: PublishNoticeCenter?
    @State private var confirmsDelete = false

    private var isOwn: Bool {
        guard let viewer = localCollections?.viewer ?? bookmarks?.pubky else { return false }
        return post.details.author == viewer
    }

    var body: some View {
        Group {
            if isOwn {
                if FeatureFlags.collectionWrites, let localCollections {
                    deleteButton(localCollections)
                }
            } else if FeatureFlags.bookmarks, let bookmarks {
                followButton(bookmarks)
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }

    // MARK: Follow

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

    // MARK: Delete

    /// "Delete": asks first (web `DialogConfirmDelete`), then deletes. The page leaves and the announcement is the existing
    /// delete effects' (`MainView`); a refusal shows in the existing write-error banner.
    private func deleteButton(_ localCollections: LocalCollectionsModel) -> some View {
        Button {
            confirmsDelete = true
        } label: {
            Label { Text("Delete") } icon: { Image(.iconTrash2).resizable() }
        }
        .buttonStyle(.pubky(.secondary, size: .small, fullWidth: false))
        .disabled(deletedPosts?.isPending(post.id) == true)
        .accessibilityIdentifier(AccessibilityID.collectionDelete)
        .confirmationDialog("Delete collection?", isPresented: $confirmsDelete, titleVisibility: .visible) {
            Button("Delete", role: .destructive) {
                Task { await localCollections.delete(post, items: items) }
            }
            .accessibilityIdentifier(AccessibilityID.collectionDeleteConfirm)
            // iOS 26 shows this dialog as a popover, which leaves out cancel-role buttons (as in the post menu's delete
            // dialog): a plain button keeps "Cancel" on screen there, the role keeps it apart before.
            if #available(iOS 26, *) {
                Button("Cancel") {}
            } else {
                Button("Cancel", role: .cancel) {}
            }
        } message: {
            Text("Are you sure you want to delete '\(title(localCollections))'? People following this collection will no longer have access to it. Posts inside the collection will not be deleted.")
        }
    }

    /// The collection's name as shown, else its author (web `title || authorPubky`).
    private func title(_ localCollections: LocalCollectionsModel) -> String {
        let name = CollectionContent.parse(localCollections.content(of: post))?.name.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        return name.isEmpty ? post.details.author : name
    }
}
