import Foundation
import Testing
@testable import PubkyApp

/// The composer editing one of the viewer's own posts (web `DialogEditPost` and `usePost.edit`).
@MainActor
struct PostEditTests {
    private let file = "pubky://\(ComposerTestRig.viewer)/pub/social/v1/files/AKSZ57W2RFKHV1EHK007FQQ8TW.jpg"

    private func fields(_ json: String) throws -> [String: Any] { try ComposerTestRig.fields(json) }

    /// Seeds a v1 post version under `/pub/social/v1/posts/{id}/{id}.json` so `prepareEdit` can read its head.
    private func seedV1(_ rig: ComposerTestRig, id: String = "0035Q4D3H1SF0", content: String = "Original text", kind: String = "note", attachments: [String] = []) {
        var object: [String: Any] = ["content": content, "kind": kind]
        if !attachments.isEmpty {
            object["attachments"] = attachments.map { ["uri": $0] }
        }
        let json = String(decoding: try! JSONSerialization.data(withJSONObject: object), as: UTF8.self)
        rig.sdk.setPublicFile(json, at: "pubky://\(ComposerTestRig.viewer)/pub/social/v1/posts/\(id)/\(id).json")
    }

    // MARK: Opening

    @Test func anEditOpensOnThePostsText() throws {
        let rig = ComposerTestRig(context: .edit(try ComposerTestRig.ownPost(content: "Original text")))
        #expect(rig.model.isEdit)
        #expect(!rig.model.isArticle)
        #expect(rig.model.text == "Original text")
        #expect(rig.model.selection == NSRange(location: 13, length: 0), "the caret at the end")
        #expect(rig.model.characterCount == 13)
        #expect(rig.model.canPublish, "an edit need not differ from the post")
        #expect(rig.model.parent == nil && rig.model.original == nil, "no parent or original is shown")
        #expect(rig.model.hasContent, "the prefilled text counts, so closing asks first")
    }

    @Test func anEditOverTheLimitOpensWholeAndOnlyShrinks() throws {
        // 1001 characters to specs, which accepted it; 2002 UTF-16 units to the composer, over its 2000.
        let content = String(repeating: "👍", count: 1001)
        let rig = ComposerTestRig(context: .edit(try ComposerTestRig.ownPost(content: content)))
        #expect(rig.model.text == content, "never cut")
        #expect(rig.model.characterCount == 2002 && rig.model.isOverLimit)
        #expect(!rig.model.canPublish, "Save is blocked while over the limit")
        #expect(rig.model.postAccessibilityLabel == "Edit, 2 characters over the limit")
        rig.type(content + "a")
        #expect(rig.model.text == content, "adding is refused")
        rig.type(String(repeating: "👍", count: 1000))
        #expect(rig.model.characterCount == 2000 && rig.model.canPublish, "deleting one emoji brings it to the limit")
    }

    @Test func anArticleEditOpensOnItsTitleAndBody() throws {
        let envelope = SocialWriteService.articleJSON(title: "The title", body: "The body.\n\nSecond paragraph.")
        let rig = ComposerTestRig(context: .edit(try ComposerTestRig.ownPost(content: envelope, kind: "long")))
        #expect(rig.model.isEdit && rig.model.isArticle)
        #expect(rig.model.articleTitle == "The title")
        #expect(rig.model.text == "The body.\n\nSecond paragraph.")
        #expect(rig.model.selection.location == rig.model.text.utf16.count)
        #expect(rig.model.canPublish)

        // A long post that is not the article envelope edits as text.
        let odd = ComposerTestRig(context: .edit(try ComposerTestRig.ownPost(content: "not an envelope", kind: "long")))
        #expect(!odd.model.isArticle)
        #expect(odd.model.text == "not an envelope")
    }

    @Test func anEditHasNoTagsNoPhotoButtonAndNoArticleButton() throws {
        let rig = ComposerTestRig(context: .edit(try ComposerTestRig.ownPost()))
        #expect(!rig.model.isTaggable)
        #expect(!rig.model.showsPhotoButton)
        #expect(!rig.model.canStartArticle)
        #expect(!rig.model.canAddAttachments)
        rig.model.startArticle()
        #expect(!rig.model.isArticle, "an edit never becomes a new article")

        let post = ComposerTestRig()
        #expect(post.model.isTaggable && post.model.showsPhotoButton && post.model.canStartArticle)
    }

    @Test func aTitleAnotherClientMadeLongerCanBeCutDown() throws {
        let long = String(repeating: "t", count: 120)
        let envelope = SocialWriteService.articleJSON(title: long, body: "Body")
        let rig = ComposerTestRig(context: .edit(try ComposerTestRig.ownPost(content: envelope, kind: "long")))
        #expect(rig.model.articleTitle == long, "opened as written")
        #expect(!rig.model.canPublish, "but not publishable past 100")
        rig.model.articleTitle = String(repeating: "t", count: 119)
        #expect(rig.model.articleTitle.utf16.count == 119, "shrinking is always accepted")
        rig.model.articleTitle = String(repeating: "t", count: 120)
        #expect(rig.model.articleTitle.utf16.count == 119, "growing past the limit is not")
        rig.model.articleTitle = String(repeating: "t", count: 100)
        #expect(rig.model.canPublish)
    }

    // MARK: Publishing

    @Test func anEditPutsTheSamePostWithTheNewTextAndNoTags() async throws {
        let original = try ComposerTestRig.ownPost(id: "0035Q4D3H1SF0", content: "Original text")
        let rig = ComposerTestRig(context: .edit(original))
        seedV1(rig, id: "0035Q4D3H1SF0", content: "Original text")
        rig.type("New text #hashtag")
        await rig.model.publish()

        #expect(rig.model.phase == .published)
        #expect(rig.putCalls.count == 1, "one PUT, and no tags")
        let put = try #require(rig.putCalls.first)
        #expect(put.url.hasPrefix("pubky://\(ComposerTestRig.viewer)/pub/social/v1/posts/0035Q4D3H1SF0/") && put.url.hasSuffix(".json"), "a new version leaf under the original post id")
        let json = try fields(put.content)
        #expect(json["content"] as? String == "New text #hashtag")
        #expect(json["kind"] as? String == "note")
        #expect(rig.tagCalls.isEmpty)
        #expect(rig.deleteCalls.isEmpty)
        #expect(rig.localPosts.entries.isEmpty, "an edit is not a new post")
    }

    @Test func anAcceptedEditShowsEverywhereAndSaysPostUpdated() async throws {
        let original = try ComposerTestRig.ownPost(content: "Original text")
        let rig = ComposerTestRig(context: .edit(original))
        seedV1(rig, id: original.details.id, content: "Original text")
        rig.type("New text")
        await rig.model.publish()

        let published = try #require(rig.model.published)
        #expect(published.post.details.content == "New text")
        #expect(published.post.id == original.id)
        #expect(!published.someTagsFailed)
        #expect(rig.editedPosts.shown(original).details.content == "New text", "every card shows the edit through the overlay")
        let notice = PublishNotice(published: published, context: .edit(original))
        #expect(notice.message == "Post updated")
        #expect(notice.target == nil)
    }

    @Test func aFailedEditSaysCouldNotUpdatePost() async throws {
        let original = try ComposerTestRig.ownPost()
        let rig = ComposerTestRig(context: .edit(original))
        seedV1(rig, id: original.details.id, content: original.details.content)
        rig.sdk.setWriteFailure(ComposerTestRig.ffiError("503"))
        rig.type("New text")
        await rig.model.publish()

        guard case .failed = rig.model.phase else {
            Issue.record("expected the edit to fail, got \(rig.model.phase)")
            return
        }
        #expect(rig.model.errorMessage == "Could not update post. Try again.")
        #expect(rig.model.text == "New text", "the text is intact")
        #expect(rig.editedPosts.entries.isEmpty, "nothing shows an edit the homeserver refused")
        #expect(rig.model.canPublish)
    }

    @Test func aRetryResendsTheSameEdit() async throws {
        let original = try ComposerTestRig.ownPost()
        let rig = ComposerTestRig(context: .edit(original))
        seedV1(rig, id: original.details.id, content: original.details.content)
        rig.sdk.setWriteFailure(ComposerTestRig.ffiError("503"))
        rig.type("New text")
        await rig.model.publish()
        #expect(rig.model.preparedPostID != nil, "the failed edit is kept")

        rig.sdk.setWriteFailure(nil)
        await rig.model.publish()
        #expect(rig.model.phase == .published)
        let puts = rig.putCalls
        #expect(puts.count == 2)
        #expect(puts[0].url == puts[1].url && puts[0].content == puts[1].content, "the same object, to the same URL")
    }

    @Test func aLostSessionSaysSignInAgain() async throws {
        let original = try ComposerTestRig.ownPost()
        let rig = ComposerTestRig(context: .edit(original))
        seedV1(rig, id: original.details.id, content: original.details.content)
        rig.sdk.setWriteFailure(ComposerTestRig.ffiError("401"))
        rig.type("New text")
        await rig.model.publish()
        #expect(rig.model.errorMessage == "Session expired. Please sign in.")
    }

    @Test func anEmptyEditIsRefusedUnlessThePostHasFiles() async throws {
        let text = ComposerTestRig(context: .edit(try ComposerTestRig.ownPost()))
        text.type("   ")
        #expect(!text.model.canPublish)
        #expect(text.model.startPublish() == nil)

        let photoOriginal = try ComposerTestRig.ownPost(content: "A caption", kind: "image", attachments: [file])
        let photo = ComposerTestRig(context: .edit(photoOriginal))
        seedV1(photo, id: photoOriginal.details.id, content: "A caption", kind: "image", attachments: [file])
        photo.type("")
        #expect(photo.model.canPublish, "the files remain: no text is needed")
        await photo.model.publish()
        #expect(photo.model.phase == .published)
        let json = try fields(try #require(photo.putCalls.first).content)
        #expect(json["content"] as? String == "")
        let attachments = try #require(json["attachments"] as? [[String: Any]])
        #expect(attachments.compactMap { $0["uri"] as? String } == [file])
        #expect(json["kind"] as? String == "image")
    }

    @Test func clearingAMediaPostsCaptionStillConfirms() throws {
        let rig = ComposerTestRig(context: .edit(try ComposerTestRig.ownPost(content: "A caption", kind: "image", attachments: [file])))
        rig.type("")
        #expect(rig.model.hasContent, "the post's files count as the web's existingAttachments: closing asks before discarding")
        let text = ComposerTestRig(context: .edit(try ComposerTestRig.ownPost()))
        text.type("")
        #expect(!text.model.hasContent, "a text post with nothing left has nothing to lose")
    }

    @Test func anArticleEditKeepsItsAttachmentReferences() async throws {
        let envelope = SocialWriteService.articleJSON(title: "Title", body: "Intro\n\n![one](attachment:0)")
        let original = try ComposerTestRig.ownPost(content: envelope, kind: "article", attachments: [file])
        let rig = ComposerTestRig(context: .edit(original))
        seedV1(rig, id: original.details.id, content: envelope, kind: "article", attachments: [file])
        rig.type("Intro, edited\n\n![one](attachment:0)")
        let task = rig.model.startPublish()
        #expect(task != nil, "its own slot is not a hand-typed reference")
        await task?.value
        #expect(rig.model.phase == .published)
        let json = try fields(try #require(rig.postCalls.first).content)
        let attachments = try #require(json["attachments"] as? [[String: Any]])
        #expect(attachments.compactMap { $0["uri"] as? String } == [file], "the files stay")
        #expect(json["kind"] as? String == "article")
        let editedContent = try #require(json["content"] as? String)
        let parsed = try #require(ArticleContent.parse(editedContent))
        #expect(parsed.title == "Title" && parsed.body == "Intro, edited\n\n![one](attachment:0)")

        let beyond = ComposerTestRig(context: .edit(try ComposerTestRig.ownPost(content: envelope, kind: "long", attachments: [file])))
        beyond.type("Intro\n\n![two](attachment:1)")
        #expect(beyond.model.startPublish() == nil, "a slot the post does not have is still refused")
        #expect(beyond.model.articleMessage == ArticleRules.Blocker.handTypedAttachmentReference.message)
        #expect(beyond.sdk.writeCalls.isEmpty)
    }

    @Test func anEditOfAFreshPostShowsItsUploadedFiles() async throws {
        let id = "0035Q4D3H1SF1"
        let fileURI = "pubky://\(ComposerTestRig.viewer)/pub/pubky.app/files/0035Q4D3H1SG1"
        // Nexus lists the post with its file URI before it has indexed the file record.
        let listed = try ComposerTestRig.ownPost(id: id, content: "Look", kind: "image", attachments: [fileURI])
        let rig = ComposerTestRig(context: .edit(listed))
        #expect(rig.model.editFiles.isEmpty, "Nexus has no file record yet and nothing is local")

        let url = try rig.files.jpeg()
        let upload = UploadedAttachment(
            image: PreparedImage(fileURL: url, fileName: "photo.jpg", contentType: "image/jpeg", byteCount: 100),
            blobURI: "pubky://\(ComposerTestRig.viewer)/pub/pubky.app/blobs/BLOB1",
            fileURI: fileURI,
            blobExistedBefore: false
        )
        var published = PreparedPost(
            id: id, path: "/pub/pubky.app/posts/\(id)", url: "pubky://\(ComposerTestRig.viewer)/pub/pubky.app/posts/\(id)", json: "{}",
            content: "Look", kind: .image, parentURI: nil, parentCompositeID: nil, tagLabels: [], authorPubky: ComposerTestRig.viewer
        )
        published.attachments = [fileURI]
        let local = await rig.localPosts.record(published, writtenTags: [], author: nil, attachments: [upload])

        #expect(rig.model.editFiles == local.attachments, "the files the card shows, which the edit leaves alone")
        #expect(rig.model.editFiles.map(\.uri) == [fileURI])
    }

    // MARK: Labels

    @Test func labelsFollowTheWeb() throws {
        let post = ComposerTestRig(context: .edit(try ComposerTestRig.ownPost()))
        #expect(post.model.screenTitle == "Edit Post")
        #expect(post.model.publishLabel == "Edit")
        #expect(post.model.placeholder == "Edit post")
        #expect(post.model.discardTitle == "Discard changes?")
        #expect(post.model.postAccessibilityLabel == "Edit")

        let envelope = SocialWriteService.articleJSON(title: "Title", body: "Body")
        let article = ComposerTestRig(context: .edit(try ComposerTestRig.ownPost(content: envelope, kind: "long")))
        #expect(article.model.screenTitle == "Edit Article")
        #expect(article.model.publishLabel == "Publish Article")
        #expect(article.model.discardTitle == "Discard changes?")
    }

    @Test func theContextIdentifiesTheEditedPost() throws {
        let one = ComposeContext.edit(try ComposerTestRig.ownPost(id: "0035Q4D3H1SF0"))
        let other = ComposeContext.edit(try ComposerTestRig.ownPost(id: "0035Q4D3H1SF1"))
        #expect(one.id == "edit:\(ComposerTestRig.viewer):0035Q4D3H1SF0")
        #expect(one != other)
        #expect(one.isEdit && !ComposeContext.post.isEdit)
        #expect(one.parent == nil && one.original == nil)
    }
}
