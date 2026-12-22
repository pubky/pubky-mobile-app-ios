package app.pubky.posttext

/** Lookups answered from memory, and lookups that had to compute. */
data class CacheStats(val hits: Int = 0, val misses: Int = 0)

/**
 * A small least-recently-used memo (iOS `BoundedCache`), bounded by a total cost the caller assigns: over [costLimit] the
 * entries used longest ago go, down to 90% of it. Safe from any thread.
 */
class BoundedCache<K : Any, V : Any>(private val costLimit: Int) {
    private class Entry<V>(val value: V, val cost: Int)

    private val entries = LinkedHashMap<K, Entry<V>>(16, 0.75f, true)
    private var hits = 0
    private var misses = 0

    @get:Synchronized
    var totalCost = 0
        private set

    val count: Int @Synchronized get() = entries.size

    val stats: CacheStats @Synchronized get() = CacheStats(hits, misses)

    /**
     * The remembered value for [key], or [make]'s, remembered. [make] runs outside the lock, so two callers racing on one
     * key may both compute. Something bigger than the whole budget is not kept.
     */
    fun value(key: K, cost: Int, make: () -> V): V {
        synchronized(this) {
            entries[key]?.let {
                hits += 1
                return it.value
            }
            misses += 1
        }
        val made = make()
        store(key, made, maxOf(1, cost))
        return made
    }

    @Synchronized
    private fun store(key: K, value: V, cost: Int) {
        if (cost > costLimit) return
        entries.put(key, Entry(value, cost))?.let { totalCost -= it.cost }
        totalCost += cost
        if (totalCost <= costLimit) return
        val oldestFirst = entries.values.iterator()
        while (totalCost > costLimit / 10 * 9 && oldestFirst.hasNext()) {
            totalCost -= oldestFirst.next().cost
            oldestFirst.remove()
        }
    }
}

/**
 * Post text worked out once per content, not once per composition (iOS `PostRenderCache`, its text part). The content
 * and the resolver that decides which links stay in the app are the key, so a hit is what a fresh parse would give.
 */
class PostTextCache(costLimit: Int = COST_LIMIT) {
    private data class Key(val content: String, val resolver: InAppLinkResolver)

    private val texts = BoundedCache<Key, RichText>(costLimit)

    val stats: CacheStats get() = texts.stats

    fun text(content: String, resolver: InAppLinkResolver = InAppLinkResolver.PRODUCTION): RichText =
        texts.value(Key(content, resolver), cost = content.length) { PostContentParser.parse(content, resolver) }

    companion object {
        /** iOS's budget, in characters of content: about 200 posts of the longest length. */
        private const val COST_LIMIT = 400_000

        /** The cache every card shares. */
        val shared = PostTextCache()
    }
}
