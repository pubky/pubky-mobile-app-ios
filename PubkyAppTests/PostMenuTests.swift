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

    @Test func onlySomebodyElsesLivePostCanBeReported() {
        let theirs = fixturePost("0035Q4D3H1SF2", content: "Their words")
        #expect(actions(theirs).canReport)
        #expect(!actions(fixturePost("0035Q4D3H1SF1", author: viewer, content: "My words")).canReport, "your own post is never reported")
        #expect(!actions(theirs, viewer: nil).canReport, "no viewer, no report")
        #expect(!actions(theirs, isDeleted: true).canReport, "a deleted post has nothing to report")

        // The rule ignores the kind, as the web's hook does; where the item appears is the UI tests'. No collection card
        // draws the menu.
        #expect(actions(fixturePost("0035Q0ART1CLE", content: NexusFixtures.articleContent, kind: "long")).canReport)
        #expect(actions(fixturePost("0035Q0C0LLECT", content: NexusFixtures.collectionContent, kind: "collection")).canReport)
    }
}

/// What a card's tags, reply and repost act on (web `getDisplayedPostId`, `PostMain`).
struct PostActionTargetTests {
    private let original = fixturePost("0035Q2WK2N3QG", content: "The original", replies: 2, reposts: 3, tags: [("pubky", 4)])

    private func repost(by author: String, content: String = "", replied: String? = nil, original: TimelinePost?, deleted: Bool = false) -> TimelinePost {
        var post = fixturePost("0035QREP0ST00", author: author, content: content, replied: replied, reposted: postURI("0035Q2WK2N3QG"), deleted: deleted)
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
        #expect(repost(by: viewer, original: original).actionTarget(viewer: viewer) { $0.id == original.id } == nil, "deleted by the viewer this session")
        #expect(repost(by: viewer, original: nil).actionTarget(viewer: viewer) == nil, "the web shows only \"not found\"")

        let theirs = repost(by: other, original: tombstone)
        #expect(theirs.actionTarget(viewer: viewer)?.id == theirs.id, "another user's repost of it keeps its own actions, as on the web")
    }

    @Test func theViewersOwnDeletedPlainRepostOpensItself() {
        let flagged = repost(by: viewer, original: original, deleted: true)
        #expect(flagged.actionTarget(viewer: viewer)?.id == flagged.id, "Nexus's flag: the placeholder, opening the repost itself")
        let marked = repost(by: viewer, content: PostTombstone.content, original: original)
        #expect(marked.actionTarget(viewer: viewer)?.id == marked.id, "the old [DELETED] marker")
        let mine = repost(by: viewer, original: original)
        #expect(mine.actionTarget(viewer: viewer) { $0.id == mine.id }?.id == mine.id, "deleted this session")
        #expect(PostCardView.link(opening: flagged, actionTarget: flagged.actionTarget(viewer: viewer)) == .post(author: viewer, id: flagged.details.id))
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

/// Who can edit what (web `usePostMenuActions`: Edit post for every own post, collections to their own editor).
@MainActor
struct PostMenuEditTests {
    private func locked(_ post: TimelinePost) -> TimelinePost {
        let d = post.details
        let details = NexusPostDetails(id: d.id, content: d.content, indexedAt: d.indexedAt, author: d.author, kind: d.kind, uri: d.uri, attachments: d.attachments, lock: "pubky://\(other)/pub/locks/abc")
        return TimelinePost(post: NexusPost(details: details, counts: post.post.counts, tags: post.post.tags, relationships: post.post.relationships, bookmark: post.post.bookmark), author: post.author, attachments: post.attachments, original: post.original)
    }

    @Test func onlyTheViewersOwnPostsOfAKnownKindCanBeEdited() {
        let kinds = ["short", "link", "video", "image", "file", "long"]
        for kind in kinds {
            #expect(actions(fixturePost("0035Q4D3H1SF1", author: viewer, content: "Mine", kind: kind)).canEdit, "an own \(kind) post")
        }
        let reply = fixturePost("0035Q4D3H1SF2", author: viewer, content: "My reply", replied: postURI("0035Q4D3H1SF0"))
        #expect(actions(reply).canEdit, "a reply")

        #expect(!actions(fixturePost("0035Q4D3H1SF3", content: "Theirs")).canEdit, "somebody else's post")
        #expect(!actions(fixturePost("0035Q4D3H1SF1", author: viewer, content: "Mine"), viewer: nil).canEdit, "no viewer, no edit")
        #expect(!actions(fixturePost("0035Q4D3H1SF1", author: viewer, content: "Mine"), viewer: other).canEdit, "another viewer")
    }

    @Test func collectionsLockedPostsAndTombstonesCannotBeEdited() async {
        let collection = fixturePost("0035Q0C0LLECT", author: viewer, content: NexusFixtures.collectionContent, kind: "collection")
        #expect(!actions(collection).canEdit, "a collection has its own editor on the web")

        let lockPost = locked(fixturePost("0035Q4D3H1SF1", author: viewer, content: "Locked"))
        #expect(!actions(lockPost).canEdit, "an edit would drop its lock link")

        let mine = fixturePost("0035Q4D3H1SF1", author: viewer, content: "[DELETED]")
        #expect(!actions(mine, isDeleted: true).canEdit, "a deleted post")
        #expect(!actions(mine, isDeleted: mine.isTombstone).canEdit, "a tombstone Nexus reports")

        // A tombstone that an edit recorded earlier would otherwise cover: the overlay never replaces it.
        let rig = EditedRig()
        let live = fixturePost("0035Q4D3H1SF1", author: viewer, content: "Live", indexedAt: 1_000)
        await rig.edits.record(rig.edit("0035Q4D3H1SF1", content: "Edited"), editing: live)
        let deleted = fixturePost("0035Q4D3H1SF1", author: viewer, content: PostTombstone.content, indexedAt: 1_000)
        let shown = rig.edits.shown(deleted)
        #expect(shown.isTombstone, "the tombstone wins over the edit")
        #expect(!actions(shown, isDeleted: shown.isTombstone).canEdit)
    }

    @Test func aRepostCanBeEditedOnlyWithItsOriginal() {
        let original = fixturePost("0035Q2WK2N3QG", content: "The original")
        var quote = fixturePost("0035Q4D3H1SF1", author: viewer, content: "My quote", reposted: postURI("0035Q2WK2N3QG"))
        #expect(!actions(quote).canEdit, "the web would silently drop the embed")
        quote.original = EmbeddedPost(original)
        #expect(actions(quote).canEdit)

        var plain = fixturePost("0035Q4D3H1SF2", author: viewer, content: "", reposted: postURI("0035Q2WK2N3QG"))
        #expect(!actions(plain).canEdit)
        plain.original = EmbeddedPost(original)
        #expect(actions(plain).canEdit, "a plain repost becomes a quote by editing")
    }

    @Test func editingOffHidesEdit() {
        let mine = fixturePost("0035Q4D3H1SF1", author: viewer, content: "Mine")
        #expect(PostMenuActions(post: mine, viewer: viewer, editingEnabled: true, webURL: webURL).canEdit)
        let off = PostMenuActions(post: mine, viewer: viewer, editingEnabled: false, webURL: webURL)
        #expect(!off.canEdit)
        #expect(off.canDelete, "deleting does not depend on the flag")
    }
}

@MainActor
private struct EditedRig {
    let edits: EditedPostsModel

    init() {
        let repository = NexusRepository(client: NexusClient(http: FakeHTTPClient(NexusFixtures.responder())), endpoints: NexusEndpoints(configuration: .production), cache: .inMemoryOnly())
        edits = EditedPostsModel(viewer: viewer, repository: repository, now: { Date(timeIntervalSince1970: 2) })
    }

    func edit(_ id: String, content: String) -> PreparedPost {
        PreparedPost(id: id, path: "/pub/pubky.app/posts/\(id)", url: "pubky://\(viewer)/pub/pubky.app/posts/\(id)", json: "{}", content: content, kind: .short, parentURI: nil, parentCompositeID: nil, tagLabels: [], authorPubky: viewer)
    }
}
