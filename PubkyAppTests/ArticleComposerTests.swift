import Foundation
import Testing
@testable import PubkyApp

/// The composer's article mode (web `isArticle` in `usePostInput` and `usePost`).
@MainActor
struct ArticleComposerTests {
    private func fields(_ json: String) throws -> [String: Any] { try ComposerTestRig.fields(json) }

    // MARK: Entering article mode

    @Test func onlyANewPostBecomesAnArticle() throws {
        let post = ComposerTestRig()
        #expect(post.model.canStartArticle)
        post.model.startArticle()
        #expect(post.model.isArticle)
        #expect(!post.model.canStartArticle, "once: there is no way back to a post")

        let reply = ComposerTestRig(context: .reply(to: try ComposerTestRig.feedPost()))
        #expect(!reply.model.canStartArticle)
        reply.model.startArticle()
        #expect(!reply.model.isArticle)

        let repost = ComposerTestRig(context: .repost(of: try ComposerTestRig.feedPost()))
        #expect(!repost.model.canStartArticle)
        repost.model.startArticle()
        #expect(!repost.model.isArticle)
    }

    @Test func aPublishingComposerCannotStartAnArticle() async {
        let rig = ComposerTestRig()
        rig.sdk.holdWrites()
        rig.type("Text")
        let task = rig.model.startPublish()
        #expect(rig.model.isPublishing)
        #expect(!rig.model.canStartArticle)
        rig.model.startArticle()
        #expect(!rig.model.isArticle)
        rig.sdk.releaseWrites()
        await task?.value
    }

    @Test func startingAnArticleKeepsTheTextAndDropsThePhotos() async throws {
        let rig = ComposerTestRig()
        rig.type("Some thoughts #swift")
        let photo = try await rig.attachPhoto()
        #expect(ComposerTestFiles.exists(photo))
        #expect(rig.model.attachments.count == 1)

        rig.model.startArticle()
        #expect(rig.model.isArticle)
        #expect(rig.model.text == "Some thoughts #swift", "what was typed becomes the body")
        #expect(rig.model.derivedTags == ["swift"])
        #expect(rig.model.attachments.isEmpty)
        #expect(!ComposerTestFiles.exists(photo), "the dropped photo's file is deleted")
        #expect(rig.model.attachmentMessage == "Articles support one cover image")
        #expect(rig.model.inlineMessage == "Articles support one cover image")

        let clean = ComposerTestRig()
        clean.model.startArticle()
        #expect(clean.model.attachmentMessage == nil, "no photos, no notice")
    }

    @Test func aPhotoStillLoadingIsDroppedToo() {
        let rig = ComposerTestRig()
        rig.model.addAttachments([{ nil }])
        #expect(rig.model.attachments.count == 1)
        rig.model.startArticle()
        #expect(rig.model.attachments.isEmpty)
        #expect(rig.model.attachmentMessage == "Articles support one cover image")
    }

    // MARK: Title and body

    @Test func theTitleRefusesWhatGoesPastOneHundred() {
        let rig = ComposerTestRig()
        rig.model.startArticle()
        let hundred = String(repeating: "t", count: 100)
        rig.model.articleTitle = hundred
        #expect(rig.model.articleTitle == hundred)
        rig.model.articleTitle = hundred + "x"
        #expect(rig.model.articleTitle == hundred, "the web refuses the keystroke")
        rig.model.articleTitle = String(repeating: "🎉", count: 51)
        #expect(rig.model.articleTitle == hundred, "102 UTF-16 units")
        rig.model.articleTitle = String(repeating: "🎉", count: 50)
        #expect(rig.model.articleTitle == String(repeating: "🎉", count: 50), "100 units fit")
        rig.model.articleTitle = "short"
        #expect(rig.model.articleTitle == "short", "shrinking is always accepted")
    }

    @Test func publishNeedsATitleAndABody() {
        let rig = ComposerTestRig()
        rig.model.startArticle()
        #expect(!rig.model.canPublish)
        rig.type("Body")
        #expect(!rig.model.canPublish, "no title")
        rig.model.articleTitle = "  "
        #expect(!rig.model.canPublish, "a blank title")
        rig.model.articleTitle = "Title"
        #expect(rig.model.canPublish)
        rig.type("  \n ")
        #expect(!rig.model.canPublish, "a blank body")

        rig.type(String(repeating: "b", count: ArticleRules.bodyMaxLength))
        #expect(rig.model.canPublish)
        #expect(!rig.model.isOverLimit)
        #expect(rig.model.articleLengthWarning == .reached)
        rig.type(String(repeating: "b", count: ArticleRules.bodyMaxLength + 1))
        #expect(rig.model.text == String(repeating: "b", count: ArticleRules.bodyMaxLength), "the body stops at its limit, as web's markdown field does")
        #expect(rig.model.canPublish)

        // A body already over the limit (a draft, or an edit of a body another client wrote) is kept, and only shrinks.
        let over = ComposerTestRig(draft: ComposerDraft(context: .post, text: String(repeating: "b", count: ArticleRules.bodyMaxLength + 1), isArticle: true, articleTitle: "Title", tags: [], tagDraft: ""))
        #expect(over.model.isArticle && over.model.text.utf16.count == ArticleRules.bodyMaxLength + 1)
        #expect(!over.model.canPublish, "past the body limit")
        #expect(over.model.isOverLimit)
        #expect(over.model.articleLengthWarning == .reached)
        over.type(String(repeating: "b", count: ArticleRules.bodyMaxLength + 2))
        #expect(over.model.text.utf16.count == ArticleRules.bodyMaxLength + 1, "adding is refused")
        over.type(String(repeating: "b", count: ArticleRules.bodyMaxLength))
        #expect(over.model.canPublish && !over.model.isOverLimit, "deleting works")

        rig.type(String(repeating: "b", count: ArticleRules.bodyMaxLength - 50))
        #expect(rig.model.articleLengthWarning == .approaching)
        #expect(!rig.model.showsCounter, "an article shows a warning, not the counter")
    }

    @Test func theTitleCountsAsSomethingToLose() {
        let rig = ComposerTestRig()
        rig.model.startArticle()
        #expect(!rig.model.hasContent)
        rig.model.articleTitle = "Just a title"
        #expect(rig.model.hasContent)
        rig.model.articleTitle = "   "
        #expect(!rig.model.hasContent, "a blank title is nothing")
    }

    @Test func mentionsAreOffInAnArticle() async {
        let post = ComposerTestRig()
        post.type("hi @Fix")
        post.model.syncMentions()
        #expect(post.mentions.query != nil, "a post searches the mention at the caret")
        await post.mentions.awaitIdle()

        let article = ComposerTestRig()
        article.model.startArticle()
        article.type("hi @Fix")
        article.model.syncMentions()
        #expect(article.mentions.query == nil)
        #expect(article.mentions.suggestions.isEmpty)
    }

    @Test func theCoverSlotHoldsOneImage() async throws {
        let rig = ComposerTestRig()
        #expect(rig.model.remainingAttachmentSlots == ComposeRules.maxAttachments)
        #expect(rig.model.photosAcceptVideos == FeatureFlags.postFileAttachments)
        rig.model.startArticle()
        #expect(rig.model.attachmentLimit == 1)
        #expect(!rig.model.photosAcceptVideos, "the cover is an image, as on the web")
        #expect(rig.model.remainingAttachmentSlots == 1)
        #expect(!rig.model.showsPhotoButton, "the cover is picked in Header, not from the toolbar")
        try await rig.attachPhoto()
        #expect(rig.model.remainingAttachmentSlots == 0)
        #expect(!rig.model.canAddAttachments)
        let second = try rig.files.jpeg()
        rig.model.addAttachments([{ second }])
        #expect(rig.model.attachments.count == 1, "a second cover is refused")
        #expect(rig.model.attachmentMessage == "Articles support one cover image. Remove it first.")
    }

    @Test func aCoverOfAnotherTypeIsRefusedWithTheImageTypes() async throws {
        let rig = ComposerTestRig()
        rig.model.startArticle()
        try FileManager.default.createDirectory(at: rig.files.directory, withIntermediateDirectories: true)
        let notAnImage = rig.files.directory.appending(path: "picked-\(UUID().uuidString).jpg")
        try Data("not an image".utf8).write(to: notAnImage)
        rig.model.addAttachments([{ notAnImage }])
        #expect(await ComposerTestRig.settle { rig.model.attachmentMessage != nil })
        #expect(rig.model.attachmentMessage == ComposeFailure.unsupportedTypeMessage(acceptsFiles: false), "the cover is an image, as on the web")
        #expect(rig.model.attachments.isEmpty)
    }

    // MARK: Publishing

    @Test func anArticlePublishesThenTagsItsBodysHashtags() async throws {
        let rig = ComposerTestRig()
        rig.model.startArticle()
        rig.model.articleTitle = "A title #notatag"
        rig.type("Hello #Swift world")
        rig.model.tagDraft = "explicit"
        rig.model.addTag()
        #expect(rig.model.derivedTags == ["swift"])

        await rig.model.publish()
        #expect(rig.model.phase == .published)
        let envelope = SocialWriteService.articleJSON(title: "A title #notatag", body: "Hello #Swift world")
        let post = try #require(rig.postCalls.first)
        #expect(rig.postCalls.count == 1)
        let json = try fields(post.content)
        #expect(json["kind"] as? String == "article")
        #expect(json["content"] as? String == envelope)

        let order = rig.putCalls.map(\.url)
        #expect(order.first == post.url, "the article first")
        #expect(rig.tagCalls.count == 2)
        let labels = try rig.tagCalls.map { try fields($0.content)["label"] as? String }
        #expect(labels == ["explicit", "swift"], "the explicit tag, then the body's hashtag, never the title's")

        let published = try #require(rig.model.published)
        #expect(published.post.details.kind == "article", "the local copy is an article")
        #expect(published.post.details.content == envelope)
    }

    @Test func aBlockerStopsThePublishWithTheWebsMessage() async throws {
        let rig = ComposerTestRig()
        rig.model.startArticle()
        rig.model.articleTitle = "T"
        rig.type("![x](attachment:0)")
        #expect(rig.model.canPublish)

        let task = rig.model.startPublish()
        #expect(task == nil)
        #expect(rig.model.phase == .editing)
        let message = ArticleRules.Blocker.handTypedAttachmentReference.message
        #expect(rig.model.articleMessage == message)
        #expect(rig.model.inlineMessage == message)
        #expect(rig.sdk.writeCalls.isEmpty, "nothing is written")

        rig.type("Fixed")
        #expect(rig.model.articleMessage == nil, "an edit clears the message")
        await rig.model.publish()
        #expect(rig.model.phase == .published)

        let blob = ComposerTestRig()
        blob.model.startArticle()
        blob.model.articleTitle = "T"
        blob.type("![x](blob:https://pubky.app/abc)")
        blob.model.startPublish()
        #expect(blob.model.articleMessage == ArticleRules.Blocker.blobURL.message)

        let own = ComposerTestRig()
        own.model.startArticle()
        own.model.articleTitle = "T"
        own.type("![x](pubky://\(ComposerTestRig.viewer)/pub/pubky.app/files/0035Q4D3H1SF0)")
        own.model.startPublish()
        #expect(own.model.articleMessage == ArticleRules.Blocker.foreignFile.message)
    }

    @Test func theTitleIsReadOnlyWhilePublishing() async throws {
        let rig = ComposerTestRig()
        rig.model.startArticle()
        rig.model.articleTitle = "Old"
        rig.type("Body")
        rig.sdk.holdWrites()
        rig.sdk.setWriteFailure(ComposerTestRig.ffiError("503"))

        let task = try #require(rig.model.startPublish())
        await rig.sdk.waitUntilWritesHeld(1)
        #expect(rig.model.isPublishing)
        rig.model.articleTitle = "New"
        #expect(rig.model.articleTitle == "Old", "a title typed during the PUT is refused")
        rig.sdk.releaseWrites()
        await task.value
        guard case .failed = rig.model.phase else {
            Issue.record("expected the publish to fail, got \(rig.model.phase)")
            return
        }
        #expect(rig.model.articleTitle == "Old")

        rig.sdk.setWriteFailure(nil)
        await rig.model.publish()
        #expect(rig.model.phase == .published)
        let attempts = rig.postCalls
        #expect(attempts.count == 2)
        #expect(attempts[0].url == attempts[1].url, "the retry re-sends the same post")
        #expect(attempts[1].content == attempts[0].content)
        #expect(try fields(attempts[1].content)["content"] as? String == SocialWriteService.articleJSON(title: "Old", body: "Body"))
    }

    @Test func aFailedArticleSaysCouldNotCreatePostAndKeepsEverything() async {
        let rig = ComposerTestRig()
        rig.sdk.setWriteFailure(ComposerTestRig.ffiError("503"))
        rig.model.startArticle()
        rig.model.articleTitle = "Title"
        rig.type("Body")
        rig.model.tagDraft = "keepme"
        rig.model.addTag()

        await rig.model.publish()
        guard case .failed = rig.model.phase else {
            Issue.record("expected the publish to fail, got \(rig.model.phase)")
            return
        }
        #expect(rig.model.errorMessage == "Could not create post. Try again.")
        #expect(rig.model.inlineMessage == "Could not create post. Try again.")
        #expect(rig.model.isArticle)
        #expect(rig.model.articleTitle == "Title")
        #expect(rig.model.text == "Body")
        #expect(rig.model.explicitTags == ["keepme"])
        #expect(rig.model.preparedPostID != nil, "a retry re-sends the same object")
        #expect(rig.model.canPublish)
    }

    @Test func anArticleWithACoverUploadsItThenThePost() async throws {
        let rig = ComposerTestRig()
        rig.model.startArticle()
        rig.model.articleTitle = "With a cover"
        rig.type("Body")
        try await rig.attachPhoto()

        await rig.model.publish()
        #expect(rig.model.phase == .published)
        #expect(rig.sdk.filePutCalls.count == 1, "the cover uploaded directly to /pub/social/v1/files/")
        let coverURI = try #require(rig.sdk.filePutCalls.first?.url)
        #expect(coverURI.hasPrefix("pubky://\(ComposerTestRig.viewer)/pub/social/v1/files/"))
        let urls = rig.putCalls.map(\.url)
        let post = try #require(rig.postCalls.first)
        #expect(urls == [post.url], "only the article JSON PUT goes through sdk.writeCalls in v1")
        let json = try fields(post.content)
        #expect(json["kind"] as? String == "article")
        let content = try #require(json["content"] as? String)
        let parsed = try #require(ArticleContent.parse(content))
        #expect(parsed.title == "With a cover")
        #expect(parsed.body == "Body")
        #expect(parsed.coverImage == coverURI)
        #expect(rig.model.published?.post.details.kind == "article")
    }

    // MARK: Labels

    @Test func labelsFollowTheMode() throws {
        let post = ComposerTestRig()
        #expect(post.model.screenTitle == "New post")
        #expect(post.model.publishLabel == "Post")
        #expect(post.model.discardTitle == "Discard post?")
        #expect(post.model.placeholder == "What's on your mind?")
        #expect(post.model.postAccessibilityLabel == "Post")

        post.model.startArticle()
        #expect(post.model.screenTitle == "New Article")
        #expect(post.model.publishLabel == "Publish Article")
        #expect(post.model.discardTitle == "Discard article?")
        #expect(post.model.postAccessibilityLabel == "Publish Article")
        let overArticle = ComposerTestRig(draft: ComposerDraft(context: .post, text: String(repeating: "b", count: ArticleRules.bodyMaxLength + 3), isArticle: true, articleTitle: "", tags: [], tagDraft: ""))
        #expect(overArticle.model.postAccessibilityLabel == "Publish Article, 3 characters over the limit")

        let reply = ComposerTestRig(context: .reply(to: try ComposerTestRig.feedPost()))
        #expect(reply.model.screenTitle == "Reply")
        #expect(reply.model.publishLabel == "Post")
        #expect(reply.model.discardTitle == "Discard reply?")
        #expect(reply.model.placeholder == "Post your reply")

        let repost = ComposerTestRig(context: .repost(of: try ComposerTestRig.feedPost()))
        #expect(repost.model.screenTitle == "Repost")
        #expect(repost.model.publishLabel == "Repost")
        #expect(repost.model.discardTitle == "Discard repost?")
        #expect(repost.model.placeholder == "Optional comment")
    }
}
