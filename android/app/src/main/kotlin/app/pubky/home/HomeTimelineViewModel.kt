package app.pubky.home

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import app.pubky.feeds.CustomFeed
import app.pubky.feeds.SavedFeedsState
import app.pubky.nexus.FeedFilter
import app.pubky.nexus.FeedKind
import app.pubky.nexus.FeedReach
import app.pubky.nexus.FeedSort
import app.pubky.nexus.LocalFirstRead
import app.pubky.nexus.NexusException
import app.pubky.nexus.NexusPolicy
import app.pubky.nexus.NexusReader
import app.pubky.nexus.TimelinePage
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** How many posts Nexus answered with; for a page cached before that was counted, how many it holds. */
private val TimelinePage.count: Int get() = returned ?: posts.size

/**
 * The Home list: the iPhone app's `HomeTimelineModel` (`PubkyApp/Model/HomeTimelineModel.swift`) driven by a
 * [FeedFilter]: Home's, which the reader changes in the drawer ([change]) or by choosing a saved feed ([select]), or one
 * author's posts, replies or collections on their profile. A local-first first page, a refresh by pull, and paging by the
 * same cursor rules (`indexed_at` for a recent feed, an offset for a popular one).
 *
 * - Another filter empties the list and loads the new one as a first load is: from the cache, then Nexus. What was still
 *   out for the filter before it, a first page or a later one, is dropped: neither its posts nor its failure show.
 * - Fresh cache: shown, no request. Stale cache: shown while it refreshes. Miss: [LoadPhase.Loading]. A first load that
 *   fails with nothing cached is [LoadPhase.Failed] with a retry; a refresh that fails keeps the posts and reports
 *   [HomeTimelineState.lastError].
 * - Every replacement of the list starts a new generation. A page asked for against an earlier list is dropped when it
 *   lands: appended to the new one it would leave a gap (its cursor was the old tail) or repeat what is there. It no
 *   longer holds up paging of the new list, and only the page of the current generation clears the paging flag.
 * - By time, a page starts below the smallest `indexed_at` listed. An edit raises the one a post reports and leaves it in its place, so
 *   the last post's own can be too high, and the smallest can only be too high as well, never too low: posts repeat, none is skipped.
 *   When a full page repeats nothing but listed posts, as where all of them were edited, Nexus is asked where that page ends, and the
 *   next one starts there.
 * - A page keeps only the posts not already listed, so rows stay unique when pages overlap. A short page from Nexus is
 *   the end; so are full pages that add nothing new ([PagingEnd]), which iOS asks for again. A failed page is not.
 * - [loadMore] runs the page in this holder's own scope, never the caller's: a row leaving the composition cannot
 *   cancel a page and stall paging.
 *
 * Everything runs on the main thread ([viewModelScope]), as iOS's model is `@MainActor`; the repository and cache move
 * their own work off it. One holder belongs to one account ([reader]); the screen keys it by the viewer.
 *
 * Saved state holds only the drawer's filter, the id of the chosen saved feed, the [ScrollAnchor] in the list and the viewer
 * they belong to, never posts, nor what a saved feed is called or lists: after process death a new holder reads the filter's
 * cached first page again, a saved feed's once that feed is known ([follow]), and the screen returns to the anchor if that page
 * holds it. Nothing keeps any of it past that: a normal launch starts from the default, as on iOS.
 */
class HomeTimelineViewModel(
    private val reader: NexusReader,
    /** Null where what shows the list saves its own place, as Search. */
    private val savedState: SavedStateHandle?,
    initialFilter: FeedFilter = FeedFilter(),
    /** Reads the addresses of what the viewer saved, for a filter of [FeedFilter.bookmarks]; throws a [NexusException] when it cannot. */
    private val bookmarked: suspend () -> List<String> = { throw NexusException.Network() },
) : ViewModel() {
    private val mutableState = MutableStateFlow(
        restoredFeed().let { HomeTimelineState(filter = restoredFilter(initialFilter), feedId = it, awaitsFeed = it != null) },
    )
    val state: StateFlow<HomeTimelineState> = mutableState.asStateFlow()

    /** What the list shows. */
    val filter: FeedFilter get() = state.value.filter

    /** The names of the people the list's posts mention; it lives as long as the list, across tabs and rotation. */
    val mentionNames = MentionNames(reader, viewModelScope)

    private var loadJob: Job? = null

    /** Which load owns [HomeTimelineState.isRefreshing]: a load another one replaced must not clear it. */
    private var loadToken = 0

    private var end = pagingEnd()

    /** By time, what Nexus has above this is listed; null until a page of repeats made it say so ([lowerPlace]). */
    private var listedDownTo: Long? = null

    /**
     * Where a screen rebuilt from saved state (after process death) should return to, once the list shows; null when
     * there is nothing to return to, it was used, the filter has changed since, or the saved state belongs to another
     * account.
     */
    var restoredAnchor: ScrollAnchor? = readAnchor()
        private set

    /** Loads the list the first time the screen shows; later calls do nothing (iOS `onAppear`). */
    fun onAppear() {
        if (state.value.phase != LoadPhase.Idle || state.value.awaitsFeed || loadJob?.isActive == true) return
        load(force = false)
    }

    /** Shows [newFilter]'s list as the drawer's own; the one already shown changes nothing. */
    fun apply(newFilter: FeedFilter) = show(newFilter, feedId = null, drawerFilter = newFilter)

    /**
     * Shows the drawer's filter with [change] made to it: to the latest one, whatever the screen has drawn so far. What the drawer is
     * set to already changes nothing, also while a saved feed is shown, as on iOS.
     */
    fun change(change: (FeedFilter) -> FeedFilter) {
        val drawerFilter = state.value.drawerFilter
        val changed = change(drawerFilter)
        if (changed != drawerFilter) apply(changed)
    }

    /** Shows what [feed] lists, or with null what the drawer is set to, which stays as it is. */
    fun select(feed: CustomFeed?) = state.value.drawerFilter.let { show(feed?.filter ?: it, feed?.id, it) }

    /**
     * The saved feeds are [saved], as far as they are known. A chosen feed that is not among them gives way to the drawer's own list. One
     * that waited for them after process death is shown, with the place in its list still to return to. A new feed is shown, and an edited one
     * stays chosen, also under another id.
     */
    fun follow(saved: SavedFeedsState) {
        saved.written?.let { if (it.oldId == null || it.oldId == state.value.feedId) select(it.feed) }
        val current = state.value
        if (current.feedId == null || !saved.isSettled) return
        val feed = saved.feeds.firstOrNull { it.id == current.feedId }
        when {
            feed == null -> select(null)
            current.awaitsFeed -> open(feed.filter, feed.id, current.drawerFilter)
        }
    }

    /**
     * Shows [filter]'s list from its top (iOS `apply(filter:feedID:)`). When it is shown already, only what is chosen changes, and the
     * list and the place in it stay.
     */
    private fun show(filter: FeedFilter, feedId: String?, drawerFilter: FeedFilter) {
        val current = state.value
        if (filter == current.filter && !current.awaitsFeed) {
            mutableState.update { it.copy(feedId = feedId, drawerFilter = drawerFilter) }
            saveChoice()
            return
        }
        // The saved position was in the old list.
        restoredAnchor = null
        open(filter, feedId, drawerFilter)
        save(anchor = null)
    }

    /** The new generation is what drops a page still out for the old list, even once the reader has come back to its filter. */
    private fun open(filter: FeedFilter, feedId: String?, drawerFilter: FeedFilter) {
        mutableState.update { HomeTimelineState(filter = filter, drawerFilter = drawerFilter, feedId = feedId, generation = it.generation + 1) }
        end = pagingEnd()
        load(force = false)
    }

    /**
     * Pull to refresh: asks Nexus whatever the cache holds. Its first page replaces the list, as iOS's `replaceList` does:
     * pages loaded before are dropped, and asked for again as the reader pages down. Whether the post being read stays
     * in place is the screen's: it does when the new first page holds it.
     */
    fun refresh(): Job = load(force = true)

    /** The retry of a failed first load. */
    fun retry(): Job = load(force = true)

    /**
     * Asks for the page after the last post, unless one is already being asked for, the list has ended, or there is no
     * loaded list. Returns the page's job, or null when nothing was asked. A failed page is asked again by the next
     * call: the retry row, or the end of the list coming into view again.
     */
    fun loadMore(): Job? {
        val current = state.value
        if (current.isLoadingMore || current.reachedEnd || current.phase != LoadPhase.Loaded || current.posts.isEmpty()) {
            return null
        }
        val requested = current.generation
        val smallest = current.posts.minOf { it.details.indexedAt }
        val before = minOf(smallest, listedDownTo ?: smallest)
        // What Nexus returned, not what was kept: a popularity feed's ranking shifts between requests, and counting only
        // the posts kept would ask for the overlap again.
        val skip = current.consumed
        mutableState.update { it.copy(isLoadingMore = true, pagingError = null) }
        return viewModelScope.launch { loadNextPage(current.filter, requested, before, skip) }
    }

    /**
     * Records the post at the top of the visible list, for [restoredAnchor] after process death. Ignored while a restored
     * anchor is still to be applied: until the screen has returned to it ([consumeRestoredAnchor]), what it shows (the
     * loading state, a failed first load, the top of the list before the return) is not where the reader was, and
     * recording it would lose the saved position at the next process death. Also ignored when it was seen in the list
     * [of] a filter that is no longer shown.
     */
    fun onScrolled(anchor: ScrollAnchor, of: FeedFilter = filter) {
        if (restoredAnchor != null || of != filter) return
        save(anchor)
    }

    /** The screen has used [restoredAnchor] (or found its post missing): it applies once. */
    fun consumeRestoredAnchor() {
        restoredAnchor = null
    }

    /** Everything at once, so that what is saved is always one viewer's, for one list. */
    private fun save(anchor: ScrollAnchor?) {
        if (savedState == null) return
        saveChoice()
        savedState[KEY_POST] = anchor?.postId
        savedState[KEY_OFFSET] = anchor?.offset
    }

    private fun saveChoice() {
        if (savedState == null) return
        val current = state.value
        if (savedState.get<String>(KEY_VIEWER) != reader.viewer) savedState[KEY_POST] = null
        savedState[KEY_VIEWER] = reader.viewer
        savedState[KEY_REACH] = current.drawerFilter.reach.rawValue
        savedState[KEY_SORT] = current.drawerFilter.sort.rawValue
        savedState[KEY_KIND] = current.drawerFilter.kind.rawValue
        savedState[KEY_FEED] = current.feedId
    }

    private fun restoredFeed(): String? =
        if (savedState?.get<String>(KEY_VIEWER) != reader.viewer) null else savedState.get<String>(KEY_FEED)

    /** [initial] with the drawer's choices saved for this viewer, if there are any. */
    private fun restoredFilter(initial: FeedFilter): FeedFilter {
        if (savedState?.get<String>(KEY_VIEWER) != reader.viewer) return initial
        fun saved(key: String): String? = savedState.get<String>(key)
        return initial.copy(
            reach = FeedReach.entries.firstOrNull { it.rawValue == saved(KEY_REACH) } ?: initial.reach,
            sort = FeedSort.entries.firstOrNull { it.rawValue == saved(KEY_SORT) } ?: initial.sort,
            kind = FeedKind.entries.firstOrNull { it.rawValue == saved(KEY_KIND) } ?: initial.kind,
        )
    }

    private fun pagingEnd() = PagingEnd(NexusPolicy.POSTS_PER_PAGE, byOffset = filter.pagesByOffset)

    private fun readAnchor(): ScrollAnchor? {
        // Saved for another account: none of it applies here.
        if (savedState?.get<String>(KEY_VIEWER) != reader.viewer) return null
        val post = savedState.get<String>(KEY_POST) ?: return null
        return ScrollAnchor(post, savedState.get<Int>(KEY_OFFSET) ?: 0)
    }

    // Loading

    private fun load(force: Boolean): Job {
        loadJob?.cancel()
        val token = ++loadToken
        val asked = filter
        val job = viewModelScope.launch { performLoad(asked, force, token) }
        loadJob = job
        return job
    }

    /** Loads [filter]'s first page. Another load, or another filter, cancels this one, and it then changes nothing more. */
    private suspend fun performLoad(filter: FeedFilter, force: Boolean, token: Int) {
        val before = state.value.phase
        try {
            // A pull shows its indicator at once; no cache read comes first.
            if (force) markBusy(showedCache = false)
            if (!force) {
                var showedCache = false
                val cached = reader.read { repository, _ -> repository.cachedTimeline(filter, reader.viewer) }
                currentCoroutineContext().ensureActive()
                when (cached) {
                    is LocalFirstRead.Fresh -> {
                        apply(cached.value)
                        return
                    }
                    is LocalFirstRead.Stale -> {
                        apply(cached.value)
                        showedCache = true
                    }
                    LocalFirstRead.Miss -> Unit
                }
                markBusy(showedCache)
            }
            // Stored, and returned, only while the cache is still this account's ([NexusReader.read]).
            val page = reader.read { repository, epoch ->
                if (filter.bookmarks) repository.fetchBookmarked(filter, bookmarked(), reader.viewer, epoch = epoch) else repository.fetchTimeline(filter, reader.viewer, epoch)
            }
            currentCoroutineContext().ensureActive()
            apply(page)
            mutableState.update { it.copy(lastError = null) }
        } catch (error: NexusException) {
            currentCoroutineContext().ensureActive()
            if (error is NexusException.Cancelled) {
                // The account changed, or something else dropped the request: nothing failed. A list that was loading goes
                // back to what it showed before, or to not loaded, so that appearing again loads it.
                mutableState.update { if (it.phase == LoadPhase.Loading) it.copy(phase = before.unlessLoading()) else it }
                return
            }
            mutableState.update {
                if (it.posts.isEmpty()) it.copy(phase = LoadPhase.Failed(error)) else it.copy(lastError = error)
            }
        } finally {
            if (token == loadToken) mutableState.update { it.copy(isRefreshing = false) }
        }
    }

    /** The first load with nothing shown is [LoadPhase.Loading]; anything else refreshes under the posts. */
    private fun markBusy(showedCache: Boolean) {
        mutableState.update {
            if (it.posts.isEmpty() && !showedCache) it.copy(phase = LoadPhase.Loading) else it.copy(isRefreshing = true)
        }
    }

    private fun apply(page: TimelinePage) {
        val isEnd = end.isFirstPageTheEnd(page.count)
        listedDownTo = null
        mutableState.update {
            it.copy(
                posts = page.posts,
                generation = it.generation + 1,
                isLoadingMore = false,
                pagingError = null,
                reachedEnd = isEnd,
                consumed = page.count,
                phase = LoadPhase.Loaded,
            )
        }
    }

    private suspend fun loadNextPage(filter: FeedFilter, requested: Int, before: Long, skip: Int) {
        try {
            val older = reader.read { repository, epoch ->
                if (filter.bookmarks) repository.fetchBookmarked(filter, bookmarked(), reader.viewer, skip, epoch) else repository.fetchMoreTimeline(filter, reader.viewer, before, skip, epoch)
            }
            // The cursor came from the list as it was when the page was asked for; if a load or another filter has
            // replaced it since, this page does not continue the list on screen.
            if (requested != state.value.generation) return
            val known = state.value.posts.mapTo(HashSet()) { it.id }
            val new = older.posts.filter { it.id !in known }
            if (new.isEmpty() && older.count >= NexusPolicy.POSTS_PER_PAGE && !filter.pagesByOffset) {
                val lower = lowerPlace(filter, before)
                if (requested != state.value.generation) return
                if (lower != null) {
                    listedDownTo = lower
                    return loadNextPage(filter, requested, lower, skip)
                }
            }
            // Counted before malformed and repeated posts are left out: one bad entry in a full page does not end the
            // list, as it does on iOS.
            val isEnd = end.isEnd(returned = older.count, added = new.size)
            mutableState.update {
                it.copy(
                    posts = it.posts + new,
                    reachedEnd = isEnd,
                    consumed = it.consumed + older.count,
                    lastError = null,
                    pagingError = null,
                )
            }
        } catch (error: NexusException) {
            // Something other than this holder cancelled the request: nothing failed. Nor is a failure of a page for
            // a list that has been replaced worth showing.
            if (requested != state.value.generation || error is NexusException.Cancelled) return
            mutableState.update { it.copy(pagingError = error) }
        } finally {
            // Only the page of the current list may clear the flag: after a refresh replaced the list, a newer page may
            // be running and must not be marked finished by this one.
            if (requested == state.value.generation) mutableState.update { it.copy(isLoadingMore = false) }
        }
    }

    /**
     * What to ask for in place of [before], whose page brought nothing new: the page from its last post's place on, that place included, so
     * that a post a deletion has just moved up to it is not skipped. Null when that is no lower: a page or more of posts in one millisecond.
     */
    private suspend fun lowerPlace(filter: FeedFilter, before: Long): Long? =
        reader.read { repository, _ -> repository.lastPlaceInTimeline(filter, reader.viewer, before) }?.let { it + 1 }?.takeIf { it < before }

    companion object {
        private const val KEY_VIEWER = "home.viewer"
        private const val KEY_REACH = "home.reach"
        private const val KEY_SORT = "home.sort"
        private const val KEY_KIND = "home.kind"
        private const val KEY_FEED = "home.feed"
        private const val KEY_POST = "home.anchorPost"
        private const val KEY_OFFSET = "home.anchorOffset"

        /** The holder for [reader]'s list, [filter]'s at first, with the saved state of the screen that owns it. */
        fun factory(reader: NexusReader, filter: FeedFilter = FeedFilter()): ViewModelProvider.Factory = viewModelFactory {
            initializer { HomeTimelineViewModel(reader, createSavedStateHandle(), filter) }
        }

        /** The same for a list of what the viewer saved, whose addresses [bookmarked] reads. */
        fun bookmarksFactory(reader: NexusReader, filter: FeedFilter, bookmarked: suspend () -> List<String>): ViewModelProvider.Factory = viewModelFactory {
            initializer { HomeTimelineViewModel(reader, createSavedStateHandle(), filter, bookmarked) }
        }
    }
}
