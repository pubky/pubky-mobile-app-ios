package app.pubky.home

import androidx.compose.runtime.Immutable
import app.pubky.nexus.FeedFilter
import app.pubky.nexus.NexusException
import app.pubky.nexus.TimelinePost

/** Where the first load of a list stands (iOS `LoadPhase`). */
sealed interface LoadPhase {
    /** Nothing asked for yet. */
    data object Idle : LoadPhase

    /** No cached posts to show while the first request runs. */
    data object Loading : LoadPhase

    /** [HomeTimelineState.posts] is the list, possibly empty. */
    data object Loaded : LoadPhase

    /** The first request failed and nothing cached could be shown. */
    data class Failed(val error: NexusException) : LoadPhase
}

/**
 * What the Home list shows: the iPhone app's `HomeTimelineModel` properties, as one value.
 *
 * [posts] has unique ids, newest first as Nexus answered. [generation] moves on every time [posts] is replaced by a new
 * list (a load or a refresh landed, the filter changed), not when a page is appended, so the screen can tell a new list from a longer one.
 */
@Immutable
data class HomeTimelineState(
    /** What [posts] lists, or will once it has loaded. */
    val filter: FeedFilter = FeedFilter(),
    /** What the filter drawer is set to: [filter], unless that is a saved feed's, which never changes this one. */
    val drawerFilter: FeedFilter = filter,
    /** The saved feed the reader chose, by its id, since two can have the same filter; null for the drawer's own list. */
    val feedId: String? = null,
    /** After process death: [feedId] was chosen, but what it lists is not known yet, so nothing is loaded. */
    val awaitsFeed: Boolean = false,
    val posts: List<TimelinePost> = emptyList(),
    val phase: LoadPhase = LoadPhase.Idle,
    /** A refresh (stale cache or pull) is running while posts are already shown. */
    val isRefreshing: Boolean = false,
    val isLoadingMore: Boolean = false,
    /** There is nothing older to ask for ([PagingEnd]). */
    val reachedEnd: Boolean = false,
    /**
     * How many posts Nexus has returned for this list so far, repeats and malformed ones included. It moves on with every
     * page, one that adds nothing to [posts] too, so the screen can tell that the next page is another one.
     */
    val consumed: Int = 0,
    /** A refresh failed while posts stayed shown. */
    val lastError: NexusException? = null,
    /** A page failed; the list can still page, and the retry row (or the next ask) tries again. */
    val pagingError: NexusException? = null,
    val generation: Int = 0,
) {
    override fun toString(): String = "HomeTimelineState(<redacted>)"
}

/**
 * The post at the top of the visible part of the list and how far it is scrolled past, in pixels. Saved with the
 * screen's state so that a screen rebuilt after process death can return to the same post when it is shown again.
 */
data class ScrollAnchor(val postId: String, val offset: Int) {
    override fun toString(): String = "ScrollAnchor(<redacted>)"
}

/** What a load that something else cancelled leaves behind when it started from this: not loading, which only a running one is. */
internal fun LoadPhase.unlessLoading(): LoadPhase = if (this == LoadPhase.Loading) LoadPhase.Idle else this
