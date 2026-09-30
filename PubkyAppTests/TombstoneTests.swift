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
