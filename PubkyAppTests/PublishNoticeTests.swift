import Foundation
import Testing
@testable import PubkyApp

private let viewer = SDKFixtures.pubky
private let parentAuthor = NexusFixtures.author
private let parentID = "0035Q4D3H1SF0"

private func timelinePost(id: String, author: String, content: String = "content", reposted: String? = nil) throws -> TimelinePost {
    let object = NexusFixtures.postJSON(id: id, author: author, content: content, indexedAt: 1_789_530_927_344, reposted: reposted)
    return TimelinePost(post: try JSONDecoder().decode(NexusPost.self, from: NexusFixtures.data(object)), author: nil, attachments: [])
}

/// What a publish hands back, without going through a composer.
private func published(id: String, content: String = "content", reposted: String? = nil, tagsFailed: [String] = []) throws -> ComposerModel.Published {
    ComposerModel.Published(post: try timelinePost(id: id, author: viewer, content: content, reposted: reposted), tags: TagWriteOutcome(written: [], failed: tagsFailed))
}

struct PublishNoticeTests {
    @Test func aPostSaysPublishedAndViewOpensIt() throws {
        let notice = PublishNotice(published: try published(id: "0035Q4D3H1SF1"), context: .post)
        #expect(notice.message == "Post published")
        #expect(notice.target == .post(author: viewer, id: "0035Q4D3H1SF1"))
        #expect(!notice.isVisible(onTopOf: nil), "a root post is never already on screen")
    }

    @Test func aReplySaysPublishedAndViewOpensTheParentThread() throws {
        let context = ComposeContext.reply(to: try timelinePost(id: parentID, author: parentAuthor))
        let notice = PublishNotice(published: try published(id: "0035Q4D3H1SF1"), context: context)
        #expect(notice.message == "Reply published")
        #expect(notice.target == .post(author: parentAuthor, id: parentID))
        #expect(notice.isVisible(onTopOf: .post(author: parentAuthor, id: parentID)), "the thread is on top: the reply is right there")
        #expect(!notice.isVisible(onTopOf: nil))
        #expect(!notice.isVisible(onTopOf: .profile))
        #expect(!notice.isVisible(onTopOf: .post(author: parentAuthor, id: "0035Q4D3H1SF9")), "another post's thread")
    }

    @Test func aPlainRepostSaysRepostedAndViewOpensTheOriginal() throws {
        let context = ComposeContext.repost(of: try timelinePost(id: parentID, author: parentAuthor))
        let repost = try published(id: "0035Q4D3H1SF1", content: "", reposted: postURI(parentID, author: parentAuthor))
        let notice = PublishNotice(published: repost, context: context)
        #expect(notice.message == "Reposted")
        #expect(notice.target == .post(author: parentAuthor, id: parentID), "like the repost's card, which shows the original")
        #expect(!notice.isVisible(onTopOf: .post(author: parentAuthor, id: parentID)), "only a reply's banner gives way to its thread")
    }

    @Test func aNoticeOverItsOwnTargetHasNothingToView() throws {
        let original = try timelinePost(id: parentID, author: parentAuthor)
        let repost = try published(id: "0035Q4D3H1SF1", content: "", reposted: postURI(parentID, author: parentAuthor))
        let notice = PublishNotice(published: repost, context: .repost(of: original))
        let overTheOriginal = try #require(notice.shown(onTopOf: .post(author: parentAuthor, id: parentID)))
        #expect(overTheOriginal.message == "Reposted")
        #expect(overTheOriginal.target == nil, "reposted from the original's own thread: View would open what is already on top")
        #expect(notice.shown(onTopOf: nil)?.target == .post(author: parentAuthor, id: parentID))

        let reply = PublishNotice(published: try published(id: "0035Q4D3H1SF2"), context: .reply(to: original))
        #expect(reply.shown(onTopOf: .post(author: parentAuthor, id: parentID)) == nil, "the reply is right there")
        let tagsFailed = PublishNotice(published: try published(id: "0035Q4D3H1SF3", tagsFailed: ["pubky"]), context: .reply(to: original))
        let overTheThread = try #require(tagsFailed.shown(onTopOf: .post(author: parentAuthor, id: parentID)))
        #expect(overTheThread.target == nil, "the failed tags still need saying, over the thread the reply joined")
    }

    @Test func aQuoteSaysRepostedAndViewOpensTheQuote() throws {
        let context = ComposeContext.repost(of: try timelinePost(id: parentID, author: parentAuthor))
        let quote = try published(id: "0035Q4D3H1SF1", content: "Look at this", reposted: postURI(parentID, author: parentAuthor))
        let notice = PublishNotice(published: quote, context: context)
        #expect(notice.message == "Reposted")
        #expect(notice.target == .post(author: viewer, id: "0035Q4D3H1SF1"), "a quote is a post of its own")
        #expect(!notice.isVisible(onTopOf: .post(author: parentAuthor, id: parentID)), "the original's thread does not show the quote")
    }

    @Test func failedTagsChangeTheMessageForBothKinds() throws {
        let result = try published(id: "0035Q4D3H1SF1", tagsFailed: ["pubky"])
        #expect(result.someTagsFailed)
        #expect(PublishNotice(published: result, context: .post).message == "Posted, but some tags couldn't be added.")
        let reply = ComposeContext.reply(to: try timelinePost(id: parentID, author: parentAuthor))
        #expect(PublishNotice(published: result, context: reply).message == "Posted, but some tags couldn't be added.")
    }

    @Test func eachNoticeIsItsOwn() throws {
        let result = try published(id: "0035Q4D3H1SF1")
        #expect(PublishNotice(published: result, context: .post) != PublishNotice(published: result, context: .post), "a new id restarts the dismiss timer")
    }

    // MARK: Edit profile saves

    @Test func aSavedProfileSaysSoWithNothingToView() {
        let notice = PublishNotice.profileUpdated()
        #expect(notice.message == "Profile updated")
        #expect(notice.target == nil, "no View: the save opens the profile itself")
        #expect(!notice.isVisible(onTopOf: .profile))
        #expect(notice != PublishNotice.profileUpdated(), "a new id restarts the dismiss timer")
    }

    @MainActor
    @Test func aFailedSaveShowsItsMessageUntilASaveWorks() throws {
        let center = PublishNoticeCenter()
        center.profileSaved(.failed(message: "Could not update profile"))
        let first = try #require(center.profileError)
        #expect(first.message == "Could not update profile")
        #expect(center.notice == nil)

        center.profileSaved(.failed(message: "Could not update profile"))
        let second = try #require(center.profileError)
        #expect(second != first, "the same message again restarts the dismiss timer")
        center.dismiss(first)
        #expect(center.profileError == second, "the older error's timer leaves the newer one")

        center.profileSaved(.saved)
        #expect(center.profileError == nil, "the retry worked: the error no longer holds")
        #expect(center.notice?.message == "Profile updated")
        #expect(center.notice?.target == nil)
    }

    @Test func anEditSaysPostUpdatedWithNothingToView() throws {
        let edited = try timelinePost(id: "0035Q4D3H1SF1", author: viewer, content: "new text")
        let notice = PublishNotice(published: ComposerModel.Published(post: edited, tags: TagWriteOutcome()), context: .edit(edited))
        #expect(notice.message == "Post updated")
        #expect(notice.target == nil, "the web's toast has no action")
        #expect(!notice.isVisible(onTopOf: .post(author: viewer, id: "0035Q4D3H1SF1")))
        #expect(notice.shown(onTopOf: .post(author: viewer, id: "0035Q4D3H1SF1"))?.message == "Post updated")
        let overNothing = notice.shown(onTopOf: nil)
        #expect(overNothing?.message == "Post updated")
        #expect(overNothing?.target == nil)
    }

    // MARK: Plain messages

    @MainActor
    @Test func aTextNoticeSaysItsMessageAndHasNothingToView() {
        let notice = PublishNotice.text("Post saved to bookmarks")
        #expect(notice.message == "Post saved to bookmarks")
        #expect(notice.target == nil, "no View: the message is all there is")
        #expect(!notice.isVisible(onTopOf: .profile))
        #expect(notice != PublishNotice.text("Post saved to bookmarks"), "a new id restarts the dismiss timer")

        let center = PublishNoticeCenter()
        center.confirm("Feed created")
        #expect(center.notice?.message == "Feed created")
        #expect(center.notice?.target == nil)
        center.fail("Could not create feed. Try again.")
        #expect(center.profileError?.message == "Could not create feed. Try again.", "a failure goes to the message-only error banner")
        #expect(center.notice?.message == "Feed created", "and leaves the confirmation as it was")
    }
}
