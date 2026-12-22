package app.pubky.nexus

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * One account's reads from Nexus: the [viewer] every request and cache key carries, and the [repository] whose cache
 * belongs to that account. Screens read through [activated], which ties the cache to [viewer] ([NexusCache.activate])
 * once, before the first read, so nothing of another account can be read under this one.
 *
 * Once the cache has moved on from the activation (another account activated it, or it was wiped at sign-out), this
 * reader is closed: [activated] throws [NexusException.Cancelled], so a screen left over from the previous account
 * cannot start new fetches into the next account's cache. A fetch that had already started when the cache moved on is
 * dropped by the cache itself ([NexusCache.epoch]). One that starts in the moment between this check and its own start
 * could still store its answer, under this [viewer]'s keys, which the next account never reads and which the next
 * activation for this account wipes, as it belongs to another owner by then.
 *
 * There is one per account: a screen's state holder is keyed by [viewer] and is replaced with its reader.
 */
class NexusReader(val viewer: String, val repository: NexusRepository) {
    private val activation = Mutex()

    /** The cache's epoch right after this reader activated it; null before. */
    private var activatedEpoch: Long? = null

    /** [repository], after its cache has checked its owner against [viewer]. Local files only, no network. */
    suspend fun activated(): NexusRepository {
        activation.withLock {
            val cache = repository.cache
            val epoch = activatedEpoch
            if (epoch == null) {
                cache.activate(viewer)
                activatedEpoch = cache.epoch()
            } else if (cache.epoch() != epoch) {
                throw NexusException.Cancelled()
            }
        }
        return repository
    }
}
