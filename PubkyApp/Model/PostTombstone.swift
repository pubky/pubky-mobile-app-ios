import Foundation

/// A deleted post that Nexus keeps because something still points at it (replies, reposts or tags): its
/// `content` is exactly `[DELETED]` (web `isPostDeleted`). Cards, the detail and previews show
/// `PostTombstone.message` instead of that text.
enum PostTombstone {
    static let content = "[DELETED]"
    /// The web's `PostUnavailable` copy for a deleted post.
    static let message = "This post has been deleted by its author."
}

extension NexusPostDetails {
    var isTombstone: Bool { content == PostTombstone.content }
}

extension TimelinePost {
    /// Nexus reports this post as deleted. A post the viewer just deleted is also shown as one until Nexus
    /// catches up: ask `DeletedPostsModel.isDeleted(_:)` for both.
    var isTombstone: Bool { details.isTombstone }
}

extension EmbeddedPost {
    var isTombstone: Bool { post.details.isTombstone }
}
