import SwiftUI
import Testing
import UIKit
@testable import PubkyApp

/// Post text is worked out once per content, not once per `body` pass: a miss is one parse, so the counters say how
/// many parses a scroll costs.
struct PostRenderCacheTests {
    private let content = "Read https://www.github.com/pubky and follow #pubky, **bold** and pk:\(SDKFixtures.pubky)"

    @Test func textIsParsedOncePerContentHoweverOftenItIsRead() {
        let cache = PostRenderCache()
        let first = cache.attributedText(content)
        for _ in 0..<9 { _ = cache.attributedText(content) }
        #expect(cache.stats.text == CacheStats(hits: 9, misses: 1), "ten reads, one parse")
        #expect(first == PostContentParser.attributedString(for: content), "what is remembered is what a parse gives")
        _ = cache.attributedText(content + " more")
        #expect(cache.stats.text.misses == 2, "other content, other parse")
    }

    @Test func theResolverIsPartOfTheKey() {
        let pubky = SDKFixtures.pubky
        let text = "See https://example.test/profile/\(pubky)"
        let production = InAppLinkResolver.production
        let custom = InAppLinkResolver(appHosts: ["example.test"])
        let cache = PostRenderCache()
        let external = cache.attributedText(text, resolver: production)
        let inApp = cache.attributedText(text, resolver: custom)
        #expect(cache.stats.text.misses == 2)
        #expect(external != inApp, "a resolver that knows the host routes the link in the app")
        #expect(inApp == PostContentParser.attributedString(for: text, resolver: custom))
        #expect(external == PostContentParser.attributedString(for: text, resolver: production))
    }

    @Test func linksEnvelopesAndBlocksAreParsedOnce() throws {
        let cache = PostRenderCache()
        let article = NexusFixtures.articleContent
        for _ in 0..<5 {
            #expect(cache.firstExternalURL(in: content)?.host == "www.github.com")
            #expect(cache.article(article)?.title == "Pubky weekly, 7 Sep 2026")
            #expect(cache.collection(NexusFixtures.collectionContent)?.name == "Lightning Leaders")
            #expect(cache.article("plain text") == nil, "not-an-article is remembered too")
        }
        let body = try #require(cache.article(article)).body
        for _ in 0..<5 { _ = cache.blockItems(fromMarkdown: body) }
        let stats = cache.stats
        #expect(stats.links == CacheStats(hits: 4, misses: 1))
        #expect(stats.collections == CacheStats(hits: 4, misses: 1))
        #expect(stats.articles.misses == 2, "the article and the plain text, once each")
        #expect(stats.blocks == CacheStats(hits: 4, misses: 1))
        #expect(cache.blockItems(fromMarkdown: body).map(\.block) == MarkdownBlockParser.blocks(from: body))
    }

    @Test func theCacheStaysWithinItsBudget() {
        let cache = BoundedCache<Int, String>(costLimit: 100)
        for key in 0..<50 { _ = cache.value(for: key, cost: 10) { "v\(key)" } }
        #expect(cache.totalCost <= 100)
        #expect(cache.count <= 10)

        // Least recently used goes first: reading key 40 keeps it while older ones are trimmed.
        _ = cache.value(for: 40, cost: 10) { "again" }
        for key in 100..<106 { _ = cache.value(for: key, cost: 10) { "v\(key)" } }
        var made = false
        #expect(cache.value(for: 40, cost: 10) { made = true; return "recomputed" } == "v40")
        #expect(made == false, "the entry read most recently survived")
        #expect(cache.totalCost <= 100)
    }

    @Test func somethingBiggerThanTheBudgetIsNotKept() {
        let cache = BoundedCache<String, String>(costLimit: 10)
        _ = cache.value(for: "small", cost: 5) { "s" }
        #expect(cache.value(for: "huge", cost: 50) { "h" } == "h")
        #expect(cache.count == 1, "it did not push the small entry out")
        var computed = 0
        _ = cache.value(for: "huge", cost: 50) { computed += 1; return "h" }
        #expect(computed == 1, "and is computed again next time")
    }

    /// The card's own text view goes through the cache: re-evaluating its body (here: a new line limit) is a lookup,
    /// not a second parse.
    @MainActor
    @Test func aPostTextViewParsesItsContentOnceAcrossBodyPasses() async {
        let unique = "Render pass \(UUID().uuidString) with #tag and https://example.org/x"
        // A cache of its own: the shared one counts every post text the process renders, other tests' included.
        let cache = PostRenderCache()
        func textView(lineLimit: Int) -> some View {
            PostTextView(content: unique, lineLimit: lineLimit).environment(\.postRenderCache, cache)
        }
        let before = cache.stats.text
        let host = UIHostingController(rootView: textView(lineLimit: 3))
        let window = UIWindow(frame: CGRect(x: 0, y: 0, width: 390, height: 800))
        window.rootViewController = host
        window.makeKeyAndVisible()
        // SwiftUI applies a new root view on the next turn of the run loop.
        func settle() async {
            host.view.layoutIfNeeded()
            try? await Task.sleep(for: .milliseconds(150))
            host.view.layoutIfNeeded()
        }
        await settle()
        host.rootView = textView(lineLimit: 5)
        await settle()
        host.rootView = textView(lineLimit: 7)
        await settle()
        let after = cache.stats.text
        #expect(after.misses - before.misses == 1, "one parse")
        #expect(after.hits - before.hits >= 2, "the later passes were lookups")
        window.isHidden = true
    }
}
