import Foundation

/// What a post's text turns into, worked out once per content instead of once per `body` pass: the styled
/// text with its links, hashtags and mentions, the first external link, the article and collection
/// envelopes, and an article's blocks. Every input is part of the key (the content and the resolver that
/// decides which links stay in the app), so a hit is always the value a fresh parse would give.
final class PostRenderCache: Sendable {
    static let shared = PostRenderCache()

    private struct TextKey: Hashable, Sendable {
        let content: String
        let resolver: InAppLinkResolver
    }

    private let text = BoundedCache<TextKey, AttributedString>(costLimit: 400_000)
    private let links = BoundedCache<TextKey, URL?>(costLimit: 400_000)
    private let articles = BoundedCache<String, ArticleContent?>(costLimit: 1_000_000)
    private let collections = BoundedCache<String, CollectionContent?>(costLimit: 200_000)
    private let blocks = BoundedCache<TextKey, [MarkdownBlockItem]>(costLimit: 2_000_000)

    /// Hits and misses per kind of work: a miss is one parse.
    struct Stats: Equatable, Sendable {
        var text: CacheStats
        var links: CacheStats
        var articles: CacheStats
        var collections: CacheStats
        var blocks: CacheStats

        var parses: Int { text.misses + links.misses + articles.misses + collections.misses + blocks.misses }
        var lookups: Int { text.hits + links.hits + articles.hits + collections.hits + blocks.hits }
    }

    var stats: Stats {
        Stats(text: text.stats, links: links.stats, articles: articles.stats, collections: collections.stats, blocks: blocks.stats)
    }

    /// Entries held across every kind; bounded by the cost limits above.
    var entryCount: Int { text.count + links.count + articles.count + collections.count + blocks.count }

    func attributedText(_ content: String, resolver: InAppLinkResolver = .production) -> AttributedString {
        text.value(for: TextKey(content: content, resolver: resolver), cost: content.utf16.count) {
            PostContentParser.attributedString(for: content, resolver: resolver)
        }
    }

    func firstExternalURL(in content: String, resolver: InAppLinkResolver = .production) -> URL? {
        links.value(for: TextKey(content: content, resolver: resolver), cost: content.utf16.count) {
            PostContentParser.firstExternalURL(in: content, resolver: resolver)
        }
    }

    func article(_ raw: String) -> ArticleContent? {
        articles.value(for: raw, cost: raw.utf16.count) { ArticleContent.parse(raw) }
    }

    func collection(_ raw: String) -> CollectionContent? {
        collections.value(for: raw, cost: raw.utf16.count) { CollectionContent.parse(raw) }
    }

    /// An article body as blocks with their identities.
    func blockItems(fromMarkdown markdown: String, resolver: InAppLinkResolver = .production) -> [MarkdownBlockItem] {
        blocks.value(for: TextKey(content: markdown, resolver: resolver), cost: markdown.utf16.count) {
            MarkdownBlockParser.items(from: markdown, resolver: resolver)
        }
    }
}
