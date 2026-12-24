package app.pubky.home

import androidx.activity.compose.ReportDrawn
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import app.pubky.R
import app.pubky.bookmarks.LocalBookmarks
import app.pubky.compose.COMPOSE_BUTTON
import app.pubky.compose.ComposeButton
import app.pubky.compose.LocalOwnPosts
import app.pubky.feeds.FeedFormWindow
import app.pubky.feeds.FeedTabsBar
import app.pubky.feeds.SavedFeeds
import app.pubky.feeds.SavedFeedsState
import app.pubky.moderation.LocalProtections
import app.pubky.nexus.FeedFilter
import app.pubky.nexus.FeedReach
import app.pubky.nexus.NexusException
import app.pubky.nexus.NexusReader
import app.pubky.nexus.TimelinePost
import app.pubky.posttext.PostLink
import app.pubky.ui.ListTags
import app.pubky.ui.PubkyButton
import app.pubky.ui.PubkyButtonSize
import app.pubky.ui.PubkyButtonVariant
import app.pubky.ui.TestTags
import app.pubky.ui.pane
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.Spacing
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch

/**
 * Home with a feed: the iPhone app's `HomeTimelineView` list, its filter drawer and the tabs of the viewer's saved feeds,
 * without the discovery drawer, which comes later. It opens on [reader]'s default stream. The holder is keyed by the viewer,
 * so another account never sees this one's holder or its saved filter and scroll position.
 *
 * What survives what:
 * - Switching bottom-bar destinations and back, and rotation: the holder and its posts (the navigation entry keeps both),
 *   the filter, the chosen saved feed, an open drawer, and the scroll position (saved with the entry). Coming back asks for nothing, except a
 *   page that failed while the last post is on screen: the end showing again asks for it, as iOS's last row does when it
 *   appears.
 * - Process death: the drawer's filter, the chosen feed's id and the scroll anchor (the top post's id and offset), never posts. A chosen
 *   feed is shown again once the saved feeds are known, if it is still among them. The new holder reads the
 *   filter's cached first page again (fresh: no request; stale: shown while it refreshes), and the list returns to the anchor when that page
 *   holds it, else to the top. Later pages are not cached, as on iOS.
 */
@Composable
fun HomeTimelineRoute(
    reader: NexusReader,
    openPost: (PostLink.Post) -> Unit,
    openProfile: (PostLink.Profile) -> Unit,
    modifier: Modifier = Modifier,
    /** Opens the composer for a new post; null, where nothing can be written, shows no "+". */
    compose: (() -> Unit)? = null,
    /** What it opens with; null for the default. */
    filter: FeedFilter? = null,
    /** Null, where none can be read, leaves the drawer's tab alone. */
    savedFeeds: SavedFeeds? = null,
    canEditFeeds: Boolean = false,
) {
    key(reader.viewer) {
        HomeTimelineHost(homeTimelineHolder(reader, filter = filter), reader.viewer, openPost, openProfile, modifier, compose, savedFeeds, canEditFeeds)
    }
}

/** [reader]'s Home holder in [owner], Home's own navigation entry: the one Home shows, or will show. */
@Composable
internal fun homeTimelineHolder(
    reader: NexusReader,
    owner: ViewModelStoreOwner = checkNotNull(LocalViewModelStoreOwner.current),
    filter: FeedFilter? = null,
): HomeTimelineViewModel =
    viewModel(viewModelStoreOwner = owner, key = "home:${reader.viewer}", factory = HomeTimelineViewModel.factory(reader, filter ?: FeedFilter()))

/** The screen over [holder]. Split from [HomeTimelineRoute] so a test can hand it a holder rebuilt from saved state. */
@Composable
internal fun HomeTimelineHost(
    holder: HomeTimelineViewModel,
    viewer: String,
    openPost: (PostLink.Post) -> Unit,
    openProfile: (PostLink.Profile) -> Unit,
    modifier: Modifier = Modifier,
    compose: (() -> Unit)? = null,
    savedFeeds: SavedFeeds? = null,
    canEditFeeds: Boolean = false,
) {
    val state by holder.state.collectAsStateWithLifecycle()
    val saved = savedFeeds?.state?.collectAsStateWithLifecycle()?.value ?: NO_FEEDS
    LaunchedEffect(savedFeeds) { savedFeeds?.onAppear() }
    LaunchedEffect(holder, saved) {
        holder.follow(saved)
        saved.written?.let { savedFeeds?.hasShown(it) }
    }
    var showsFilters by rememberSaveable { mutableStateOf(false) }
    val filtersButton = remember { FocusRequester() }
    // iOS's `scrollToTopRequest`. Kept for nobody: a tap while no post is shown is not made up for later.
    val toTop = remember { MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST) }
    Column(modifier = modifier.fillMaxSize().testTag(TestTags.SCREEN_HOME).pane(stringResource(R.string.destination_home))) {
        HomeTopBar(openFilters = { showsFilters = true }, filtersButton, scrollToTop = { toTop.tryEmit(Unit) })
        FeedTabsBar(state.drawerFilter.reach, saved.feeds, state.feedId, edit = savedFeeds?.takeIf { canEditFeeds }?.let { it::edit }, holder::select)
        Box(Modifier.fillMaxSize()) {
            TimelineList(
                holder = holder,
                viewer = viewer,
                tags = TestTags.HOME,
                emptyTitle = stringResource(R.string.home_empty_title),
                emptyDetail = stringResource(state.filter.reach.emptyDetailRes),
                openPost = openPost,
                openProfile = openProfile,
                // The end of what scrolls comes clear of the "+".
                endSpace = if (compose != null) COMPOSE_BUTTON + Spacing.s3 else 0.dp,
                toTop = toTop,
            )
            if (compose != null) ComposeButton(compose, Modifier.align(Alignment.BottomEnd).padding(end = Spacing.s3))
        }
    }
    savedFeeds?.form?.let { FeedFormWindow(it, close = savedFeeds::closeForm) }
    // A choice applies at once and leaves the drawer open, as on iOS.
    FilterDrawer(
        isOpen = showsFilters,
        filter = state.drawerFilter,
        change = holder::change,
        close = { showsFilters = false },
        onClosed = { filtersButton.requestFocus() },
    )
}

/**
 * iOS's navbar: the filters button, then the app's name, which stands in for the logo and names the screen for TalkBack's
 * headings. The discovery button on the other side comes with its drawer. Hot has the same bar.
 *
 * With [scrollToTop] the name is a button, as the logo is on iOS's Home; Hot's logo is none.
 */
@Composable
internal fun HomeTopBar(
    openFilters: () -> Unit,
    filtersButton: FocusRequester,
    buttonTag: String = TestTags.HOME_FILTERS_BUTTON,
    scrollToTop: (() -> Unit)? = null,
) {
    val opens = stringResource(R.string.home_filters_open)
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.s1)) {
        IconButton(
            onClick = openFilters,
            modifier = Modifier
                .testTag(buttonTag)
                .focusRequester(filtersButton)
                // What activating it does; the action itself is the button's.
                .semantics { onClick(label = opens, action = null) },
        ) {
            Icon(painterResource(R.drawable.ic_sliders_horizontal), stringResource(R.string.home_filters), tint = PubkyColors.Foreground)
        }
        Text(
            text = stringResource(R.string.app_name),
            style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
            textAlign = TextAlign.Center,
            // The button's width on the other side too, so the name is centred on the screen.
            modifier = Modifier
                .weight(1f)
                .padding(end = 48.dp)
                .then(if (scrollToTop != null) Modifier.titleButton(scrollToTop) else Modifier)
                .padding(vertical = Spacing.s3)
                .testTag(TestTags.TOP_BAR_TITLE)
                .semantics { heading() },
        )
    }
}

/** As wide as the name and a little more, so that a touch beside it does nothing. */
@Composable
private fun Modifier.titleButton(scrollToTop: () -> Unit): Modifier = wrapContentWidth()
    .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
    .clip(CircleShape)
    .clickable(onClickLabel = stringResource(R.string.home_title_scroll_to_top), role = Role.Button, onClick = scrollToTop)
    .padding(horizontal = Spacing.s3)

/** Where none can be read there are none. */
private val NO_FEEDS = SavedFeedsState(phase = SavedFeedsState.Phase.LOADED)

/** iOS `PostListView.defaultEmptyDetail`. */
private val FeedReach.emptyDetailRes: Int
    get() = when (this) {
        FeedReach.NETWORK -> R.string.home_empty_network
        FeedReach.FOLLOWING -> R.string.home_empty_following
        FeedReach.FRIENDS -> R.string.home_empty_friends
        FeedReach.ME -> R.string.home_empty_me
        FeedReach.ALL -> R.string.home_empty_all
    }

/**
 * The posts of [holder], Home's or a profile's tab (iOS `PostListView`), and their states: loading on first show, the
 * return to a saved position after process death, and the recording of the position for the next one. Posts by authors the viewer
 * muted are left out, and what the viewer has just published, deleted, saved or removed is as they left it ([VisibleFeed]).
 */
@Composable
internal fun TimelineList(
    holder: HomeTimelineViewModel,
    viewer: String,
    tags: ListTags,
    emptyTitle: String,
    emptyDetail: String,
    openPost: (PostLink.Post) -> Unit,
    openProfile: (PostLink.Profile) -> Unit,
    /** Kept free under the end of what scrolls. */
    endSpace: Dp = 0.dp,
    /** Each scrolls the posts, when there are any, to their top. */
    toTop: Flow<Unit>? = null,
) {
    val state by holder.state.collectAsStateWithLifecycle()
    LaunchedEffect(holder) { holder.onAppear() }
    // Another filter's list starts from its own top, with nothing of the one before it: no position, no pull. Keyed by a
    // string because a filter's hash differs between processes, and the key is part of where the position is saved.
    key(state.filter.cacheKeyComponent) {
        ShownList(holder, state, viewer, tags, emptyTitle, emptyDetail, openPost, openProfile, endSpace, toTop)
    }
}

/** The list of one filter. */
@Composable
private fun ShownList(
    holder: HomeTimelineViewModel,
    state: HomeTimelineState,
    viewer: String,
    tags: ListTags,
    emptyTitle: String,
    emptyDetail: String,
    openPost: (PostLink.Post) -> Unit,
    openProfile: (PostLink.Profile) -> Unit,
    endSpace: Dp,
    toTop: Flow<Unit>?,
) {
    val filter = state.filter
    val listState = rememberLazyListState()
    val muted = LocalProtections.current.mutedAuthors
    val own = LocalOwnPosts.current
    val bookmarks = LocalBookmarks.current
    val onTop = (if (filter.bookmarks) bookmarks?.onTop(filter, state.posts) else own?.published?.onTop(filter, state.posts)).orEmpty()
    val removed = own?.deleted?.removedIds.orEmpty() + bookmarks?.hidden(filter, state.posts).orEmpty()
    val visible = remember(state, muted, onTop, removed) { VisibleFeed(state, muted, onTop, removed) }
    LaunchedEffect(own, state.posts) { own?.reconcile(state.posts) }

    // Past a hidden last post, page by page, until one that shows ends the list or Nexus has no more. Also when a mute
    // arrives that hides the last post.
    LaunchedEffect(holder, state.generation, state.consumed, visible.endsHidden) {
        if (visible.endsHidden) holder.loadMore()
    }

    // Until the list has returned to a saved position (or found its post gone), what it shows is not where the reader
    // was: the loading state, a failed first load, the top of a list before the return. Nothing is recorded until then.
    var restorationSettled by remember(holder) { mutableStateOf(holder.restoredAnchor == null) }

    // Records the post at the top for a rebuild after process death, once a post is laid out.
    LaunchedEffect(holder, listState) {
        snapshotFlow { if (restorationSettled) anchorOf(listState) else null }
            .filterNotNull()
            .distinctUntilChanged()
            .collect { holder.onScrolled(it, of = filter) }
    }
    // After process death, once the first list shows: back to the anchor if it is there, else the top.
    LaunchedEffect(holder, state.generation, visible.posts.isEmpty()) {
        val anchor = holder.restoredAnchor
        if (anchor == null) {
            // Also when the feed it was in is gone, and the drawer's own list is shown in its place.
            restorationSettled = true
            return@LaunchedEffect
        }
        if (state.phase != LoadPhase.Loaded || visible.posts.isEmpty()) return@LaunchedEffect
        val index = visible.posts.indexOfFirst { it.id == anchor.postId }
        val leading = if (state.lastError != null) 1 else 0
        // Measures the list at once, so recording starts from the position returned to.
        if (index >= 0) listState.scrollToItem(index + leading, anchor.offset) else listState.scrollToItem(0)
        holder.consumeRestoredAnchor()
        restorationSettled = true
    }

    when (val phase = state.phase) {
        LoadPhase.Idle, LoadPhase.Loading -> Loading(tags)
        is LoadPhase.Failed -> FailedFirstLoad(phase.error, tags, endSpace) { holder.retry() }
        LoadPhase.Loaded -> when (val body = visible.body) {
            VisibleFeed.Body.Posts -> PostList(holder, state, visible.posts, onTop.firstOrNull()?.id, listState, viewer, tags, openPost, openProfile, endSpace, toTop)
            VisibleFeed.Body.Empty -> EmptyList(emptyTitle, emptyDetail, tags, endSpace)
            VisibleFeed.Body.AllMuted -> EmptyList(emptyTitle, stringResource(R.string.home_empty_muted), tags, endSpace)
            is VisibleFeed.Body.PagingFailed -> FailedFirstLoad(body.error, tags, endSpace) { holder.loadMore() }
            VisibleFeed.Body.Paging -> Loading(tags)
        }
    }
}

@Composable
private fun PostList(
    holder: HomeTimelineViewModel,
    state: HomeTimelineState,
    /** Those of [state] that are shown. */
    posts: List<TimelinePost>,
    /** The newest post the viewer has just published, if Nexus has not listed it yet. */
    newestOwn: String?,
    listState: LazyListState,
    viewer: String,
    tags: ListTags,
    openPost: (PostLink.Post) -> Unit,
    openProfile: (PostLink.Profile) -> Unit,
    endSpace: Dp,
    toTop: Flow<Unit>?,
) {
    // A new list, a post of the viewer's own, or a refresh error row, arriving while the very top is shown keeps the very top, so what a refresh
    // brought, or why it failed, is seen (the list keeps its offset, as iOS's does). Anywhere else the post at the top
    // stays in place when the new list holds it, which is the lazy list's own rule (it follows the row's key); a refresh
    // replaces the list with its first page, so a post further down is no longer there to keep. Runs before the change
    // is measured, so the position read is the one the old rows were shown at.
    val seen = remember { SeenTop(state.generation, state.lastError, newestOwn) }
    SideEffect {
        if (seen.generation != state.generation || seen.error !== state.lastError || seen.newestOwn != newestOwn) {
            seen.generation = state.generation
            seen.newestOwn = newestOwn
            seen.error = state.lastError
            if (listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset == 0) listState.requestScrollToItem(0)
        }
    }

    val loadMore: () -> Unit = { holder.loadMore() }
    LoadMoreAtEnd(listState, state.generation, posts.lastOrNull()?.id, state.consumed, loadMore)
    // The latest alone, each in a job of its own: the reader's finger ends the scroll, not the wait for the next tap.
    LaunchedEffect(listState, toTop) { toTop?.collectLatest { listState.animateToTop() } }

    // Only a list with posts gets here: what a launch's time to full display is measured to.
    ReportDrawn()
    val now = remember(state.generation, state.posts.size, newestOwn) { System.currentTimeMillis() }
    RefreshableList(refresh = { holder.refresh().join() }) { refreshAction ->
        LazyColumn(
            state = listState,
            contentPadding = PaddingValues(start = Spacing.s4, top = 6.dp, end = Spacing.s4, bottom = 6.dp + endSpace),
            verticalArrangement = Arrangement.spacedBy(Spacing.s3),
            modifier = Modifier
                .fillMaxSize()
                .testTag(tags.list)
                .semantics { customActions = listOf(refreshAction) },
        ) {
            state.lastError?.let { error ->
                item(key = RowKey.RefreshError, contentType = RowKey.RefreshError) {
                    Text(
                        text = stringResource(messageFor(error)),
                        style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 20.sp),
                        color = PubkyColors.MutedForeground,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag(tags.refreshError)
                            .semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
            }
            items(posts, key = { it.id }, contentType = { RowKey.Post }) { post ->
                PostCard(post = post, viewer = viewer, now = now, mentionNames = holder.mentionNames, openPost = openPost, openProfile = openProfile)
            }
            pagingRow(state.isLoadingMore, state.pagingError != null, tags, loadMore)
        }
    }
}

/**
 * To the first row, animated over the last rows only. Compose's own animation would go through up to a hundred on the way, and ask for their
 * pictures.
 */
private suspend fun LazyListState.animateToTop() {
    if (firstVisibleItemIndex > ROWS_ANIMATED) scrollToItem(ROWS_ANIMATED)
    animateScrollToItem(0)
}

private const val ROWS_ANIMATED = 3

/**
 * A list that can be pulled to [refresh], and the same refresh as an accessibility action for [list] to offer: pulling is
 * a gesture TalkBack cannot make. The pull's indicator shows while the pull's own refresh runs, as iOS's `refreshable` does;
 * a refresh of a stale cache runs without it.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RefreshableList(refresh: suspend () -> Unit, modifier: Modifier = Modifier, list: @Composable (refreshAction: CustomAccessibilityAction) -> Unit) {
    val scope = rememberCoroutineScope()
    var pulling by remember { mutableStateOf(false) }
    val pull: () -> Unit = {
        if (!pulling) {
            pulling = true
            scope.launch {
                try {
                    refresh()
                } finally {
                    pulling = false
                }
            }
        }
    }
    val refreshLabel = stringResource(R.string.home_refresh_action)
    val pullState = rememberPullToRefreshState()
    PullToRefreshBox(
        isRefreshing = pulling,
        onRefresh = pull,
        modifier = modifier.fillMaxSize(),
        state = pullState,
        // Material's own, in the colour of the app's other spinners.
        indicator = {
            PullToRefreshDefaults.Indicator(
                state = pullState,
                isRefreshing = pulling,
                modifier = Modifier.align(Alignment.TopCenter),
                color = PubkyColors.Brand,
            )
        },
    ) {
        list(CustomAccessibilityAction(refreshLabel) { pull(); true })
    }
}

/**
 * Asks for the next page when the last row of a list, [lastKey], is on screen, by the screen and not by a row: a row leaving
 * the composition cannot take its page with it. One ask per list ([generation]) and [progress], how far Nexus has been read:
 * it moves on with a page that adds no row too, so the page after that one is asked for while the end stays on screen. A page
 * that failed moves nothing, and is asked for again by its retry row or when the end comes back.
 */
@Composable
internal fun LoadMoreAtEnd(listState: LazyListState, generation: Int, lastKey: String?, progress: Int, loadMore: () -> Unit) {
    val latest by rememberUpdatedState(Triple(generation, lastKey, progress))
    val ask by rememberUpdatedState(loadMore)
    LaunchedEffect(listState) {
        snapshotFlow {
            val (list, last, reached) = latest
            val shown = last != null && listState.layoutInfo.visibleItemsInfo.any { it.key == last }
            if (shown) list to reached else null
        }
            .distinctUntilChanged()
            .filterNotNull()
            .collect { ask() }
    }
}

/** The spinner or the retry at the end of a list that pages. */
internal fun LazyListScope.pagingRow(loading: Boolean, failed: Boolean, tags: ListTags, loadMore: () -> Unit) {
    if (loading) {
        item(key = RowKey.Paging, contentType = RowKey.Paging) { SpinnerRow(Modifier.testTag(tags.pagingSpinner)) }
    } else if (failed) {
        item(key = RowKey.PagingError, contentType = RowKey.PagingError) {
            PagingRetryRow(loadMore, retryTag = tags.pagingRetry, modifier = Modifier.testTag(tags.pagingError))
        }
    }
}

/** A spinner on a row of its own, for a part of a list that is loading. */
@Composable
internal fun SpinnerRow(modifier: Modifier = Modifier) {
    Box(contentAlignment = Alignment.Center, modifier = modifier.fillMaxWidth().padding(vertical = Spacing.s3)) {
        CircularProgressIndicator(color = PubkyColors.Brand)
    }
}

/** iOS `PagingRetryRow`: the list is not over; the button asks again (so does the end coming back into view). */
@Composable
internal fun PagingRetryRow(retry: () -> Unit, retryTag: String, modifier: Modifier = Modifier) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(Spacing.s2),
        modifier = modifier.fillMaxWidth().padding(vertical = Spacing.s3),
    ) {
        Text(
            text = stringResource(R.string.home_paging_failed),
            style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 20.sp),
            color = PubkyColors.MutedForeground,
            textAlign = TextAlign.Center,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
        PubkyButton(
            text = stringResource(R.string.home_paging_retry),
            onClick = retry,
            variant = PubkyButtonVariant.Outline,
            size = PubkyButtonSize.Small,
            fullWidth = false,
            modifier = Modifier.testTag(retryTag),
        )
    }
}

/** A centred column that scrolls when a large font makes it taller than the screen, so nothing is clipped. */
@Composable
internal fun CentredState(tag: String, endSpace: Dp = 0.dp, content: @Composable () -> Unit) {
    BoxWithConstraints(modifier = Modifier.fillMaxSize().testTag(tag)) {
        Column(
            modifier = Modifier
                .verticalScroll(rememberScrollState())
                .heightIn(min = maxHeight)
                .fillMaxWidth()
                .padding(start = Spacing.s8, end = Spacing.s8, bottom = endSpace),
            verticalArrangement = Arrangement.spacedBy(Spacing.s3, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) { content() }
    }
}

@Composable
private fun Loading(tags: ListTags) {
    CentredState(tags.loading) {
        CircularProgressIndicator(color = PubkyColors.Brand)
        Text(
            text = stringResource(R.string.home_loading),
            style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 20.sp),
            color = PubkyColors.MutedForeground,
            textAlign = TextAlign.Center,
        )
    }
}

/** A list that loaded with nothing in it (iOS `PostListView`'s and `UserListView`'s empty state). */
@Composable
internal fun EmptyList(title: String, detail: String, tags: ListTags, endSpace: Dp = 0.dp) {
    CentredState(tags.empty, endSpace) {
        Text(
            text = title,
            style = MaterialTheme.typography.headlineLarge,
            textAlign = TextAlign.Center,
            modifier = Modifier.semantics { heading() },
        )
        Text(
            text = detail,
            style = MaterialTheme.typography.bodyLarge,
            color = PubkyColors.MutedForeground,
            textAlign = TextAlign.Center,
        )
    }
}

/** iOS `FeedErrorView`: the first load failed with nothing cached. */
@Composable
internal fun FailedFirstLoad(error: NexusException, tags: ListTags, endSpace: Dp = 0.dp, retry: () -> Unit) {
    CentredState(tags.error, endSpace) {
        Icon(
            painter = painterResource(R.drawable.ic_triangle_alert),
            contentDescription = null,
            tint = PubkyColors.MutedForeground,
            modifier = Modifier.size(36.dp),
        )
        Text(
            text = stringResource(messageFor(error)),
            style = MaterialTheme.typography.bodyLarge,
            color = PubkyColors.MutedForeground,
            textAlign = TextAlign.Center,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
        PubkyButton(
            text = stringResource(R.string.home_retry),
            onClick = retry,
            variant = PubkyButtonVariant.Secondary,
            fullWidth = false,
            modifier = Modifier.testTag(tags.retry),
        )
    }
}

/** What a failed request says (iOS `PostListView.message(for:)`). */
fun messageFor(error: NexusException): Int = when (error) {
    is NexusException.Network -> R.string.error_network
    is NexusException.NotFound -> R.string.error_not_found
    is NexusException.BadStatus, is NexusException.Decoding, is NexusException.Encoding, is NexusException.Cancelled ->
        R.string.error_generic
}

/** The first post (or other row keyed by a String) on screen and how far it is scrolled past; null when no post is on screen. */
internal fun anchorOf(listState: LazyListState): ScrollAnchor? {
    val visible = listState.layoutInfo.visibleItemsInfo
    val first = visible.firstOrNull { it.index == listState.firstVisibleItemIndex }
    (first?.key as? String)?.let { return ScrollAnchor(it, listState.firstVisibleItemScrollOffset) }
    // The refresh error row is on top: the first post under it, from its own top.
    val post = visible.firstOrNull { it.key is String } ?: return null
    return ScrollAnchor(post.key as String, 0)
}

/** The list generation, refresh error and newest post of the viewer's own [PostList] last saw; not state, as reading or writing it must not recompose. */
private class SeenTop(var generation: Int, var error: NexusException?, var newestOwn: String?)

/** Keys and content types of the rows that are not posts (posts are keyed by their composite id, a String). */
internal enum class RowKey { RefreshError, Post, Paging, PagingError }
