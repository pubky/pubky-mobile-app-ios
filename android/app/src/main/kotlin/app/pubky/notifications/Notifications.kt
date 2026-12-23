package app.pubky.notifications

import androidx.compose.runtime.Immutable
import app.pubky.home.LoadPhase
import app.pubky.home.unlessLoading
import app.pubky.nexus.LocalFirstRead
import app.pubky.nexus.NexusException
import app.pubky.nexus.NexusPolicy
import app.pubky.nexus.NexusReader
import app.pubky.nexus.NexusUserDetails
import app.pubky.nexus.OffsetPage
import app.pubky.posttext.InAppLinkResolver
import app.pubky.session.SessionLogin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** The viewer's notifications as far as loaded, and until when they have read them. */
@Immutable
data class NotificationsState(
    /** Newest first. */
    val items: List<NexusNotification> = emptyList(),
    val phase: LoadPhase = LoadPhase.Idle,
    val isLoadingMore: Boolean = false,
    /** Nexus has nothing older: its last page was not full. */
    val reachedEnd: Boolean = false,
    /** The last page was full and held nothing new, so the same request would bring it again: nothing pages on by itself. */
    val isStalled: Boolean = false,
    /** A page failed; the retry row, or the next row that asks, tries again. */
    val pagingError: NexusException? = null,
    /** Who did it, by pubky, as far as known. */
    val actors: Map<String, NexusUserDetails> = emptyMap(),
    /** The read mark: what is later is new. */
    val lastSeen: Long = 0,
    /** The mark when the list was first shown in this login, so that what was new then keeps its dot while the badge is gone. */
    val highlightSince: Long? = null,
    /** The one type shown; null shows all. */
    val typeFilter: String? = null,
    /** Moves on with every first page that replaces [items]. */
    val generation: Int = 0,
) {
    val visible: List<NexusNotification> = if (typeFilter == null) items else items.filter { it.body.type == typeFilter }

    /** The badge's number: of what is loaded, as on iOS. */
    val unreadCount: Int get() = items.count { it.timestamp > lastSeen }

    /** Whether [item] has the dot. */
    fun isNew(item: NexusNotification): Boolean = item.timestamp > (highlightSince ?: lastSeen)

    override fun toString(): String = "NotificationsState(<redacted>)"
}

/**
 * One login's notifications: the iPhone app's `NotificationsModel`, which the badge and the list share. Part of the login's
 * [app.pubky.Feed], and over with it ([end]): whatever answers later is neither shown, saved nor written.
 *
 * - The read mark is the later of this device's ([saved]) and the homeserver's ([service]). It only ever moves forward, so it does not
 *   matter in which order answers come in ([advance]).
 * - [markSeen] writes it to the homeserver one write after the other, each only after the mark there was read and is older. What fails
 *   leaves this device's mark, which the next one goes on from.
 * - Unlike iOS, a page asked for before a refresh replaced the list is dropped, as in Android's other lists.
 *
 * It works in [scope], the main thread's, which outlives the activity, and is called on it.
 */
class Notifications(
    private val reader: NexusReader,
    private val service: LastReadService,
    private val saved: LastReadStore.Saved,
    scope: CoroutineScope,
) {
    /** Makes those of a feed, of which there is one for each login. */
    fun interface Factory {
        fun notifications(reader: NexusReader, login: SessionLogin): Notifications
    }

    private val own = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
    private val mutableState = MutableStateFlow(NotificationsState())
    val state: StateFlow<NotificationsState> = mutableState.asStateFlow()

    /** Before it is done nothing is loaded, so nothing is taken for new that was read here before. */
    private val restoring = own.launch(start = CoroutineStart.LAZY) {
        saved.read()?.let { mark -> change { it.copy(lastSeen = maxOf(it.lastSeen, mark)) } }
    }
    private var loading: Job? = null
    private var writing: Job? = null

    /**
     * The latest mark the homeserver answered with. Not [NotificationsState.lastSeen], which is ahead of it while a mark of this device waits to be
     * written: a write must not be left out for one that may still fail.
     */
    private var latestShared = 0L

    /** Whom Nexus was asked for, so that somebody it does not know costs one request. */
    private val requestedActors = mutableSetOf<String>()

    /** The holder can have dropped the login a moment before [end] is called. */
    private val isOver: Boolean get() = !own.isActive || !reader.isOpen || !service.isCurrent

    /** Every change of [state] goes through here. */
    private inline fun change(change: (NotificationsState) -> NotificationsState) {
        if (!isOver) mutableState.update(change)
    }

    /** Loads the first page and the homeserver's mark, once; else does nothing. */
    fun onAppear() {
        if (state.value.phase == LoadPhase.Idle && loading?.isActive != true) open(force = false)
    }

    /** Pull to refresh, and the retry of a failed first load. The list does not wait for the mark. */
    fun refresh(): Job = open(force = true)

    private fun open(force: Boolean): Job {
        syncLastRead()
        loading?.cancel()
        return own.launch {
            restoring.join()
            load(force)
        }.also { loading = it }
    }

    /** Takes over the homeserver's mark when it is later, so that what was read elsewhere is no longer new here. A failure says nothing. */
    fun syncLastRead(): Job = own.launch {
        restoring.join()
        readShared()
    }

    /** Whether the homeserver's mark could be read; [advance] and [latestShared] have it then. */
    private suspend fun readShared(): Boolean = try {
        service.read()?.let { mark ->
            latestShared = maxOf(latestShared, mark)
            advance(mark)
        }
        true
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        false
    }

    /** The only place the mark moves. */
    private fun advance(mark: Long) {
        if (isOver || mark <= state.value.lastSeen) return
        change { it.copy(lastSeen = mark) }
        // Undispatched, so that two are saved in the order they came.
        own.launch(start = CoroutineStart.UNDISPATCHED) { saved.write(mark) }
    }

    /** The list is shown with what is loaded: all of it is read, here at once and then on the homeserver. */
    fun markSeen() {
        val current = state.value
        if (isOver || current.phase != LoadPhase.Loaded) return
        if (current.highlightSince == null) change { it.copy(highlightSince = it.lastSeen) }
        val newest = current.items.maxOfOrNull { it.timestamp } ?: return
        if (newest <= current.lastSeen) return
        advance(newest)
        val previous = writing
        writing = own.launch {
            previous?.join()
            // Another device may have read further, as this answer says or one that overtook it.
            if (!readShared() || latestShared >= newest || isOver) return@launch
            try {
                service.write(newest)
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
            }
        }
    }

    /** Shows one type only, or all for null. Whoever shows the list then calls [fillVisibleRows]. */
    fun filter(type: String?) = change { it.copy(typeFilter = type) }

    private suspend fun load(force: Boolean) {
        val before = state.value.phase
        try {
            if (!force) {
                val cached = reader.read { repository, _ -> repository.cachedNotifications(reader.viewer) }
                cached.valueOrNull?.let(::replace)
                if (cached is LocalFirstRead.Fresh) return loadActors()
            }
            change { if (it.phase == LoadPhase.Loaded) it else it.copy(phase = LoadPhase.Loading) }
            val page = reader.read { repository, epoch -> repository.fetchNotifications(reader.viewer, epoch = epoch) }
            currentCoroutineContext().ensureActive()
            replace(page)
            loadActors()
        } catch (error: NexusException) {
            currentCoroutineContext().ensureActive()
            change {
                when {
                    error is NexusException.Cancelled -> if (it.phase == LoadPhase.Loading) it.copy(phase = before.unlessLoading()) else it
                    it.items.isEmpty() -> it.copy(phase = LoadPhase.Failed(error))
                    else -> it
                }
            }
        }
    }

    private fun replace(page: OffsetPage<NexusNotification>) = change {
        it.copy(
            items = page.items,
            phase = LoadPhase.Loaded,
            isLoadingMore = false,
            reachedEnd = page.isLast,
            isStalled = false,
            pagingError = null,
            generation = it.generation + 1,
        )
    }

    /** [item]'s row is on screen: only the last one shown asks for more. */
    suspend fun loadMoreIfNeeded(item: NexusNotification) {
        if (item.id == state.value.visible.lastOrNull()?.id) loadMore()
    }

    /**
     * To be called when a page has landed and when the filter has changed: asks who the people of the rows shown are, and when the filter
     * shows no row yet, which could ask for more, pages on.
     */
    suspend fun fillVisibleRows() {
        loadActors()
        val current = state.value
        if (current.typeFilter != null && current.visible.isEmpty() && current.items.isNotEmpty()) loadMore()
    }

    /**
     * The next page and, under a filter, the ones after it until one brings a row it shows: no row on screen would ask again. It also
     * stops at the end, at a page that fails or brings nothing new, when the filter changes, and with its caller, whose row or screen has gone; the page under way,
     * which may take a second request ([loadPage]), lands all the same.
     */
    suspend fun loadMore() {
        val start = state.value
        do {
            val current = state.value
            val oldest = current.items.lastOrNull()?.timestamp ?: return
            if (isOver || current.isLoadingMore || current.reachedEnd || current.phase != LoadPhase.Loaded) return
            change { it.copy(isLoadingMore = true, pagingError = null) }
            var grew = false
            own.launch { grew = loadPage(current.generation, oldest) }.join()
            val now = state.value
            val goesOn = grew && now.typeFilter != null && now.typeFilter == start.typeFilter && now.visible.size == start.visible.size
        } while (goesOn)
    }

    private suspend fun fetchFrom(start: Long): OffsetPage<NexusNotification> =
        reader.read { repository, epoch -> repository.fetchNotifications(reader.viewer, start = start, epoch = epoch) }

    private fun unlisted(page: OffsetPage<NexusNotification>): List<NexusNotification> {
        val listed = state.value.items.mapTo(HashSet()) { it.id }
        return page.items.filter { it.id !in listed }
    }

    /** Whether the list grew. */
    private suspend fun loadPage(generation: Int, oldest: Long): Boolean {
        val grew = try {
            // From the oldest one's own time: others of that millisecond may not have fitted on the page before.
            var page = fetchFrom(oldest)
            if (generation != state.value.generation) return false
            var new = unlisted(page)
            if (new.isEmpty() && !page.isLast) {
                // As many of one time as a page holds, which would come again and again.
                page = fetchFrom(oldest - 1)
                if (generation != state.value.generation) return false
                new = unlisted(page)
            }
            // Over at once, before the people are known: the new last row may ask already.
            change { it.copy(items = it.items + new, isLoadingMore = false, reachedEnd = page.isLast, isStalled = new.isEmpty()) }
            new.isNotEmpty()
        } catch (error: NexusException) {
            if (generation == state.value.generation) {
                change { it.copy(isLoadingMore = false, pagingError = error.takeUnless { error is NexusException.Cancelled }) }
            }
            false
        }
        loadActors()
        return grew
    }

    /** One request at most, for the people of the rows shown nobody asked for yet. Without an answer the rows show the start of their keys. */
    private suspend fun loadActors() {
        // One that is no pubky would have the whole request refused.
        val unknown = state.value.visible.mapNotNull { it.actor }.filter { InAppLinkResolver.isPubky(it) && it !in requestedActors }.toSet()
        if (unknown.isEmpty() || isOver) return
        requestedActors += unknown
        try {
            val found = reader.read { repository, epoch -> repository.fetchUserDetails(unknown, reader.viewer, epoch) }
            change { it.copy(actors = it.actors + found) }
        } catch (_: NexusException) {
            requestedActors -= unknown
        }
    }

    /** The login has ended. */
    fun end() {
        own.cancel()
        mutableState.value = NotificationsState()
    }

    private val OffsetPage<NexusNotification>.isLast: Boolean get() = returned < NexusPolicy.NOTIFICATIONS_PER_PAGE
}
