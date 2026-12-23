package app.pubky.collections

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import app.pubky.nexus.LocalFirstRead
import app.pubky.nexus.NexusException
import app.pubky.nexus.NexusReader
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** What the Collections destination shows: iOS `CollectionsModel`. One belongs to one account ([reader]) and lives in the destination's entry. */
internal class CollectionsViewModel(private val reader: NexusReader) : ViewModel() {
    /** How many bookmarks Nexus counts; null until it said. */
    var bookmarkCount: Long? by mutableStateOf(null)
        private set

    private var loading: Job? = null

    /** Loads what the destination shows, the first time it does. */
    fun onAppear() {
        if (loading == null) refresh()
    }

    fun refresh(): Job {
        loading?.cancel()
        return viewModelScope.launch { loadBookmarkCount() }.also { loading = it }
    }

    /** From the viewer's own profile, fresh from the cache or asked for. A failure keeps the count there is. */
    private suspend fun loadBookmarkCount() {
        val profile = try {
            reader.read { repository, epoch ->
                val cached = repository.cachedUser(reader.viewer, reader.viewer)
                (cached as? LocalFirstRead.Fresh)?.value ?: repository.fetchUser(reader.viewer, reader.viewer, epoch)
            }
        } catch (_: NexusException) {
            return
        }
        bookmarkCount = profile.counts.bookmarks
    }

    companion object {
        fun factory(reader: NexusReader) = viewModelFactory { initializer { CollectionsViewModel(reader) } }
    }
}
