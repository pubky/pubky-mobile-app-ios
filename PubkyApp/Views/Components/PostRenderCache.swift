import Foundation
import os

/// Lookups a cache answered from memory and lookups that had to compute.
struct CacheStats: Equatable, Sendable {
    var hits = 0
    var misses = 0
}

/// A small least-recently-used memo for results that are costly to work out and cheap to keep. Bounded by a
/// total cost the caller assigns (here: the characters of the input) so a long browsing session cannot grow
/// it without limit. Counts hits and misses so a test can tell a parse from a lookup.
final class BoundedCache<Key: Hashable & Sendable, Value: Sendable>: Sendable {
    private struct Entry {
        let value: Value
        let cost: Int
        var lastUsed: UInt64
    }

    private struct State {
        var entries: [Key: Entry] = [:]
        var totalCost = 0
        var clock: UInt64 = 0
        var stats = CacheStats()
    }

    private let costLimit: Int
    private let state = OSAllocatedUnfairLock(initialState: State())

    init(costLimit: Int) {
        self.costLimit = max(1, costLimit)
    }

    var stats: CacheStats { state.withLock { $0.stats } }
    var count: Int { state.withLock { $0.entries.count } }
    var totalCost: Int { state.withLock { $0.totalCost } }

    /// The remembered value for `key`, or `make()` stored under it. `make` runs outside the lock, so two
    /// callers racing on one key may both compute; the results are equal by construction.
    func value(for key: Key, cost: Int, make: () -> Value) -> Value {
        let hit: Value? = state.withLock { state in
            guard var entry = state.entries[key] else {
                state.stats.misses += 1
                return nil
            }
            state.stats.hits += 1
            state.clock += 1
            entry.lastUsed = state.clock
            state.entries[key] = entry
            return entry.value
        }
        if let hit { return hit }

        let made = make()
        let cost = max(1, cost)
        // Something larger than the whole budget would only evict everything else: hand it back uncached.
        guard cost <= costLimit else { return made }
        state.withLock { state in
            if let existing = state.entries[key] { state.totalCost -= existing.cost }
            state.clock += 1
            state.entries[key] = Entry(value: made, cost: cost, lastUsed: state.clock)
            state.totalCost += cost
            evict(&state)
        }
        return made
    }

    func removeAll() {
        state.withLock { state in
            state.entries.removeAll()
            state.totalCost = 0
        }
    }

    /// Drops the least recently used entries down to 90% of the budget, so a full cache is not trimmed on
    /// every insert.
    private func evict(_ state: inout State) {
        guard state.totalCost > costLimit else { return }
        let target = costLimit / 10 * 9
        for (key, entry) in state.entries.sorted(by: { $0.value.lastUsed < $1.value.lastUsed }) {
            guard state.totalCost > target else { break }
            state.entries[key] = nil
            state.totalCost -= entry.cost
        }
    }
}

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
