import Foundation
import Testing
@testable import PubkyApp

struct TombstoneTests {
    @Test func onlyTheExactMarkerIsATombstone() {
        #expect(fixturePost("0035Q4D3H1SF0", content: "[DELETED]").isTombstone)
        #expect(!fixturePost("0035Q4D3H1SF0", content: "[deleted]").isTombstone, "the web compares exactly")
        #expect(!fixturePost("0035Q4D3H1SF0", content: " [DELETED]").isTombstone)
        #expect(!fixturePost("0035Q4D3H1SF0", content: "I said [DELETED] on purpose").isTombstone)
        #expect(!fixturePost("0035Q4D3H1SF0", content: "").isTombstone)
    }

    @Test func nexusFlagIsATombstoneAndTheOldMarkerStillIs() throws {
        let flagged = fixturePost("0035Q4D3H1SF0", content: "", deleted: true)
        #expect(flagged.details.deleted == true)
        #expect(flagged.isTombstone, "how Nexus sends a deleted post since 2026-12")
        #expect(fixturePost("0035Q4D3H1SF0", content: PostTombstone.content).isTombstone, "the older form, still in caches")
        #expect(fixturePost("0035Q4D3H1SF0", content: "Hello").details.deleted == nil, "a post without the field decodes")

        let cached = try JSONDecoder().decode(TimelinePost.self, from: JSONEncoder().encode(flagged))
        #expect(cached.isTombstone, "the flag survives the cache")
        #expect(!String(decoding: try JSONEncoder().encode(fixturePost("0035Q4D3H1SF0")), as: UTF8.self).contains("deleted"), "a live post is cached without it")
    }

    @Test func theComposersParentPreviewShowsAFlaggedPostAsDeleted() {
        #expect(ComposerParentContent(fixturePost("0035Q4D3H1SF0", content: "", deleted: true)).body == .deleted)
        #expect(ComposerParentContent(fixturePost("0035Q4D3H1SF0", content: PostTombstone.content)).body == .deleted)
    }

    @Test func replacingContentKeepsTheFlag() {
        let flagged = fixturePost("0035Q4D3H1SF0", content: "", deleted: true)
        #expect(flagged.post.replacingContent("edited").details.deleted == true)
        #expect(fixturePost("0035Q4D3H1SF0").post.replacingContent("edited").details.deleted == nil)
    }

    @Test func aTombstoneKeepsItsAuthorAndCountsSoRepliesStayReachable() {
        let post = fixturePost("0035Q4D3H1SF0", content: PostTombstone.content, replies: 2, tags: [("pubky", 1)])
        #expect(post.isTombstone)
        #expect(post.details.author == NexusFixtures.author)
        #expect(post.post.counts.replies == 2)
    }

    @Test func aRepostedOriginalIsATombstoneToo() {
        let original = fixturePost("0035Q2WK2N3QG", content: PostTombstone.content)
        let embedded = EmbeddedPost(post: original.post, author: nil, attachments: [])
        #expect(embedded.isTombstone)
        #expect(embedded.asTimelinePost.isTombstone)
    }

    @Test func summariesCanAskForThePlaceholder() {
        #expect(PostTombstone.placeholder(for: fixturePost("0035Q4D3H1SF0", content: PostTombstone.content)) == PostTombstone.message)
        #expect(PostTombstone.placeholder(for: fixturePost("0035Q4D3H1SF0", content: "Hello")) == nil)
    }

    @Test func theMessageIsTheWebsCopy() {
        #expect(PostTombstone.message == "This post has been deleted by its author.")
    }
}
