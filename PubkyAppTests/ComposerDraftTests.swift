import Foundation
import Testing
@testable import PubkyApp

/// The composer keeping its draft for the next launch (iOS only: the web keeps none).
@MainActor
struct ComposerDraftTests {
    private let viewer = ComposerTestRig.viewer

    private func draft(_ context: ComposeContext = .post, text: String = "A saved thought", isArticle: Bool = false, title: String = "", tags: [String] = [], tagDraft: String = "") -> ComposerDraft {
        ComposerDraft(context: context, text: text, isArticle: isArticle, articleTitle: title, tags: tags, tagDraft: tagDraft)!
    }

    // MARK: Saving

    @Test func leavingTheForegroundSavesTextTitleTagsAndTheArticleFlag() throws {
        let suite = ComposerDraftSuite()
        defer { suite.remove() }
        let rig = ComposerTestRig(drafts: suite.store)
        rig.model.startArticle()
        rig.model.articleTitle = "A title"
        rig.type("The body #swift")
        rig.model.tagDraft = "art"
        rig.model.addTag()
        rig.model.tagDraft = "half"
        #expect(suite.store.read(pubky: viewer) == nil, "nothing is written per keystroke")

        rig.model.saveDraft()
        let saved = try #require(suite.store.read(pubky: viewer))
        #expect(saved.text == "The body #swift")
        #expect(saved.isArticle)
        #expect(saved.articleTitle == "A title")
        #expect(saved.tags == ["art"], "the explicit tags, not the hashtags the body derives")
        #expect(saved.tagDraft == "half")
        #expect(saved.context == .post)
    }

    @Test func aReplyAndARepostSaveTheirTarget() throws {
        let suite = ComposerDraftSuite()
        defer { suite.remove() }
        let parent = try ComposerTestRig.feedPost()
        let reply = ComposerTestRig(context: .reply(to: parent), drafts: suite.store)
        reply.type("I agree")
        reply.model.saveDraft()
        #expect(suite.store.read(pubky: viewer)?.context.parent == parent)

        let repost = ComposerTestRig(context: .repost(of: parent), drafts: suite.store)
        repost.type("look at this")
        repost.model.saveDraft()
        let saved = try #require(suite.store.read(pubky: viewer))
        #expect(saved.context.original == parent)
        #expect(saved.context.parent == nil)
    }

    @Test func aHalfTypedTagIsKept() throws {
        let suite = ComposerDraftSuite()
        defer { suite.remove() }
        let rig = ComposerTestRig(drafts: suite.store)
        rig.model.tagDraft = "halft"
        rig.model.saveDraft()
        let saved = try #require(suite.store.read(pubky: viewer))
        #expect(saved.tagDraft == "halft", "a draft with only the tag field filled is still worth keeping")
        #expect(saved.text.isEmpty)

        let restored = ComposerTestRig(drafts: suite.store, draft: saved)
        #expect(restored.model.tagDraft == "halft")
    }

    @Test func aPhotoOnlyComposerSavesNothing() async throws {
        let suite = ComposerDraftSuite()
        defer { suite.remove() }
        suite.store.write(draft(text: "an older draft"), pubky: viewer)
        let rig = ComposerTestRig(drafts: suite.store)
        try await rig.attachPhoto()
        #expect(rig.model.hasContent, "the model counts the photo")

        rig.model.saveDraft()
        #expect(suite.store.read(pubky: viewer) == nil, "and removes the older draft: nothing would reopen on an empty sheet")
    }

    @Test func anEmptyComposerSavesNothingAndForgetsAnOldDraft() {
        let suite = ComposerDraftSuite()
        defer { suite.remove() }
        let rig = ComposerTestRig(drafts: suite.store)
        rig.model.saveDraft()
        #expect(suite.store.read(pubky: viewer) == nil)

        suite.store.write(draft(), pubky: viewer)
        rig.type("   \n")
        rig.model.saveDraft()
        #expect(suite.store.read(pubky: viewer) == nil, "a blank composer clears what an earlier save left")
    }

    @Test func anEditIsNeverSaved() throws {
        let suite = ComposerDraftSuite()
        defer { suite.remove() }
        suite.store.write(draft(text: "a draft of a new post"), pubky: viewer)
        let rig = ComposerTestRig(context: .edit(try ComposerTestRig.ownPost()), drafts: suite.store)
        rig.type("Edited text")
        rig.model.saveDraft()
        #expect(suite.store.read(pubky: viewer)?.text == "a draft of a new post", "an edit neither writes nor clears the draft")
        rig.model.discardDraft()
        rig.model.discard()
        #expect(suite.store.read(pubky: viewer)?.text == "a draft of a new post", "nor does discarding or closing it")
    }

    @Test func withoutAStoreNothingHappens() {
        let rig = ComposerTestRig()
        rig.type("Text")
        rig.model.saveDraft()
        rig.model.discardDraft()
        rig.model.discard()
        #expect(rig.model.text == "Text")
    }

    @Test func photosAreNotKept() async throws {
        let suite = ComposerDraftSuite()
        defer { suite.remove() }
        let rig = ComposerTestRig(drafts: suite.store)
        rig.type("With a photo")
        let photo = try await rig.attachPhoto()
        rig.model.saveDraft()

        let defaults = try #require(UserDefaults(suiteName: suite.name))
        let data = try #require(defaults.data(forKey: AccountDefaults.composerDraftKey(viewer)))
        #expect(!String(decoding: data, as: UTF8.self).contains(photo.lastPathComponent), "the file's name is nowhere in what is saved")
        let saved = try #require(suite.store.read(pubky: viewer))
        let restored = ComposerTestRig(drafts: suite.store, draft: saved)
        #expect(restored.model.attachments.isEmpty)
        #expect(restored.model.text == "With a photo")
    }

    // MARK: Restoring

    @Test func aRestoredDraftFillsTheComposer() {
        let rig = ComposerTestRig(draft: draft(text: "Hello #Swift", tags: ["art"], tagDraft: "mu"))
        #expect(rig.model.text == "Hello #Swift")
        #expect(rig.model.selection == NSRange(location: 12, length: 0), "the caret at the end")
        #expect(rig.model.characterCount == 12, "the counter follows")
        #expect(rig.model.explicitTags == ["art"])
        #expect(rig.model.derivedTags == ["swift"], "the hashtag chips follow")
        #expect(rig.model.tagDraft == "mu")
        #expect(rig.model.canPublish)
        #expect(!rig.model.isArticle)

        let article = ComposerTestRig(draft: draft(text: "Body #swift", isArticle: true, title: "Title"))
        #expect(article.model.isArticle)
        #expect(article.model.articleTitle == "Title")
        #expect(article.model.text == "Body #swift")
        #expect(article.model.derivedTags == ["swift"], "from the body, as in an article")
        #expect(article.model.canPublish)
        #expect(article.model.screenTitle == "New Article")
    }

    @Test func aRestoredArticleDraftOnlyBecomesAnArticleForANewPost() throws {
        let parent = try ComposerTestRig.feedPost()
        let odd = draft(.reply(to: parent), text: "Body", isArticle: true, title: "Title")
        let reply = ComposerTestRig(context: .reply(to: parent), draft: odd)
        #expect(!reply.model.isArticle, "a reply is never an article")
        #expect(reply.model.text == "Body")

        let post = ComposerTestRig(context: .post, draft: draft(text: "Body", isArticle: true, title: "Title"))
        #expect(post.model.isArticle)
    }

    @Test func aDraftIsIgnoredByAnEdit() throws {
        let rig = ComposerTestRig(context: .edit(try ComposerTestRig.ownPost(content: "The post's text")), draft: draft(text: "A stale draft"))
        #expect(rig.model.text == "The post's text")
    }

    // MARK: Forgetting

    @Test func publishingForgetsTheDraft() async {
        let suite = ComposerDraftSuite()
        defer { suite.remove() }
        let rig = ComposerTestRig(drafts: suite.store)
        rig.type("Going out")
        rig.model.saveDraft()
        #expect(suite.store.read(pubky: viewer) != nil)

        await rig.model.publish()
        #expect(rig.model.phase == .published)
        #expect(suite.store.read(pubky: viewer) == nil, "the homeserver accepted it")
        rig.model.saveDraft()
        #expect(suite.store.read(pubky: viewer) == nil, "and leaving the foreground after it does not save it again")
        rig.model.discard()
        #expect(suite.store.read(pubky: viewer) == nil)
    }

    @Test func publishingWithAPhotoForgetsTheDraft() async throws {
        let suite = ComposerDraftSuite()
        defer { suite.remove() }
        let rig = ComposerTestRig(drafts: suite.store)
        rig.type("Going out with a photo")
        try await rig.attachPhoto()
        rig.model.saveDraft()
        #expect(suite.store.read(pubky: viewer) != nil)

        await rig.model.publish()
        #expect(rig.model.phase == .published)
        #expect(rig.transport.putCalls.count == 1, "the photo path: the v1 file was uploaded with the post")
        #expect(suite.store.read(pubky: viewer) == nil, "the homeserver accepted it")
    }

    @Test func theDraftIsGoneBeforeTheTagsAreWritten() async {
        let suite = ComposerDraftSuite()
        defer { suite.remove() }
        let rig = ComposerTestRig(drafts: suite.store)
        rig.type("Going out")
        rig.model.tagDraft = "art"
        rig.model.addTag()
        rig.model.saveDraft()
        #expect(suite.store.read(pubky: viewer) != nil)

        // The post's PUT goes through; the tag's is held, as if the app were killed there.
        rig.sdk.holdWrites()
        guard let task = rig.model.startPublish() else {
            Issue.record("the publish did not start")
            return
        }
        await rig.sdk.waitUntilWritesHeld(1)
        rig.sdk.releaseNextWrite()
        await rig.sdk.waitUntilWritesHeld(1)
        #expect(rig.tagCalls.count == 1, "the tag is in flight")
        #expect(rig.postCalls.count == 1)
        #expect(suite.store.read(pubky: viewer) == nil, "the post is accepted: a kill now must not bring the draft back")
        rig.model.saveDraft()
        #expect(suite.store.read(pubky: viewer) == nil, "nor does leaving the foreground while the tag is written")

        rig.sdk.releaseWrites()
        await task.value
        #expect(rig.model.phase == .published)
    }

    @Test func aFailedPublishKeepsTheDraft() async {
        let suite = ComposerDraftSuite()
        defer { suite.remove() }
        let rig = ComposerTestRig(drafts: suite.store)
        rig.sdk.setWriteFailure(ComposerTestRig.ffiError("503"))
        rig.type("Not out yet")
        rig.model.saveDraft()
        await rig.model.publish()
        guard case .failed = rig.model.phase else {
            Issue.record("expected the publish to fail, got \(rig.model.phase)")
            return
        }
        #expect(suite.store.read(pubky: viewer)?.text == "Not out yet")
    }

    @Test func discardingForgetsTheDraft() {
        let suite = ComposerDraftSuite()
        defer { suite.remove() }
        let rig = ComposerTestRig(drafts: suite.store)
        rig.type("Throw this away")
        rig.model.saveDraft()
        #expect(suite.store.read(pubky: viewer) != nil)

        rig.model.discardDraft()
        #expect(suite.store.read(pubky: viewer) == nil)
        rig.model.discard()
        #expect(suite.store.read(pubky: viewer) == nil, "closing the sheet after Discard does not bring it back")
    }

    @Test func closingAnEmptyComposerForgetsTheDraft() {
        let suite = ComposerDraftSuite()
        defer { suite.remove() }
        suite.store.write(draft(text: "left by an earlier save"), pubky: viewer)
        let rig = ComposerTestRig(drafts: suite.store)
        rig.model.discard()
        #expect(suite.store.read(pubky: viewer) == nil, "an emptied or swiped-away composer leaves no stale draft")
    }

    @Test func aComposerClosedWithContentKeepsItsDraft() {
        let suite = ComposerDraftSuite()
        defer { suite.remove() }
        let rig = ComposerTestRig(drafts: suite.store)
        rig.type("Still here")
        rig.model.saveDraft()
        rig.model.discard()
        #expect(suite.store.read(pubky: viewer)?.text == "Still here", "the session ended under an open composer: sign-out's sweep is what removes it")
    }
}
