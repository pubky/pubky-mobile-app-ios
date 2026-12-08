import Foundation
import PubkyAppSpecsKit
import Testing
@testable import PubkyApp

struct ArticleRulesTests {
    private let author = SDKFixtures.pubky
    private let other = NexusFixtures.author

    private func blocker(_ body: String, keptSlots: Int = 0) -> ArticleRules.Blocker? {
        ArticleRules.blocker(inBody: body, author: author, keptSlots: keptSlots)
    }

    // MARK: Limits

    @Test func theLimitsAreTheWebs() {
        let limits = try? JSONSerialization.jsonObject(with: Data(v1ValidationLimitsJson().utf8)) as? [String: Any]
        #expect(ArticleRules.titleMaxLength == limits?["articleTitleMaxLength"] as? Int, "read from v1 specs")
        #expect(ArticleRules.titleMaxLength == 100)
        #expect(ComposeRules.articleContentMaxLength == limits?["articleContentMaxLength"] as? Int, "read from v1 specs")
        #expect(ComposeRules.articleContentMaxLength == 104_000, "v1 raw article envelope cap")
        #expect(ArticleRules.bodyMaxLength == limits?["articleBodyMaxLength"] as? Int, "read from v1 specs")
        #expect(ArticleRules.bodyMaxLength == 50_000, "v1 article body cap")
    }

    @Test func anArticleNeedsATitleAndABody() {
        #expect(ArticleRules.canPublish(title: "T", body: "B"))
        #expect(!ArticleRules.canPublish(title: "", body: "B"))
        #expect(!ArticleRules.canPublish(title: "  \n", body: "B"))
        #expect(!ArticleRules.canPublish(title: "T", body: ""))
        #expect(!ArticleRules.canPublish(title: "T", body: " \t "))
        #expect(!ArticleRules.canPublish(title: "\u{FEFF}", body: "B"), "JavaScript trims U+FEFF")
        #expect(ArticleRules.canPublish(title: "\u{85}", body: "B"), "and keeps U+0085")
        #expect(ArticleRules.canPublish(title: String(repeating: "t", count: 100), body: "B"))
        #expect(!ArticleRules.canPublish(title: String(repeating: "t", count: 101), body: "B"))
        #expect(ArticleRules.canPublish(title: "T", body: String(repeating: "b", count: ArticleRules.bodyMaxLength)))
        #expect(!ArticleRules.canPublish(title: "T", body: String(repeating: "b", count: ArticleRules.bodyMaxLength + 1)))
    }

    @Test func titleAndBodyCountLikeTheWebInUTF16() {
        #expect(ArticleRules.length("🎉") == 2)
        #expect(ArticleRules.length("e\u{301}") == 2)
        #expect(ArticleRules.canPublish(title: String(repeating: "🎉", count: 50), body: "B"), "100 UTF-16 units")
        #expect(!ArticleRules.canPublish(title: String(repeating: "🎉", count: 51), body: "B"), "102 UTF-16 units")
        #expect(!ArticleRules.canPublish(title: "T", body: String(repeating: "🎉", count: ArticleRules.bodyMaxLength / 2 + 1)))
    }

    @Test func theLengthWarningFollowsTheWebsThresholds() {
        func body(remaining: Int) -> String { String(repeating: "b", count: ArticleRules.bodyMaxLength - remaining) }
        #expect(ArticleRules.lengthWarning(body: "") == nil)
        #expect(ArticleRules.lengthWarning(body: body(remaining: 100)) == nil)
        #expect(ArticleRules.lengthWarning(body: body(remaining: 99)) == .approaching)
        #expect(ArticleRules.lengthWarning(body: body(remaining: 1)) == .approaching)
        #expect(ArticleRules.lengthWarning(body: body(remaining: 0)) == .reached)
        #expect(ArticleRules.lengthWarning(body: body(remaining: -1)) == .reached)
        #expect(ArticleRules.LengthWarning.approaching.message == "You're approaching the maximum character limit.")
        #expect(ArticleRules.LengthWarning.reached.message == "You've reached the maximum character limit.")
    }

    // MARK: Publish blockers

    @Test func aHandTypedAttachmentReferenceBlocksPublishing() {
        let bodies = [
            "![x](attachment:0)",
            "![x](ATTACHMENT:0)",
            "![x](attachment:7)",
            "![](attachment:1)",
            "![x][ref]\n\n[ref]: attachment:3",
            "text ![a](https://example.com/a.png) ![b](attachment:2)",
        ]
        for body in bodies {
            #expect(blocker(body) == .handTypedAttachmentReference, "\(body)")
        }
        #expect(ArticleRules.Blocker.handTypedAttachmentReference.message
            == "Articles cannot link files as attachment references directly. Remove them or insert the file again.")
    }

    @Test func aBlobURLBlocksPublishing() {
        #expect(blocker("![x](blob:https://pubky.app/9f2c)") == .blobURL)
        #expect(blocker("![x](pubky://\(author)/pub/pubky.app/blobs/F9YN1FRPBR0WHXM88VKZAQ49ER)") == .blobURL)
        #expect(blocker("![x](pubky://\(other)/pub/pubky.app/blobs/F9YN1FRPBR0WHXM88VKZAQ49ER)") == .blobURL, "any owner")
        #expect(ArticleRules.Blocker.blobURL.message == "Articles cannot reference blob URLs. Insert the file through the editor instead.")
    }

    @Test func anOwnFileBlocksPublishingAsForeign() {
        #expect(blocker("![x](pubky://\(author)/pub/pubky.app/files/0035Q4D3H1SF0)") == .foreignFile)
        #expect(blocker("![x](pubky://\(author)/pub/social/v1/files/AKSZ57W2RFKHV1EHK007FQQ8TW.png)") == .foreignFile)
        #expect(ArticleRules.Blocker.foreignFile.message
            == "Some attachments reference files from outside this article. Remove them, or insert the files again so they upload fresh.")
    }

    @Test func anotherUsersFileAndWebImagesAreFine() {
        #expect(blocker("![x](pubky://\(other)/pub/pubky.app/files/0035Q4D3H1SF0)") == nil)
        #expect(blocker("![x](pubky://\(other)/pub/social/v1/files/AKSZ57W2RFKHV1EHK007FQQ8TW.png)") == nil)
        #expect(blocker("![x](pubky://\(author)/priv/social/v1/files/AKSZ57W2RFKHV1EHK007FQQ8TW.png)") == nil, "private v1 URI is not a public file")
        #expect(blocker("![x](pubky://\(author)/pub/social/v1/files/AKSZ57W2RFKHV1EHK007FQQ8TW)") == nil, "v1 file URI needs an extension")
        #expect(blocker("![x](https://example.com/a.png) ![y](http://example.com/b.png)") == nil)
        #expect(blocker("[own file](pubky://\(author)/pub/pubky.app/files/0035Q4D3H1SF0)") == nil, "a link is not an image")
        #expect(blocker("[own v1 file](pubky://\(author)/pub/social/v1/files/AKSZ57W2RFKHV1EHK007FQQ8TW.png)") == nil, "a link is not an image")
        #expect(blocker("![x](pubky://\(author)/pub/pubky.app/posts/0035Q4D3H1SF0)") == nil)
        #expect(blocker("![x](pubky://\(author)/pub/pubky.app/files/)") == nil, "not a file URI: no id")
        #expect(blocker("![x](pubky://\(author)/pub/pubky.app/files/0035Q4D3H1SF0/extra)") == nil, "nor one with more path")
        #expect(blocker("No images here.") == nil)
        #expect(blocker("") == nil)
    }

    @Test func imageSyntaxInCodeIsNotAnImage() {
        #expect(blocker("```\n![x](attachment:0)\n```") == nil)
        #expect(blocker("Use `![a](attachment:0)` to add one") == nil)
        #expect(blocker("    ![x](blob:abc)\n\nindented code above") == nil)
        #expect(blocker("```\n![x](pubky://\(author)/pub/pubky.app/files/0035Q4D3H1SF0)\n```") == nil)
    }

    @Test func anEditKeepsItsOwnSlotsOnly() {
        #expect(blocker("![a](attachment:0) ![b](attachment:1)", keptSlots: 2) == nil)
        #expect(blocker("![a](attachment:2)", keptSlots: 2) == .handTypedAttachmentReference)
        #expect(blocker("![a](attachment:01)", keptSlots: 2) == .handTypedAttachmentReference)
        #expect(blocker("![a](ATTACHMENT:0)", keptSlots: 2) == .handTypedAttachmentReference)
        #expect(blocker("![a](attachment:0)", keptSlots: 0) == .handTypedAttachmentReference)
    }

    @Test func theFirstProblemIsTheOneReported() {
        let ownFile = "![f](pubky://\(author)/pub/pubky.app/files/0035Q4D3H1SF0)"
        #expect(blocker("![a](blob:x) ![b](attachment:0)") == .blobURL)
        #expect(blocker("![b](attachment:0) ![a](blob:x)") == .handTypedAttachmentReference)
        #expect(blocker("\(ownFile) ![b](attachment:0)") == .handTypedAttachmentReference, "an own file is reported after the others")
        #expect(blocker("![b](attachment:0) \(ownFile)") == .handTypedAttachmentReference)
        #expect(blocker("\(ownFile) ![a](blob:x)") == .blobURL)
    }

    // MARK: Image destinations (the parsed body)

    @Test func imageDestinationsFollowTheParsedMarkdown() {
        let body = "![a](https://example.com/a.png) text ![b](attachment:1)\n\n```\n![c](attachment:2)\n```\n\n![d][ref]\n\n[ref]: pubky://x/pub/pubky.app/blobs/B"
        #expect(ArticleContent.imageDestinations(in: body).map(\.absoluteString) == [
            "https://example.com/a.png", "attachment:1", "pubky://x/pub/pubky.app/blobs/B",
        ])
        #expect(ArticleContent.imageDestinations(in: "no images").isEmpty)
    }

    @Test func anImageWithoutAltTextIsStillFound() {
        #expect(ArticleContent.imageDestinations(in: "![](attachment:3)").map(\.absoluteString) == ["attachment:3"])
        #expect(ArticleContent.imageDestinations(in: "![][ref]\n\n[ref]: attachment:4").map(\.absoluteString) == ["attachment:4"])
    }

    @Test func attachmentSlotsAreReadInTheirStrictForm() {
        func slot(_ text: String) -> Int? { URL(string: text).flatMap(ArticleContent.attachmentSlot(of:)) }
        #expect(slot("attachment:0") == 0)
        #expect(slot("attachment:12") == 12)
        #expect(slot("attachment:01") == nil)
        #expect(slot("attachment:-1") == nil)
        #expect(slot("attachment:1a") == nil)
        #expect(slot("ATTACHMENT:1") == nil)
        #expect(slot("https://example.com/attachment:1") == nil)
    }

    // MARK: Tags

    @Test func hashtagsComeFromParagraphTextOnly() {
        let body = """
        # Heading #notag

        Intro with #Swift and **bold #strong** and *em #emph* and [link #label](https://example.com) and `code #incode`.

        ```
        #fenced
        ```

        - item with #listed

        > quoted #quoted

        Again #swift and #Pubky today
        """
        #expect(ArticleRules.hashtagLabels(inBody: body) == ["swift", "listed", "quoted", "pubky"],
                "paragraph text, list items and quotes; deduplicated and lower-cased")
        #expect(ArticleRules.hashtagLabels(inBody: "No tags here").isEmpty)
        #expect(ArticleRules.hashtagLabels(inBody: "").isEmpty)
        #expect(ArticleRules.hashtagLabels(inBody: "![alt #notag](attachment:1)").isEmpty, "image alt text")
        #expect(ArticleRules.hashtagLabels(inBody: "a\n#b") == ["b"], "a hashtag on the next line of a paragraph")
        #expect(ArticleRules.hashtagLabels(inBody: "**b**#x") == ["x"], "a text node of its own after emphasis starts at its own start")
    }
}
