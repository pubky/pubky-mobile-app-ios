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
