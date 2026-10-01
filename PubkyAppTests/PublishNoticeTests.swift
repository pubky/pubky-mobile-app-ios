import Foundation
import Testing
@testable import PubkyApp

private let viewer = SDKFixtures.pubky
private let parentAuthor = NexusFixtures.author
private let parentID = "0035Q4D3H1SF0"

private func timelinePost(id: String, author: String) throws -> TimelinePost {
    let object = NexusFixtures.postJSON(id: id, author: author, content: "content", indexedAt: 1_789_530_927_344)
    return TimelinePost(post: try JSONDecoder().decode(NexusPost.self, from: NexusFixtures.data(object)), author: nil, attachments: [])
}

/// What a publish hands back, without going through a composer.
private func published(id: String, tagsFailed: [String] = []) throws -> ComposerModel.Published {
    ComposerModel.Published(post: try timelinePost(id: id, author: viewer), tags: TagWriteOutcome(written: [], failed: tagsFailed))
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

    @Test func aRepostSaysRepostedAndViewOpensTheRepost() throws {
        let context = ComposeContext.repost(of: try timelinePost(id: parentID, author: parentAuthor))
        let notice = PublishNotice(published: try published(id: "0035Q4D3H1SF1"), context: context)
        #expect(notice.message == "Reposted")
        #expect(notice.target == .post(author: viewer, id: "0035Q4D3H1SF1"))
        #expect(!notice.isVisible(onTopOf: .post(author: parentAuthor, id: parentID)), "the original's thread does not show the repost")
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
}
