import Foundation
@testable import PubkyApp

/// A hydrated post as a loaded Nexus list would return it, for tests that only vary a few fields.
func fixturePost(
    _ id: String,
    author: String = NexusFixtures.author,
    content: String = "Hello",
    kind: String = "short",
    replies: Int = 0,
    reposts: Int = 0,
    tags: [(String, Int)] = [],
    replied: String? = nil,
    reposted: String? = nil,
    indexedAt: Int64 = 1_800_000_000_500,
    deleted: Bool = false
) -> TimelinePost {
    var object = NexusFixtures.postJSON(id: id, author: author, content: content, indexedAt: indexedAt, kind: kind, replies: replies, tags: tags, replied: replied, reposted: reposted, deleted: deleted)
    var counts = object["counts"] as? [String: Any] ?? [:]
    counts["reposts"] = reposts
    object["counts"] = counts
    let post = try! JSONDecoder().decode(NexusPost.self, from: NexusFixtures.data(object))
    return TimelinePost(post: post, author: nil, attachments: [])
}

/// `pubky://` URI of a post, as `relationships.replied` carries it.
func postURI(_ id: String, author: String = NexusFixtures.author) -> String {
    "pubky://\(author)/pub/pubky.app/posts/\(id)"
}
