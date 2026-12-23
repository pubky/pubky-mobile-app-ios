package app.pubky.compose

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.pubky.nexus.NexusException
import app.pubky.nexus.NexusReader
import app.pubky.nexus.NexusRepository
import app.pubky.nexus.NexusUserDetails
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The people suggested for the mention being typed: iOS's `MentionSearchModel`. What was found stays until the next answer
 * replaces it, and goes at once when the caret leaves the mention. A search that fails finds nobody, without a word.
 *
 * On the main thread, in [scope]. Whatever is typed cancels the search before it, so an answer to older text never arrives.
 */
class MentionSearch(private val reader: NexusReader, private val scope: CoroutineScope) {
    /** The people found, as Nexus orders them: muted ones too, as on iOS and web. */
    var suggestions: List<NexusUserDetails> by mutableStateOf(emptyList())
        private set

    private var search: Job? = null
    private var previous: ComposeRules.Edited? = null

    /** A name nobody's starts with, for as long as more is typed after it. */
    private var emptyName: String? = null

    /** To be told of every change of the text or the caret. */
    fun update(text: String, caret: Int) {
        val current = ComposeRules.Edited(text, caret.coerceIn(0, text.length))
        val last = previous
        if (current == last) return
        if (last == null || !MentionRules.continuesAttempt(last, current)) emptyName = null
        previous = current
        search?.cancel()
        search = null
        val query = MentionRules.query(text, caret)
        if (query == null) {
            suggestions = emptyList()
            return
        }
        search = scope.launch {
            delay(MentionRules.DEBOUNCE_MILLIS)
            suggestions = find(query)
        }
    }

    /** Closes the list, until something else is typed. */
    fun dismiss() {
        search?.cancel()
        search = null
        emptyName = null
        suggestions = emptyList()
    }

    private suspend fun find(query: MentionQuery): List<NexusUserDetails> {
        val ids = coroutineScope {
            val byName = async { query.name?.let { named(it) }.orEmpty() }
            val byId = async { query.id?.let { id -> read { nexus, _ -> nexus.searchUserIdsById(id, MentionRules.USER_LIMIT) } }.orEmpty() }
            (byName.await() + byId.await()).distinct().take(MentionRules.USER_LIMIT)
        }
        if (ids.isEmpty()) return emptyList()
        val people = read { nexus, epoch -> nexus.fetchUserDetails(ids, reader.viewer, epoch) }.orEmpty()
        return ids.mapNotNull(people::get)
    }

    private suspend fun named(prefix: String): List<String> {
        if (emptyName?.let { MentionRules.isWithinEmptyPrefix(prefix, it) } == true) return emptyList()
        val ids = read { nexus, _ -> nexus.searchUserIdsByName(prefix, MentionRules.USER_LIMIT) } ?: return emptyList()
        emptyName = prefix.takeIf { ids.isEmpty() }
        return ids
    }

    /** Null when it failed, or the login has ended. */
    private suspend fun <T> read(ask: suspend (NexusRepository, epoch: Long) -> T): T? = try {
        reader.read(ask)
    } catch (_: NexusException) {
        null
    }
}
