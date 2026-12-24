package app.pubky.feeds

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.pubky.compose.PublishNotice
import app.pubky.compose.WriteException
import app.pubky.nexus.LocalFirstRead
import app.pubky.nexus.NexusException
import app.pubky.nexus.NexusPolicy
import app.pubky.nexus.NexusReader
import app.pubky.session.SessionLogin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.builtins.ListSerializer

/** The viewer's saved feeds as far as they are known. */
@Immutable
data class SavedFeedsState(
    /** The oldest first. */
    val feeds: List<CustomFeed> = emptyList(),
    val phase: Phase = Phase.IDLE,
    /** The feed just written, until Home has shown it. It comes with the change of [feeds], so that no one sees the one without the other. */
    val written: Written? = null,
) {
    /** [feed] as it was stored, new or in the place of the one with the id [oldId]. */
    data class Written(val feed: CustomFeed, val oldId: String?) {
        override fun toString(): String = "Written(<redacted>)"
    }

    enum class Phase {
        IDLE,
        LOADING,

        /** [feeds] are the ones there are, as of the last listing. */
        LOADED,

        /** They could not be listed, and none are known from before: [feeds] has those written since. */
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
 * iOS stops it and begins again. So does a write.
 *
 * A write changes [state] only once the homeserver has taken it. The [form] is a window over Home, so there is one at a time.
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

    /** Moves on with every write the homeserver took. A listing that began before may not have it. */
    private var writes = 0

    /** The form on screen, a rebuilt activity's too. */
    var form: FeedForm? by mutableStateOf(null)
        private set

    /** What was written last, until it is told ([dismiss]). */
    var notice: PublishNotice? by mutableStateOf(null)
        private set

    /** The holder can have dropped the login, and the cache have moved on, a moment before [end] is called. */
    private val isOver: Boolean get() = !own.isActive || !reader.isOpen || !store.isCurrent

    /** Every change of [state] goes through here. */
    private inline fun change(change: (SavedFeedsState) -> SavedFeedsState) {
        if (!isOver) mutableState.update(change)
    }

    /**
     * The cached feeds, looked up once and shown. Null when the login has ended. [record] waits for it, and starts it if need be, so that what is
     * written comes on top of them.
     */
    private val lookup = own.async(start = CoroutineStart.LAZY) {
        val cached = try {
            reader.read { repository, _ -> repository.cache.localFirst(key, FEEDS, NexusPolicy.USER_TTL) }
        } catch (_: NexusException) {
            return@async null
        }
        when (cached) {
            is LocalFirstRead.Fresh -> change { SavedFeedsState(cached.value, SavedFeedsState.Phase.LOADED) }
            is LocalFirstRead.Stale -> change { SavedFeedsState(cached.value, SavedFeedsState.Phase.LOADED) }
            LocalFirstRead.Miss -> change { it.copy(phase = SavedFeedsState.Phase.LOADING) }
        }
        cached
    }

    /** Loads them, once; else does nothing. */
    fun onAppear() {
        if (loading == null) loading = own.launch { load() }
    }

    private suspend fun load() {
        val cached = lookup.await()
        if (cached == null || cached is LocalFirstRead.Fresh) return
        val listed = try {
            listAsWritten()
        } catch (_: WriteException) {
            // Said nowhere, as on iOS: the tabs known from before stay, or there is the drawer's alone.
            return change { it.copy(phase = if (cached is LocalFirstRead.Miss) SavedFeedsState.Phase.FAILED else SavedFeedsState.Phase.LOADED) }
        }
        change { it.copy(feeds = listed, phase = SavedFeedsState.Phase.LOADED) }
        keep()
    }

    /** What the homeserver has. A listing that a write overtook is dropped, and asked for again: it can lack what was written, or have what was deleted. */
    private suspend fun listAsWritten(): List<CustomFeed> {
        while (true) {
            val before = writes
            val listed = store.list()
            if (writes == before) return listed
        }
    }

    /**
     * Stores what is shown, under the reader's epoch: nothing once the login has ended. Nor while the feeds there were are not known, since a
     * part of them would pass for all until the cache asks again.
     */
    private suspend fun keep() {
        if (state.value.phase != SavedFeedsState.Phase.LOADED) return
        try {
            reader.read { repository, epoch -> repository.cache.write(key, FEEDS, state.value.feeds, epoch) }
        } catch (_: NexusException) {
            // The login has ended.
        }
    }

    /** Opens the form of a new feed, or of [feed], unless one is open. */
    fun edit(feed: CustomFeed? = null) {
        if (form == null && !isOver) {
            form = FeedForm(feed, store, own, write = { draft -> written(store.save(draft, feed), feed) }, remove = ::delete)
        }
    }

    /** The user has closed the form. Not while it writes. */
    fun closeForm() {
        if (form?.isWorking != true) form = null
    }

    /**
     * The homeserver has [feed]. By its id, as the files are: under the same one it takes the place of the feed there was, and an edit that moved
     * the file leaves no tab of the [old] one. A new one is the last.
     */
    private suspend fun written(feed: CustomFeed, old: CustomFeed?) = record(if (old == null) PublishNotice.Kind.FEED_CREATED else PublishNotice.Kind.FEED_UPDATED) { state ->
        val others = state.feeds.filter { it.id != old?.id || it.id == feed.id }
        val feeds = if (others.any { it.id == feed.id }) others.map { if (it.id == feed.id) feed else it } else others + feed
        state.copy(feeds = feeds, written = SavedFeedsState.Written(feed, old?.id))
    }

    private suspend fun delete(feed: CustomFeed) {
        store.delete(feed)
        record(PublishNotice.Kind.FEED_DELETED) { state -> state.copy(feeds = state.feeds.filter { it.id != feed.id }) }
    }

    private suspend fun record(kind: PublishNotice.Kind, written: (SavedFeedsState) -> SavedFeedsState) {
        lookup.join()
        if (isOver) return
        writes += 1
        change(written)
        form = null
        notice = PublishNotice(kind, someTagsFailed = false, target = null)
        keep()
    }

    /** Home has shown [written]. */
    fun hasShown(written: SavedFeedsState.Written) = change { if (it.written == written) it.copy(written = null) else it }

    /** [told] goes, unless a newer one has taken its place. */
    fun dismiss(told: PublishNotice) {
        if (notice == told) notice = null
    }

    /** The login has ended: its form closes, and nothing is told any more. */
    fun end() {
        own.cancel()
        form = null
        notice = null
        mutableState.value = SavedFeedsState()
    }

    companion object {
        /** iOS's key too. */
        fun cacheKey(viewer: String): String = "feeds:$viewer"

        private val FEEDS = ListSerializer(CustomFeed.serializer())
    }
}
