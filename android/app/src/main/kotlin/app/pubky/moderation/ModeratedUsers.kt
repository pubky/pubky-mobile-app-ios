package app.pubky.moderation

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * The people the moderation account flagged (iOS `ModeratedUsers`), so that an avatar, which is drawn from a person's
 * details alone, can be blurred. `NexusRepository` holds the one there is and fills it from every user it decodes; it is saved
 * whole with the account's cache, in the same step as the pages those people are in, and goes with that cache. When it cannot
 * be saved it holds here, and every later fetch tries again (`NexusCache.writeAll`).
 *
 * Snapshot state: an avatar on screen follows a flag that arrives. [restore] and [record] run in the cache's locked step
 * only, so changes never interleave.
 */
class ModeratedUsers {
    var flagged: Set<String> by mutableStateOf(emptySet())
        private set

    /** Starts from what the account's cache holds. */
    internal fun restore(saved: Set<String>) {
        if (saved != flagged) flagged = saved
    }

    /** Notes each person's flag; true when that changed the set. */
    internal fun record(flags: Map<String, Boolean>): Boolean {
        val next = flagged.toMutableSet()
        for ((pubky, isFlagged) in flags) if (isFlagged) next += pubky else next -= pubky
        if (next == flagged) return false
        flagged = next
        return true
    }
}
