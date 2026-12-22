package app.pubky.nexus

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.cancellation.CancellationException

/**
 * One account's reads from Nexus: the [viewer] every request and cache key carries, and the [repository] whose cache
 * belongs to that account. Screens read through [read], which ties the cache to [viewer] ([NexusCache.activate]) once,
 * before the first read, so nothing of another account can be read under this one.
 *
 * The epoch of that activation ([NexusCache.epoch]) is this reader's ownership of the cache. Once the cache has moved on
 * from it (another account activated it, it was wiped at sign-out, or the login ended), or once [close] was called, the reader is closed:
 * - [read] throws [NexusException.Cancelled] before it starts anything;
 * - a fetch [read] runs commits under the reader's epoch, not the one current when the fetch starts, so a fetch that
 *   starts or is still out after the change stores nothing, `user:` keys (shared by every viewer) included;
 * - a result or a failure that comes back after the change is dropped: [read] throws [NexusException.Cancelled] in its
 *   place, so a request that fails late is not told as an error either.
 *
 * A change in the moment after [read] has returned leaves the result with the caller, which shows it to this account's
 * screen only; nothing of it was stored.
 *
 * There is one per login: a screen's state holder is keyed by [viewer] and is replaced with its reader.
 */
class NexusReader(val viewer: String, val repository: NexusRepository) {
    private val activation = Mutex()

    /** The cache's epoch right after this reader activated it; null before. */
    @Volatile
    private var activatedEpoch: Long? = null

    @Volatile
    private var isClosed = false

    /** Whether the login goes on, as far as this reader knows: false for good once it is closed. */
    val isOpen: Boolean get() = !isClosed && activatedEpoch.let { it == null || it == repository.cache.epoch() }

    /** The login has ended; called before the cache's epoch moves on ([NexusCache.endReads]). Also stops a reader that has not read yet, which would otherwise activate the cache for its old account. */
    fun close() {
        isClosed = true
    }

    /**
     * Runs [block] with [repository] and this reader's epoch, which a fetch passes on so that its commit is dropped once
     * the cache has another owner. Returns [block]'s result only when the cache still belongs to this reader afterwards;
     * otherwise, whether [block] returned or failed, and when it no longer did before, throws [NexusException.Cancelled].
     * The caller's own cancellation stays a [CancellationException]. Activation reads local files only.
     */
    suspend fun <T> read(block: suspend (repository: NexusRepository, epoch: Long) -> T): T {
        val epoch = ownership()
        val result = try {
            block(repository, epoch)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw if (owns(epoch)) e else NexusException.Cancelled()
        }
        if (!owns(epoch)) throw NexusException.Cancelled()
        return result
    }

    private fun owns(epoch: Long) = !isClosed && repository.cache.epoch() == epoch

    private suspend fun ownership(): Long = activation.withLock {
        if (isClosed) throw NexusException.Cancelled()
        val cache = repository.cache
        val epoch = activatedEpoch
        when {
            // The epoch this activation left, not one read after it: another account's reader may activate the same
            // cache in between, and its epoch must never become this reader's.
            epoch == null -> {
                val activated = repository.activate(viewer)
                // The login may have ended meanwhile, and the epoch then be the one after its end, which the next login reads
                // under. [close] comes before that epoch, so a reader still open here has one of its own login.
                if (isClosed) throw NexusException.Cancelled()
                activated.also { activatedEpoch = it }
            }
            cache.epoch() != epoch -> throw NexusException.Cancelled()
            else -> epoch
        }
    }
}
