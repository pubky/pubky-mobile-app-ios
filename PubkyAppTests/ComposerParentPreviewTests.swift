import Foundation
import Testing
@testable import PubkyApp

private let author = NexusFixtures.author

/// A parent as the feed loaded it, with its attachments hydrated the way `files/by_ids` returns them.
private func parent(
    content: String,
    kind: String = "short",
    attachmentURIs: [String] = [],
    files: [NexusFileDetails] = [],
    reposted: String? = nil
) throws -> TimelinePost {
    let object = NexusFixtures.postJSON(id: "0035Q4D3H1SF0", author: author, content: content, indexedAt: 1_789_530_927_344, kind: kind, attachments: attachmentURIs, reposted: reposted)
    return TimelinePost(post: try JSONDecoder().decode(NexusPost.self, from: NexusFixtures.data(object)), author: nil, attachments: files)
}

private func file(_ id: String, name: String, type: String, size: Int64 = 2_048) throws -> NexusFileDetails {
    var object = NexusFixtures.fileJSON(uri: "pubky://\(author)/pub/pubky.app/files/\(id)", id: id)
    object["name"] = name
    object["content_type"] = type
    object["size"] = size
    return try JSONDecoder().decode(NexusFileDetails.self, from: NexusFixtures.data(object))
}

struct ComposerParentContentTests {
    @Test func anImageOnlyPostShowsItsPictureAndNoPlaceholderText() throws {
        let photo = try file("PHOTO0000001", name: "sunset.png", type: "image/png")
        let content = ComposerParentContent(try parent(content: "", kind: "image", attachmentURIs: [photo.uri], files: [photo]))

        #expect(content.body == .empty, "no stand-in word for the picture: the picture is the content")
        #expect(content.thumbnails == [photo])
        #expect(content.files.isEmpty && content.link == nil)
        #expect(content.unresolvedAttachmentCount == 0)
        #expect(content.spokenSummary == "1 image")
        #expect(!content.spokenSummary.contains("Attachment"))
    }

    @Test func aLinkOnlyPostShowsThePreviewCardForItsLink() throws {
        let content = ComposerParentContent(try parent(content: "youtube.com", kind: "link"))

        #expect(content.body == .text("youtube.com"))
        #expect(content.link?.host == "youtube.com")
        #expect(content.visuals.isEmpty)
        #expect(content.spokenSummary == "youtube.com. Link: youtube.com")
    }

    @Test func aLinkInsideALongerTextIsFoundAsTheFeedFindsIt() throws {
        let content = ComposerParentContent(try parent(content: "Watch this https://youtu.be/dQw4w9WgXcQ and follow #pubky"))
        #expect(content.link?.absoluteString == "https://youtu.be/dQw4w9WgXcQ")
    }

    @Test func aLinkToAnotherPostInPubkyIsNotAPreviewCard() throws {
        // In-app links navigate; the feed card skips them too (`firstExternalURL`).
        let content = ComposerParentContent(try parent(content: "https://pubky.app/post/\(author)/0035Q2WK2N3QG"))
        #expect(content.link == nil)
    }

    @Test func imagesAndVideosSplitFromAudioAndFiles() throws {
        let image = try file("IMAGE0000001", name: "a.png", type: "image/png")
        let video = try file("VIDEO0000001", name: "b.mp4", type: "video/mp4")
        let audio = try file("AUDIO0000001", name: "c.mp3", type: "audio/mpeg")
        let pdf = try file("PDF000000001", name: "d.pdf", type: "application/pdf", size: 1_500_000)
        let content = ComposerParentContent(try parent(content: "Files", attachmentURIs: [image, video, audio, pdf].map(\.uri), files: [image, video, audio, pdf]))

        #expect(content.visuals == [image, video])
        #expect(content.files == [audio, pdf], "audio is a chip too: nothing plays from the composer")
        #expect(content.spokenSummary == "Files. 1 image. 1 video. 2 files")
    }

    @Test func aSingleFileIsNamedForVoiceOver() throws {
        let pdf = try file("PDF000000001", name: "report.pdf", type: "application/pdf")
        let content = ComposerParentContent(try parent(content: "", attachmentURIs: [pdf.uri], files: [pdf]))
        #expect(content.body == .empty)
        #expect(content.spokenSummary == "File: report.pdf")
    }

    @Test func moreThanFourPicturesShowFourAndCountTheRest() throws {
        let pictures = try (1...6).map { try file("IMAGE000000\($0)", name: "\($0).png", type: "image/png") }
        let content = ComposerParentContent(try parent(content: "", attachmentURIs: pictures.map(\.uri), files: pictures))

        #expect(content.thumbnails == Array(pictures.prefix(4)))
        #expect(content.hiddenThumbnailCount == 2)
        #expect(content.spokenSummary == "6 images", "VoiceOver hears all of them")
    }

    @Test func attachmentsNexusHasNotDescribedAreCountedNotHidden() throws {
        let uris = ["pubky://\(author)/pub/pubky.app/files/LATE00000001", "pubky://\(author)/pub/pubky.app/files/LATE00000002"]
        let content = ComposerParentContent(try parent(content: "", kind: "image", attachmentURIs: uris))

        #expect(content.visuals.isEmpty && content.files.isEmpty)
        #expect(content.unresolvedAttachmentCount == 2)
        #expect(content.spokenSummary == "2 attachments")
    }

    @Test func anArticleIsItsTitleAndFirstParagraph() throws {
        let content = ComposerParentContent(try parent(content: NexusFixtures.articleContent, kind: "long"))

        guard case .article(let title, let excerpt) = content.body else { Issue.record("expected an article"); return }
        #expect(title == "Pubky weekly, 7 Sep 2026")
        #expect(excerpt.hasPrefix("Public posts from the last seven days"))
        #expect(content.visuals.isEmpty && content.link == nil, "the article's own link and cover are not repeated")
        #expect(content.spokenSummary.hasPrefix("Article: Pubky weekly, 7 Sep 2026. Public posts"))
    }

    @Test func aCollectionIsItsName() throws {
        let content = ComposerParentContent(try parent(content: NexusFixtures.collectionContent, kind: "collection"))
        #expect(content.body == .collection(name: "Lightning Leaders"))
        #expect(content.spokenSummary == "Collection: Lightning Leaders")
    }

    @Test func aPlainRepostSaysSo() throws {
        let content = ComposerParentContent(try parent(content: "", reposted: "pubky://\(author)/pub/pubky.app/posts/0035Q2WK2N3QG"))
        #expect(content.body == .repost)
        #expect(content.spokenSummary == "Reposted a post")
    }

    @Test func aDeletedPostIsOnlyTheTombstoneMessageWhateverItStillCarries() throws {
        let photo = try file("PHOTO0000001", name: "sunset.png", type: "image/png")
        let content = ComposerParentContent(try parent(content: "[DELETED]", attachmentURIs: [photo.uri], files: [photo]))

        #expect(content.isDeleted)
        #expect(content.visuals.isEmpty && content.files.isEmpty && content.link == nil && content.unresolvedAttachmentCount == 0)
        #expect(content.spokenSummary == "This post has been deleted by its author.")
    }

    @Test func onlyTheExactMarkerIsATombstone() throws {
        #expect(!ComposerParentContent(try parent(content: "[DELETED] by mistake")).isDeleted)
        #expect(!ComposerParentContent(try parent(content: "[deleted]")).isDeleted)
        #expect(!ComposerParentContent(try parent(content: " [DELETED]")).isDeleted)
    }

    @Test func aPreviewIsReadAsWhatTheComposerDoesWithIt() throws {
        var post = try parent(content: "Hello there")
        #expect(ComposerParentContent.spokenLabel("Replying to", for: post) == "Replying to Unnamed: Hello there", "no author loaded, as the parent shows it")
        #expect(ComposerParentContent.spokenRepostLabel(for: post) == "Reposting \(author.shortPubky): Hello there", "the short pubky, as the repost's card shows it")
        post = TimelinePost(post: post.post, author: NexusUserDetails(id: author, name: " Satoshi ", bio: "", image: nil, links: nil, status: nil, indexedAt: 0), attachments: [])
        #expect(ComposerParentContent.spokenLabel("Replying to", for: post) == "Replying to Satoshi: Hello there")
        #expect(ComposerParentContent.spokenRepostLabel(for: post) == "Reposting Satoshi: Hello there")
        #expect(ComposerParentContent.spokenRepostLabel(for: try parent(content: "[DELETED]")) == "This post has been deleted by its author.")
    }

    @Test func aBrokenArticleEnvelopeFallsBackToItsText() throws {
        let content = ComposerParentContent(try parent(content: "not json at all", kind: "long"))
        #expect(content.body == .text("not json at all"))
    }
}
