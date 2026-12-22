package app.pubky.home

import android.os.SystemClock
import app.pubky.nexus.NexusPolicy
import app.pubky.nexus.NexusReader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * The names of the people mentioned in post text, so a mention reads `@name` in place of the short pubky: the iPhone
 * app's `MentionNames`. Post text asks for the pubkys it shows; those asked for in the same moment go out together,
 * through the repository's cache-first `fetchUserDetails` (one `users/by_ids` request for the ones not cached). A
 * looked-up pubky, named or not, is asked for again only after [NexusPolicy.USER_TTL]; after a failure, the next time it
 * is shown.
 *
 * It belongs to one account ([reader]) and is used on the main thread, where [scope] runs. iOS also puts the viewer's own
 * saved name over Nexus's; there is no saved profile on Android until sign-in (M3).
 */
class MentionNames(
    private val reader: NexusReader,
    private val scope: CoroutineScope,
    /** A clock that only moves forward, in milliseconds. */
    private val now: () -> Long = SystemClock::elapsedRealtime,
) {
    private val mutableNames = MutableStateFlow(emptyMap<String, String>())

    /** Pubky to name, for the looked-up people who have one. */
    val names: StateFlow<Map<String, String>> = mutableNames.asStateFlow()

    /** When each pubky was looked up, or asked for while its lookup is pending. */
    private val settled = HashMap<String, Long>()
    private var pending = mutableListOf<String>()
    private var flush: Job? = null

    /** Looks up the names of [pubkys] that were not looked up within the lifetime and are not pending already. */
    fun request(pubkys: Collection<String>) {
        val current = now()
        for (pubky in pubkys) {
            val at = settled[pubky]
            if (at != null && current - at < NexusPolicy.USER_TTL.inWholeMilliseconds) continue
            settled[pubky] = current
            pending += pubky
        }
        if (pending.isEmpty() || flush?.isActive == true) return
        flush = scope.launch {
            delay(GATHER_MILLIS)
            // What is asked for while a lookup runs goes out after it.
            while (pending.isNotEmpty()) {
                val batch = pending
                pending = mutableListOf()
                batch.chunked(BATCH_LIMIT).forEach { lookUp(it) }
            }
        }
    }

    /** Each pubky takes the answer's name or, nameless or not in it, loses the one it had. */
    private suspend fun lookUp(pubkys: List<String>) {
        val found = try {
            reader.read { repository, epoch -> repository.fetchUserDetails(pubkys, reader.viewer, epoch) }
        } catch (_: Exception) {
            // Whatever went wrong, the names are asked for again the next time they are shown, and the batches after
            // this one still go out. Only this scope's own cancellation ends the lookups: a `CancellationException` can
            // also come from inside the read (a timeout there), so the coroutine is asked, not the exception.
            settled -= pubkys.toSet()
            currentCoroutineContext().ensureActive()
            return
        }
        val current = now()
        pubkys.forEach { settled[it] = current }
        val named = pubkys.mapNotNull { pubky -> found[pubky]?.name?.takeIf { it.isNotEmpty() }?.let { pubky to it } }
        mutableNames.value = mutableNames.value - pubkys.toSet() + named
    }

    private companion object {
        /** How long a lookup waits for the rest of the screen's mentions, so they share a request. */
        const val GATHER_MILLIS = 50L

        /** Nexus refuses a `users/by_ids` request with more (web `NEXUS_USERS_BY_IDS_MAX_IDS`). */
        const val BATCH_LIMIT = 100
    }
}
