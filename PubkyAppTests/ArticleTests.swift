import Foundation
import Testing
@testable import PubkyApp

struct ArticleContentTests {
    @Test func parsesTitleAndBodyEnvelope() {
        let article = ArticleContent.parse("{\"title\":\"Pubky weekly\",\"body\":\"Intro.\\n\\n## Loopky\\n\\n- item\"}")
        #expect(article?.title == "Pubky weekly")
        #expect(article?.body.hasPrefix("Intro.") == true)
        #expect(ArticleContent.parse("plain text") == nil)
        #expect(ArticleContent.parse("{\"title\":\"x\"}") == nil, "body is required")
        #expect(ArticleContent.parse("{\"title\":1,\"body\":\"x\"}") == nil, "title must be a string")
    }

    @Test func slotZeroCoverRule() {
        #expect(ArticleContent(title: "t", body: "text ![cover](attachment:1)").referencesSlotZero == false)
        #expect(ArticleContent(title: "t", body: "text ![inline](attachment:0) more").referencesSlotZero)
        #expect(ArticleContent(title: "t", body: "![x][ref]\n\n[ref]: attachment:0").referencesSlotZero)
        #expect(ArticleContent.attachmentReferences(in: "![a](attachment:2) ![b](attachment:10)") == [2, 10])
    }

    @Test func aSlotZeroExampleInCodeKeepsTheCover() {
        let fenced = "How to add an image:\n\n```\n![cover](attachment:0)\n```"
        #expect(ArticleContent(title: "t", body: fenced).referencesSlotZero == false, "an example in a fence is not an image")
        #expect(ArticleContent(title: "t", body: "Write `![cover](attachment:0)` to use it").referencesSlotZero == false, "nor one in a code span")
        #expect(ArticleContent(title: "t", body: "![cover](attachment:0)\n\n```\ncode\n```").referencesSlotZero, "the real thing still counts")
        #expect(ArticleContent.attachmentReferences(in: fenced).isEmpty)
    }

    @Test func anEntityEscapedSlotZeroReferenceCounts() {
        #expect(ArticleContent(title: "t", body: "![x](attachment:&#48;)").referencesSlotZero, "`&#48;` is the 0 the reader renders")
        #expect(ArticleContent(title: "t", body: "![x](attachment:&#49;)").referencesSlotZero == false, "and `&#49;` is slot 1")
        #expect(ArticleContent.attachmentReferences(in: "AT&T has no images").isEmpty)
    }

    @Test func excerptIsFirstParagraphWithoutImagesOrHeadings() {
        let body = "![cover](attachment:0)\n\n# Heading\n\nFirst paragraph\nspans lines.\n\nSecond paragraph."
        #expect(ArticleContent(title: "t", body: body).excerpt == "First paragraph spans lines.")
        #expect(ArticleContent(title: "t", body: "").excerpt == "")
    }

    @Test func v1CoverImageResolvesAndTakesPrecedenceOverSlotZero() throws {
        let endpoints = NexusEndpoints(configuration: .production)
        let owner = NexusFixtures.author
        let hash = "AKSZ57W2RFKHV1EHK007FQQ8TW"
        let coverURI = "pubky://\(owner)/pub/social/v1/files/\(hash).png"
        let raw = #"{"title":"High Time Preference","body":"![inline](attachment:0)\n\nParagraph.","cover_image":"\#(coverURI)"}"#
        let article = try #require(ArticleContent.parse(raw))
        #expect(article.coverImage == coverURI)

        let feed = ArticleCardView.coverURL(attachments: [], article: article, path: { $0.feedOrMain }, endpoints: endpoints, localFile: { _ in nil })
        let main = ArticleCardView.coverURL(attachments: [], article: article, path: { $0.main }, endpoints: endpoints, localFile: { _ in nil })
        #expect(feed?.absoluteString == "https://nexus.pubky.app/v1/static/files/\(owner)/\(hash).png/feed")
        #expect(main?.absoluteString == "https://nexus.pubky.app/v1/static/files/\(owner)/\(hash).png/main")

        let local = URL(fileURLWithPath: "/tmp/cover.png")
        let fromLocal = ArticleCardView.coverURL(attachments: [], article: article, path: { $0.main }, endpoints: endpoints, localFile: { $0 == coverURI ? local : nil })
        #expect(fromLocal == local)

        // A non-image or private cover_image renders no cover and does not fall back to attachments[0].
        let slotZero = try JSONDecoder().decode(NexusFileDetails.self, from: NexusFixtures.data(NexusFixtures.fileJSON()))
        for invalid in ["pubky://\(owner)/priv/social/v1/files/\(hash).png", "pubky://\(owner)/pub/social/v1/files/\(hash).pdf", "not-a-uri"] {
            let bad = ArticleContent(title: "t", body: "body", coverImage: invalid)
            #expect(ArticleCardView.coverURL(attachments: [slotZero], article: bad, path: { $0.feedOrMain }, endpoints: endpoints, localFile: { _ in nil }) == nil)
        }
    }
}

struct MarkdownBlockParserTests {
    private func plain(_ text: AttributedString) -> String { String(text.characters) }

    @Test func splitsHeadingsParagraphsListsQuotesCodeAndRules() {
        let body = """
        Intro paragraph with **bold**.

        ## Loopky

        - first item
        - second item

        1. one
        2. two

        > quoted

        ```
        let x = 1
        ```

        ---

        Tail.
        """
        let blocks = MarkdownBlockParser.blocks(from: body)
        guard blocks.count == 10 else { Issue.record("expected 10 blocks, got \(blocks.count): \(blocks.map(\.id))"); return }
        guard case .paragraph(let intro) = blocks[0] else { Issue.record("expected paragraph"); return }
        #expect(plain(intro) == "Intro paragraph with bold.")
        #expect(intro.runs.contains { $0.inlinePresentationIntent?.contains(.stronglyEmphasized) == true })
        guard case .heading(let level, let heading) = blocks[1] else { Issue.record("expected heading"); return }
        #expect(level == 2 && plain(heading) == "Loopky")
        guard case .listItem(let ordinal, _, let first) = blocks[2] else { Issue.record("expected list item"); return }
        #expect(ordinal == nil && plain(first) == "first item")
        guard case .listItem(let ordered, _, _) = blocks[4] else { Issue.record("expected ordered item"); return }
        #expect(ordered == 1)
        guard case .quote(let quote) = blocks[6] else { Issue.record("expected quote"); return }
        #expect(plain(quote) == "quoted")
        guard case .code(let code) = blocks[7] else { Issue.record("expected code"); return }
        #expect(code == "let x = 1")
        #expect(blocks[8] == .rule)
        guard case .paragraph(let tail) = blocks[9] else { Issue.record("expected paragraph"); return }
        #expect(plain(tail) == "Tail.")
    }

    @Test func inlineImagesBecomeImageBlocks() {
        let blocks = MarkdownBlockParser.blocks(from: "Look:\n\n![Eiffel](attachment:1)\n\nDone.")
        #expect(blocks.contains { if case .image(let url, let alt) = $0 { return url.absoluteString == "attachment:1" && alt == "Eiffel" } else { return false } })
    }

    @Test func markdownLinksAreKeptAndAppLinksRoutedInApp() {
        let pubky = SDKFixtures.pubky
        let blocks = MarkdownBlockParser.blocks(from: "See [pk:gujx](https://pubky.app/profile/\(pubky)) and [docs](https://example.com/docs) and #tag")
        guard case .paragraph(let text) = blocks.first else { Issue.record("expected paragraph"); return }
        let links = text.runs.compactMap { run -> (String, PostLink?)? in
            guard let link = run.link else { return nil }
            return (String(text[run.range].characters), PostLink(url: link))
        }
        #expect(links.count == 3)
        #expect(links[0].0 == "pk:gujx" && links[0].1 == .profile(pubky: pubky))
        #expect(links[1].0 == "docs" && links[1].1 == .external(URL(string: "https://example.com/docs")!))
        #expect(links[2].1 == .tag(label: "tag"))
    }
}

struct ForeignPubkyURITests {
    @Test func uriToAnotherAppIsCompactedWithoutALink() {
        let owner = "3jubjyq4fkh4dq38exrpuo8we6xta8a6rhxnjjzyoo7j4r3f4rjo"
        let content = "Deck: pubky://\(owner)/pub/loopky/decks/fr2026a/manifest.json"
        let attributed = PostContentParser.attributedString(for: content)
        #expect(String(attributed.characters) == "Deck: pubky://3jubj…4rjo/pub/loopky/decks/fr2026a/manifest.json")
        #expect(attributed.runs.allSatisfy { $0.link == nil })
    }
}

struct CollectionContentTests {
    @Test func parsesEnvelopeAndCountsItems() {
        let collection = CollectionContent.parse(NexusFixtures.collectionContent)
        #expect(collection?.name == "Lightning Leaders")
        #expect(collection?.items.count == 2)
        #expect(collection?.description?.hasPrefix("Recent") == true)
        #expect(CollectionContent.parse("{\"description\":\"x\"}") == nil, "name is required")
        #expect(CollectionContent.parse("not json") == nil)
    }

    @Test func parsesV1ObjectItemsAndMixedItems() throws {
        let a = NexusFixtures.author
        let raw = #"{"name":"Mixed","items":[{"uri":"pubky://\#(a)/pub/social/v1/posts/0035A","note":"n"},"pubky://\#(a)/pub/pubky.app/posts/0035B",{"note":"no uri"},7,{"uri":3}],"cover_image":null}"#
        let collection = try #require(CollectionContent.parse(raw))
        #expect(collection.items == ["pubky://\(a)/pub/social/v1/posts/0035A", "pubky://\(a)/pub/pubky.app/posts/0035B"], "notes dropped, anything else skipped")
        #expect(collection.memberIDs == ["\(a):0035A", "\(a):0035B"])
        #expect(collection.coverImage == nil)
    }

    @Test func aV1CoverResolvesThroughTheV1Route() {
        let endpoints = NexusEndpoints(configuration: .production)
        let owner = NexusFixtures.author
        let hash = "AKSZ57W2RFKHV1EHK007FQQ8TW"
        let v1 = CollectionContent(name: "c", description: nil, items: [], coverImage: "pubky://\(owner)/pub/social/v1/files/\(hash).png")
        #expect(v1.coverURL(endpoints: endpoints)?.absoluteString == "https://nexus.pubky.app/v1/static/files/\(owner)/\(hash).png/feed")
        let privateCover = CollectionContent(name: "c", description: nil, items: [], coverImage: "pubky://\(owner)/priv/social/v1/files/\(hash).png")
        #expect(privateCover.coverURL(endpoints: endpoints) == nil)
        let refused = CollectionContent(name: "c", description: nil, items: [], coverImage: "pubky://\(owner)/pub/social/v1/files/\(hash)")
        #expect(refused.coverURL(endpoints: endpoints) == nil)
    }

    @Test func coverImageResolvesHomeserverFileURIsThroughTheCDN() {
        let endpoints = NexusEndpoints(configuration: .production)
        let owner = NexusFixtures.author
        let fromFile = CollectionContent(name: "c", description: nil, items: [], coverImage: "pubky://\(owner)/pub/pubky.app/files/0035ABC")
        #expect(fromFile.coverURL(endpoints: endpoints)?.path.hasSuffix("/files/\(owner)/0035ABC/feed") == true)
        let fromWeb = CollectionContent(name: "c", description: nil, items: [], coverImage: "https://example.com/cover.png")
        #expect(fromWeb.coverURL(endpoints: endpoints)?.absoluteString == "https://example.com/cover.png")
        let junk = CollectionContent(name: "c", description: nil, items: [], coverImage: "pubky://\(owner)/pub/pubky.app/blobs/x")
        #expect(junk.coverURL(endpoints: endpoints) == nil)
        #expect(CollectionContent(name: "c", description: nil, items: [], coverImage: "  ").coverURL(endpoints: endpoints) == nil)
    }
}

struct CollectionItemsTests {
    @Test func postURIsBecomeOrderedUniqueCompositeIDs() {
        let a = NexusFixtures.author
        let ids = NexusRepository.compositeIDs(fromPostURIs: [
            "pubky://\(a)/pub/pubky.app/posts/0035B",
            "pubky://\(a)/pub/pubky.app/posts/0035A",
            "pubky://\(a)/pub/pubky.app/posts/0035B",
            "pubky://\(a)/pub/pubky.app/files/0035X",
            "https://pubky.app/post/\(a)/0035C",
        ])
        #expect(ids == ["\(a):0035B", "\(a):0035A"])
    }

    @MainActor
    @Test func collectionDetailLoadsMembersInEnvelopeOrder() async {
        let http = FakeHTTPClient(NexusFixtures.responder())
        let repo = NexusRepository(client: NexusClient(http: http), endpoints: NexusEndpoints(configuration: .production), cache: .inMemoryOnly())
        let model = PostDetailModel(repository: repo, author: NexusFixtures.author, postID: "0035Q0C0LLECT", viewer: SDKFixtures.pubky)
        await model.onAppear()
        #expect(model.collection?.name == "Lightning Leaders")
        #expect(model.itemsPhase == .loaded)
        #expect(model.items.map(\.details.id) == ["0035Q4D3H1SF0", "0035Q2WK2N3QG"])
        #expect(model.repliesPhase == .idle, "collections list members, not replies")
        let byIDs = http.requests.filter { $0.url?.path.hasSuffix("/posts/by_ids") == true }
        #expect(byIDs.count == 1)
    }
}

struct RepostHydrationTests {
    @Test func repostsCarryTheirHydratedOriginal() async throws {
        let http = FakeHTTPClient(NexusFixtures.responder())
        let repo = NexusRepository(client: NexusClient(http: http), endpoints: NexusEndpoints(configuration: .production), cache: .inMemoryOnly())
        let page = try await repo.fetchTimeline(FeedFilter(reach: .all), viewer: SDKFixtures.pubky, useBootstrap: false)
        let repost = try #require(page.posts.first { $0.details.id == "0035Q0REP0ST0" })
        #expect(repost.isPlainRepost)
        let original = try #require(repost.original)
        #expect(original.post.details.id == "0035Q2WK2N3QG")
        #expect(original.author?.name == "Fixture Author", "the original's author is hydrated")
        #expect(original.attachments.count == 1, "the original's attachments are hydrated")
        #expect(page.posts.first { $0.details.id == "0035Q4D3H1SF0" }?.original == nil)
        #expect(http.requests.filter { $0.url?.path.hasSuffix("/posts/by_ids") == true }.count == 1, "one by_ids call per page")
    }
}

@MainActor
struct ArticleCoverTests {
    private let endpoints = NexusEndpoints(configuration: .production)
    private let viewer = SDKFixtures.pubky
    private let coverID = "0035Q4D3H1SG1"

    private func file(id: String, owner: String, contentType: String? = nil) throws -> NexusFileDetails {
        var object = NexusFixtures.fileJSON(uri: "pubky://\(owner)/pub/pubky.app/files/\(id)", owner: owner, id: id)
        if let contentType { object["content_type"] = contentType }
        return try JSONDecoder().decode(NexusFileDetails.self, from: NexusFixtures.data(object))
    }

    /// The article the viewer published with `coverID`, as `PostCardView` would parse it.
    private func article(_ body: String = "Body") -> ArticleContent {
        ArticleContent(title: "Title", body: body)
    }

    @Test func aFreshArticlesCoverShowsFromItsUploadedFile() throws {
        let cover = try file(id: coverID, owner: viewer)
        let local = URL(fileURLWithPath: "/tmp/uploaded-cover.jpg")
        let localFile: (String) -> URL? = { $0 == cover.uri ? local : nil }

        #expect(ArticleCardView.coverURL(attachments: [cover], article: article(), path: { $0.feedOrMain }, endpoints: endpoints, localFile: localFile) == local, "the card")
        #expect(ArticleCardView.coverURL(attachments: [cover], article: article(), path: { $0.main }, endpoints: endpoints, localFile: localFile) == local, "and the detail")
        #expect(ArticleCardView.coverURL(attachments: [cover], article: article(), path: { $0.feedOrMain }, endpoints: endpoints, localFile: { _ in nil }) == endpoints.fileURL(relativePath: cover.urls.feedOrMain), "without a local copy, the CDN's")
        #expect(ArticleCardView.coverURL(attachments: [cover], article: article("![x](attachment:0)"), path: { $0.feedOrMain }, endpoints: endpoints, localFile: localFile) == nil, "the slot-0 rule still hides it")
    }

    @Test func aFreshArticlesCoverSurvivesNexusListingItBeforeItsFile() async throws {
        let repository = NexusRepository(client: NexusClient(http: FakeHTTPClient(NexusFixtures.responder())), endpoints: endpoints, cache: .inMemoryOnly())
        let model = LocalPostsModel(viewer: viewer, repository: repository)

        let directory = FileManager.default.temporaryDirectory.appending(path: "ArticleCoverTests-\(UUID().uuidString)", directoryHint: .isDirectory)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        let url = directory.appending(path: "cover.jpg")
        try Data(repeating: 1, count: 100).write(to: url)
        let fileURI = "pubky://\(viewer)/pub/pubky.app/files/\(coverID)"
        let upload = UploadedAttachment(
            image: PreparedImage(fileURL: url, fileName: "cover.jpg", contentType: "image/jpeg", byteCount: 100),
            blobURI: "pubky://\(viewer)/pub/pubky.app/blobs/BLOB1",
            fileURI: fileURI,
            blobExistedBefore: false
        )
        let envelope = SocialWriteService.articleJSON(title: "Title", body: "Body")
        let postID = "0035Q4D3H1SF1"
        let post = PreparedPost(
            id: postID,
            path: "/pub/pubky.app/posts/\(postID)",
            url: "pubky://\(viewer)/pub/pubky.app/posts/\(postID)",
            json: "{}",
            content: envelope,
            kind: .long,
            parentURI: nil,
            parentCompositeID: nil,
            tagLabels: [],
            authorPubky: viewer,
            attachments: [fileURI]
        )
        await model.record(post, writtenTags: [], author: nil, attachments: [upload])

        // Nexus lists the article, pointing at its cover, before it has indexed the file record.
        let object = NexusFixtures.postJSON(id: postID, author: viewer, content: envelope, indexedAt: 1_800_000_000_500, kind: "long", attachments: [fileURI])
        let listed = TimelinePost(post: try JSONDecoder().decode(NexusPost.self, from: NexusFixtures.data(object)), author: nil, attachments: [])
        model.reconcile(with: [listed])
        let parsed = try #require(ArticleContent.parse(listed.details.content))

        let shown = ArticleCardView.coverURL(attachments: model.shownAttachments(for: listed), article: parsed, path: { $0.feedOrMain }, endpoints: endpoints, localFile: model.localFileURL(for:))
        #expect(shown == url, "the local file is the cover")
        let before = ArticleCardView.coverURL(attachments: listed.attachments, article: parsed, path: { $0.feedOrMain }, endpoints: endpoints, localFile: model.localFileURL(for:))
        #expect(before == nil, "Nexus's own attachments are empty: no cover to resolve")
    }

    @Test func theCoverRuleIsUnchangedForNexusPosts() throws {
        let cover = try file(id: coverID, owner: SDKFixtures.pubky)
        let other = try file(id: "0035Q4D3H1SG2", owner: SDKFixtures.pubky)
        let video = try file(id: "0035Q4D3H1SG3", owner: SDKFixtures.pubky, contentType: "video/mp4")
        func coverURL(of attachments: [NexusFileDetails], body: String = "Body") -> URL? {
            ArticleCardView.coverURL(attachments: attachments, article: article(body), path: { $0.feedOrMain }, endpoints: endpoints, localFile: { _ in nil })
        }

        #expect(coverURL(of: [cover]) == endpoints.fileURL(relativePath: cover.urls.feedOrMain))
        #expect(coverURL(of: [cover, other]) == endpoints.fileURL(relativePath: cover.urls.feedOrMain), "the first attachment")
        #expect(coverURL(of: []) == nil)
        #expect(coverURL(of: [video, cover]) == nil, "the first attachment must be an image")
        #expect(coverURL(of: [cover], body: "![inline](attachment:0)") == nil, "slot 0 used inline")
        #expect(coverURL(of: [cover], body: "![inline](attachment:1)") != nil, "any other slot leaves the cover")
    }

    @Test func explicitNullCoverImageNeverFallsBackToSlotZero() throws {
        let cover = try file(id: coverID, owner: SDKFixtures.pubky)
        let explicitNull = try #require(ArticleContent.parse(#"{"title":"T","body":"B","cover_image":null}"#))
        #expect(explicitNull.hasCoverImageField)
        #expect(explicitNull.coverImage == nil)
        let resolvedNull = ArticleCardView.coverURL(attachments: [cover], article: explicitNull, path: { $0.feedOrMain }, endpoints: endpoints, localFile: { _ in nil })
        #expect(resolvedNull == nil, "explicit cover_image: null must suppress legacy slot-0 fallback")

        let omitted = try #require(ArticleContent.parse(#"{"title":"T","body":"B"}"#))
        #expect(!omitted.hasCoverImageField)
        let resolvedOmitted = ArticleCardView.coverURL(attachments: [cover], article: omitted, path: { $0.feedOrMain }, endpoints: endpoints, localFile: { _ in nil })
        #expect(resolvedOmitted == endpoints.fileURL(relativePath: cover.urls.feedOrMain), "omitted cover_image keeps 0.x slot-0 fallback")

        let v1URI = "pubky://\(viewer)/pub/social/v1/files/AKSZ57W2RFKHV1EHK007FQQ8TW.png"
        let explicitV1 = try #require(ArticleContent.parse(#"{"title":"T","body":"B","cover_image":"\#(v1URI)"}"#))
        let resolvedV1 = ArticleCardView.coverURL(attachments: [], article: explicitV1, path: { $0.feedOrMain }, endpoints: endpoints, localFile: { _ in nil })
        #expect(resolvedV1 != nil, "v1 cover_image resolves directly without needing a 0.x file record")
    }
}
