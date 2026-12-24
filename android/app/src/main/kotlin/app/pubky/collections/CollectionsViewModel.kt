package app.pubky.collections

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import app.pubky.home.ScrollAnchor
import app.pubky.nexus.LocalFirstRead
import app.pubky.nexus.NexusException
import app.pubky.nexus.NexusReader
import app.pubky.nexus.NexusUser
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * What the Collections destination shows beside its sections, whose lists have Home's holder each (iOS `CollectionsModel`): the viewer, and the
 * place in the list, which saved state keeps for a rebuild after process death as Home's does. One belongs to one account ([reader]).
 */
internal class CollectionsViewModel(private val reader: NexusReader, private val savedState: SavedStateHandle) : ViewModel() {
    /** The viewer's profile, for their picture and Nexus's count of their bookmarks; null until it is there. */
    var profile: NexusUser? by mutableStateOf(null)
        private set

    /** The row a screen rebuilt after process death returns to, until it has ([consumeRestoredAnchor]). */
    var restoredAnchor: ScrollAnchor? = readAnchor()
        private set

    private var loading: Job? = null

    /** Loads the profile, the first time the destination shows. */
    fun onAppear() {
        if (loading == null) refresh()
    }

    fun refresh(): Job {
        loading?.cancel()
        return viewModelScope.launch { loadProfile() }.also { loading = it }
    }

    /** Records the row at the top; ignored until a restored place has been returned to. */
    fun onScrolled(anchor: ScrollAnchor) {
        if (restoredAnchor != null) return
        savedState[KEY_VIEWER] = reader.viewer
        savedState[KEY_ROW] = anchor.postId
        savedState[KEY_OFFSET] = anchor.offset
    }

    fun consumeRestoredAnchor() {
        restoredAnchor = null
    }

    private fun readAnchor(): ScrollAnchor? {
        if (savedState.get<String>(KEY_VIEWER) != reader.viewer) return null
        val row = savedState.get<String>(KEY_ROW) ?: return null
        return ScrollAnchor(row, savedState.get<Int>(KEY_OFFSET) ?: 0)
    }

    /** Fresh from the cache or asked for. A failure keeps what there is. */
    private suspend fun loadProfile() {
        profile = try {
            reader.read { repository, epoch ->
                val cached = repository.cachedUser(reader.viewer, reader.viewer)
                (cached as? LocalFirstRead.Fresh)?.value ?: repository.fetchUser(reader.viewer, reader.viewer, epoch)
            }
        } catch (_: NexusException) {
            return
        }
    }

    companion object {
        private const val KEY_VIEWER = "collections.viewer"
        private const val KEY_ROW = "collections.anchorRow"
        private const val KEY_OFFSET = "collections.anchorOffset"

        fun factory(reader: NexusReader) = viewModelFactory { initializer { CollectionsViewModel(reader, createSavedStateHandle()) } }
    }
}
