package app.pubky.feeds

import androidx.compose.runtime.Immutable
import app.pubky.compose.WriteException
import app.pubky.nexus.LocalFirstRead
import app.pubky.nexus.NexusException
import app.pubky.nexus.NexusPolicy
import app.pubky.nexus.NexusReader
import app.pubky.session.SessionLogin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.builtins.ListSerializer

/** The viewer's saved feeds as far as they are known. */
@Immutable
data class SavedFeedsState(
    /** The oldest first. */
    val feeds: List<CustomFeed> = emptyList(),
    val phase: Phase = Phase.IDLE,
) {
    enum class Phase {
        IDLE,
        LOADING,

        /** [feeds] are the ones there are, as of the last listing. */
        LOADED,

        /** They could not be listed, and none are known from before. */
        FAILED,
    }

    /** Whether waiting would not tell more: a feed that is not in [feeds] is not there, or cannot be shown. */
    val isSettled: Boolean get() = phase == Phase.LOADED || phase == Phase.FAILED

    override fun toString(): String = "SavedFeedsState(<redacted>)"
}

/**
 * One login's saved feeds, which Home's tabs show: the iPhone app's `CustomFeedsModel`. Part of the login's [app.pubky.Feed], and over with
 * it ([end]): whatever answers later is neither shown nor stored.
 *
 * The list is kept where iOS keeps it, in the account's [app.pubky.nexus.NexusCache] and nowhere else, so an explicit sign-out and another
 * account's activation remove it with the rest of that cache. Fresh from there, nothing is asked.
 *
 * It works in [scope], the main thread's, which outlives the activity, and is called on it. So a listing goes on when Home is left, where
 * iOS stops it and begins again.
 */
class SavedFeeds(private val store: SavedFeedsStore, private val reader: NexusReader, scope: CoroutineScope) {
    /** Makes those of a feed, of which there is one for each login. */
    fun interface Factory {
        fun savedFeeds(reader: NexusReader, login: SessionLogin): SavedFeeds
    }

    private val own = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
    private val mutableState = MutableStateFlow(SavedFeedsState())
    val state: StateFlow<SavedFeedsState> = mutableState.asStateFlow()

    private val key = cacheKey(reader.viewer)
    private var loading: Job? = null

    /** The cache can have moved on a moment before [end] is called. */
    private val isOver: Boolean get() = !reader.isOpen

    /** Every change of [state] goes through here. */
    private inline fun change(change: (SavedFeedsState) -> SavedFeedsState) {
        if (!isOver) mutableState.update(change)
    }

    /** Loads them, once; else does nothing. */
    fun onAppear() {
        if (state.value.phase == SavedFeedsState.Phase.IDLE && loading?.isActive != true) loading = own.launch { load() }
    }

    private suspend fun load() {
        val cached = try {
            reader.read { repository, _ -> repository.cache.localFirst(key, FEEDS, NexusPolicy.USER_TTL) }
        } catch (_: NexusException) {
            // The login has ended.
            return
        }
        when (cached) {
            is LocalFirstRead.Fresh -> return change { SavedFeedsState(cached.value, SavedFeedsState.Phase.LOADED) }
            is LocalFirstRead.Stale -> change { SavedFeedsState(cached.value, SavedFeedsState.Phase.LOADED) }
            LocalFirstRead.Miss -> change { it.copy(phase = SavedFeedsState.Phase.LOADING) }
        }
        val listed = try {
            store.list()
        } catch (_: WriteException) {
            // Said nowhere, as on iOS: the tabs known from before stay, or there is the drawer's alone.
            return change { it.copy(phase = if (it.feeds.isEmpty()) SavedFeedsState.Phase.FAILED else SavedFeedsState.Phase.LOADED) }
        }
        change { SavedFeedsState(listed, SavedFeedsState.Phase.LOADED) }
        keep()
    }

    /** Stores what is shown, under the reader's epoch: nothing once the login has ended. */
    private suspend fun keep() {
        try {
            reader.read { repository, epoch -> repository.cache.write(key, FEEDS, state.value.feeds, epoch) }
        } catch (_: NexusException) {
            // The login has ended.
        }
    }

    /** The login has ended. */
    fun end() {
        own.cancel()
        mutableState.value = SavedFeedsState()
    }

    companion object {
        /** iOS's key too. */
        fun cacheKey(viewer: String): String = "feeds:$viewer"

        private val FEEDS = ListSerializer(CustomFeed.serializer())
    }
}
