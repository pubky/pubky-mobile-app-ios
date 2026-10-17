import Foundation
import Testing
@testable import PubkyApp

private let viewer = SDKFixtures.pubky
private let other = NexusFixtures.author
private let webURL = AppConfiguration.production.webURL

private func actions(_ post: TimelinePost, viewer: String? = viewer, isDeleted: Bool = false) -> PostMenuActions {
    PostMenuActions(post: post, viewer: viewer, isDeleted: isDeleted, webURL: webURL)
}

struct PostMenuActionsTests {
    @Test func theLinkIsTheWebPostURLInAppLinkResolverParses() throws {
        let menu = actions(fixturePost("0035Q4D3H1SF0"))
        #expect(menu.link == "https://pubky.app/post/\(other)/0035Q4D3H1SF0")

        let url = try #require(URL(string: menu.link))
        #expect(InAppLinkResolver.production.resolve(url) == .post(author: other, id: "0035Q4D3H1SF0"), "pasting it back into a post opens the post in the app")
    }

    @Test func aRegularPostOffersItsTextAndOnlyTheAuthorMayDelete() {
        let mine = fixturePost("0035Q4D3H1SF1", author: viewer, content: "My words")
        #expect(actions(mine).text == "My words")
        #expect(actions(mine).canDelete)

        let theirs = fixturePost("0035Q4D3H1SF2", content: "Their words")
        #expect(actions(theirs).text == "Their words")
        #expect(!actions(theirs).canDelete, "somebody else's post is never deletable")
        #expect(!actions(mine, viewer: nil).canDelete, "no viewer, no delete")
    }

    @Test func articlesAndCollectionsKeepTheirEnvelopeOffThePasteboard() {
        let article = fixturePost("0035Q0ART1CLE", author: viewer, content: NexusFixtures.articleContent, kind: "long")
        #expect(actions(article).text == nil, "the content is JSON")
        #expect(actions(article).canDelete, "an article is a post like any other")

        let collection = fixturePost("0035Q0C0LLECT", author: viewer, content: NexusFixtures.collectionContent, kind: "collection")
        #expect(actions(collection).text == nil)
        #expect(!actions(collection).canDelete, "deleting a collection also deletes its cover on the web, which iOS does not do yet")

        // Web: only content that parses as an article is hidden; a `long` post with plain text copies.
        #expect(actions(fixturePost("0035Q0ART1CL2", content: "just text", kind: "long")).text == "just text")
    }

    @Test func aPostWithoutTextHasNothingToCopy() {
        #expect(actions(fixturePost("0035Q0REP0ST0", author: viewer, content: "", reposted: postURI("0035Q2WK2N3QG"))).text == nil)
        #expect(actions(fixturePost("0035Q0REP0ST1", content: "  \n ")).text == nil)
    }

    @Test func aDeletedPostOffersNothing() {
        let mine = fixturePost("0035Q4D3H1SF1", author: viewer, content: "[DELETED]")
        #expect(actions(mine, isDeleted: true).text == nil)
        #expect(!actions(mine, isDeleted: true).canDelete)
    }
}

/// What a card's tags, reply and repost act on (web `getDisplayedPostId`, `PostMain`).
struct PostActionTargetTests {
    private let original = fixturePost("0035Q2WK2N3QG", content: "The original", replies: 2, reposts: 3, tags: [("pubky", 4)])

    private func repost(by author: String, content: String = "", replied: String? = nil, original: TimelinePost?) -> TimelinePost {
        var post = fixturePost("0035QREP0ST00", author: author, content: content, replied: replied, reposted: postURI("0035Q2WK2N3QG"))
        post.original = original.map { EmbeddedPost($0) }
        return post
    }

    @Test func theViewersOwnPlainRepostActsOnTheOriginal() throws {
        let target = try #require(repost(by: viewer, original: original).actionTarget(viewer: viewer))
        #expect(target.id == original.id)
        #expect(target.post.counts.reposts == 3 && target.post.counts.replies == 2 && target.post.tags.map(\.label) == ["pubky"], "its counts and tags too")
    }

    @Test func anotherUsersPlainRepostKeepsItsOwnActions() {
        let theirs = repost(by: other, original: original)
        #expect(theirs.actionTarget(viewer: viewer)?.id == theirs.id, "the web redirects only the viewer's own")
    }

    @Test func aQuoteOrAReplyKeepsItsOwnActions() {
        let quote = repost(by: viewer, content: "Look at this", original: original)
        #expect(quote.actionTarget(viewer: viewer)?.id == quote.id)
        let reply = repost(by: viewer, replied: postURI("0035Q4D3H1SF0"), original: original)
        #expect(reply.actionTarget(viewer: viewer)?.id == reply.id, "a reply keeps its own thread")
    }

    @Test func theViewersOwnRepostOfATombstonedOrMissingOriginalHasNoActions() {
        let tombstone = fixturePost("0035Q2WK2N3QG", content: PostTombstone.content)
        #expect(repost(by: viewer, original: tombstone).actionTarget(viewer: viewer) == nil, "the web shows only \"deleted\" there")
        #expect(repost(by: viewer, original: original).actionTarget(viewer: viewer) { _ in true } == nil, "deleted by the viewer this session")
        #expect(repost(by: viewer, original: nil).actionTarget(viewer: viewer) == nil, "the web shows only \"not found\"")

        let theirs = repost(by: other, original: tombstone)
        #expect(theirs.actionTarget(viewer: viewer)?.id == theirs.id, "another user's repost of it keeps its own actions, as on the web")
    }

    @Test func theViewersOwnRepostOfACollectionHasNoActions() {
        let collection = fixturePost("0035Q2WK2N3QG", content: NexusFixtures.collectionContent, kind: "collection")
        #expect(repost(by: viewer, original: collection).actionTarget(viewer: viewer) == nil, "the web's collection share: the collection's own card and tags, no actions")

        let theirs = repost(by: other, original: collection)
        #expect(theirs.actionTarget(viewer: viewer)?.id == theirs.id, "another user's share of it keeps its own actions, as on the web")
    }

    @Test func noViewerNoRedirect() {
        let mine = repost(by: viewer, original: original)
        #expect(mine.actionTarget(viewer: nil)?.id == mine.id)
    }

    @Test func theCardOpensWhatItsActionsActOn() {
        let mine = repost(by: viewer, original: original)
        #expect(PostCardView.link(opening: mine, actionTarget: mine.actionTarget(viewer: viewer)) == .post(author: other, id: original.details.id), "the viewer's own plain repost opens its original, as on the web")

        let theirs = repost(by: other, original: original)
        #expect(PostCardView.link(opening: theirs, actionTarget: theirs.actionTarget(viewer: viewer)) == .post(author: other, id: theirs.details.id))
        let quote = repost(by: viewer, content: "Look at this", original: original)
        #expect(PostCardView.link(opening: quote, actionTarget: quote.actionTarget(viewer: viewer)) == .post(author: viewer, id: quote.details.id))

        let orphan = repost(by: viewer, original: nil)
        #expect(PostCardView.link(opening: orphan, actionTarget: orphan.actionTarget(viewer: viewer)) == .post(author: viewer, id: orphan.details.id), "no original to open: the repost opens")
    }
}
