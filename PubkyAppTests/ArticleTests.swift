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

    @Test func excerptIsFirstParagraphWithoutImagesOrHeadings() {
        let body = "![cover](attachment:0)\n\n# Heading\n\nFirst paragraph\nspans lines.\n\nSecond paragraph."
        #expect(ArticleContent(title: "t", body: body).excerpt == "First paragraph spans lines.")
        #expect(ArticleContent(title: "t", body: "").excerpt == "")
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
