package app.pubky.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.pubky.R
import app.pubky.nexus.NexusException
import app.pubky.nexus.NexusReader
import app.pubky.ui.PubkyButton
import app.pubky.ui.PubkyButtonSize
import app.pubky.ui.PubkyButtonVariant
import app.pubky.ui.TestTags
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.Spacing
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch

/**
 * Home with a feed: [reader]'s default stream (the iPhone app's `HomeTimelineView` list, without its filters, drawers and
 * saved-feed tabs, which come later). The holder is keyed by the viewer, so another account never sees this one's
 * holder or its saved scroll position.
 *
 * What survives what:
 * - Switching bottom-bar destinations and back, and rotation: the holder and its posts (the navigation entry keeps both),
 *   and the scroll position (saved with the entry). Coming back asks for nothing, except a page that failed while the
 *   last post is on screen: the end showing again asks for it, as iOS's last row does when it appears.
 * - Process death: the scroll anchor (the top post's id and offset), never posts. The new holder reads the cached first
 *   page again (fresh: no request; stale: shown while it refreshes), and the list returns to the anchor when that page
 *   holds it, else to the top. Later pages are not cached, as on iOS.
 */
@Composable
fun HomeTimelineRoute(reader: NexusReader, modifier: Modifier = Modifier) {
    key(reader.viewer) {
        val holder: HomeTimelineViewModel = viewModel(key = "home:${reader.viewer}", factory = HomeTimelineViewModel.factory(reader))
        HomeTimelineHost(holder = holder, viewer = reader.viewer, modifier = modifier)
    }
}

/**
 * The screen over [holder]: loading on first show, the return to a saved position after process death, and the
 * recording of the position for the next one. Split from [HomeTimelineRoute] so a test can hand it a holder rebuilt from
 * saved state.
 */
@Composable
internal fun HomeTimelineHost(holder: HomeTimelineViewModel, viewer: String, modifier: Modifier = Modifier) {
    val state by holder.state.collectAsStateWithLifecycle()
    val listState = rememberLazyListState()
    LaunchedEffect(holder) { holder.onAppear() }

    // Until the list has returned to a saved position (or found its post gone), what it shows is not where the reader
    // was: the loading state, a failed first load, the top of a list before the return. Nothing is recorded until then.
    var restorationSettled by remember(holder) { mutableStateOf(holder.restoredAnchor == null) }

    // Records the post at the top for a rebuild after process death, once a post is laid out.
    LaunchedEffect(holder, listState) {
        snapshotFlow { if (restorationSettled) anchorOf(listState) else null }
            .filterNotNull()
            .distinctUntilChanged()
            .collect { holder.onScrolled(it) }
    }
    // After process death, once the first list shows: back to the anchor if it is there, else the top.
    LaunchedEffect(holder, state.generation) {
        val anchor = holder.restoredAnchor ?: return@LaunchedEffect
        if (state.phase != LoadPhase.Loaded || state.posts.isEmpty()) return@LaunchedEffect
        val index = state.posts.indexOfFirst { it.id == anchor.postId }
        val leading = if (state.lastError != null) 1 else 0
        // Measures the list at once, so recording starts from the position returned to.
        if (index >= 0) listState.scrollToItem(index + leading, anchor.offset) else listState.scrollToItem(0)
        holder.consumeRestoredAnchor()
        restorationSettled = true
    }

    HomeTimeline(
        state = state,
        listState = listState,
        viewer = viewer,
        refresh = { holder.refresh().join() },
        retry = { holder.retry() },
        loadMore = { holder.loadMore() },
        mentionNames = holder.mentionNames,
        modifier = modifier,
    )
}

/** The screen for [state]; [refresh] returns once the refresh has finished, as iOS's `refreshable` awaits it. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeTimeline(
    state: HomeTimelineState,
    listState: LazyListState,
    viewer: String?,
    refresh: suspend () -> Unit,
    retry: () -> Unit,
    loadMore: () -> Unit,
    mentionNames: MentionNames?,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxSize().testTag(TestTags.SCREEN_HOME)) {
        // iOS's navbar holds the logo between the filters and discovery buttons; those come with the drawers. The app's
        // name stands in for the logo and names the screen for TalkBack's headings.
        Text(
            text = stringResource(R.string.app_name),
            style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
            textAlign = TextAlign.Center,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .padding(horizontal = Spacing.s4, vertical = Spacing.s3)
                .semantics { heading() },
        )
        when (val phase = state.phase) {
            LoadPhase.Idle, LoadPhase.Loading -> Loading()
            is LoadPhase.Failed -> FailedFirstLoad(phase.error, retry)
            LoadPhase.Loaded -> if (state.posts.isEmpty()) Empty() else PostList(state, listState, viewer, refresh, loadMore, mentionNames)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PostList(
    state: HomeTimelineState,
    listState: LazyListState,
    viewer: String?,
    refresh: suspend () -> Unit,
    loadMore: () -> Unit,
    mentionNames: MentionNames?,
) {
    val scope = rememberCoroutineScope()
    // The pull's indicator shows while the pull's own refresh runs, as iOS's `refreshable` does; a refresh of a stale
    // cache runs without it.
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

    // A new list, or a refresh error row, arriving while the very top is shown keeps the very top, so what a refresh
    // brought, or why it failed, is seen (the list keeps its offset, as iOS's does). Anywhere else the post at the top
    // stays in place when the new list holds it, which is the lazy list's own rule (it follows the row's key); a refresh
    // replaces the list with its first page, so a post further down is no longer there to keep. Runs before the change
    // is measured, so the position read is the one the old rows were shown at.
    val seen = remember { SeenTop(state.generation, state.lastError) }
    SideEffect {
        if (seen.generation != state.generation || seen.error !== state.lastError) {
            seen.generation = state.generation
            seen.error = state.lastError
            if (listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset == 0) listState.requestScrollToItem(0)
        }
    }

    // Paging is asked for when the last post is on screen, by this screen and not by a row: a row leaving the
    // composition cannot take its page with it. One ask per list and length; a page of repeats is not asked again
    // until the end leaves the screen and comes back.
    val latest by rememberUpdatedState(state)
    LaunchedEffect(listState) {
        snapshotFlow {
            val current = latest
            val last = current.posts.lastOrNull()?.id
            val shown = last != null && listState.layoutInfo.visibleItemsInfo.any { it.key == last }
            if (shown) current.generation to current.posts.size else null
        }
            .distinctUntilChanged()
            .filterNotNull()
            .collect { loadMore() }
    }

    val now = remember(state.generation, state.posts.size) { System.currentTimeMillis() }
    PullToRefreshBox(isRefreshing = pulling, onRefresh = pull, modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            state = listState,
            contentPadding = PaddingValues(horizontal = Spacing.s4, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(Spacing.s3),
            modifier = Modifier
                .fillMaxSize()
                .testTag(TestTags.HOME_LIST)
                // Pulling is a gesture TalkBack cannot make: the same refresh as an action.
                .semantics { customActions = listOf(CustomAccessibilityAction(refreshLabel) { pull(); true }) },
        ) {
            state.lastError?.let { error ->
                item(key = RowKey.RefreshError, contentType = RowKey.RefreshError) {
                    Text(
                        text = stringResource(messageFor(error)),
                        style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 20.sp),
                        color = PubkyColors.MutedForeground,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag(TestTags.HOME_REFRESH_ERROR)
                            .semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
            }
            items(state.posts, key = { it.id }, contentType = { RowKey.Post }) { post ->
                PostCard(post = post, viewer = viewer, now = now, mentionNames = mentionNames)
            }
            when {
                state.isLoadingMore -> item(key = RowKey.Paging, contentType = RowKey.Paging) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier.fillMaxWidth().padding(vertical = Spacing.s3).testTag(TestTags.HOME_PAGING_SPINNER),
                    ) {
                        CircularProgressIndicator(color = PubkyColors.Brand)
                    }
                }
                state.pagingError != null -> item(key = RowKey.PagingError, contentType = RowKey.PagingError) {
                    PagingRetryRow(loadMore)
                }
            }
        }
    }
}

/** iOS `PagingRetryRow`: the list is not over; the button asks again (so does the end coming back into view). */
@Composable
private fun PagingRetryRow(retry: () -> Unit) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(Spacing.s2),
        modifier = Modifier.fillMaxWidth().padding(vertical = Spacing.s3).testTag(TestTags.HOME_PAGING_ERROR),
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
            modifier = Modifier.testTag(TestTags.HOME_PAGING_RETRY),
        )
    }
}

/** A centred column that scrolls when a large font makes it taller than the screen, so nothing is clipped. */
@Composable
private fun CentredState(tag: String, content: @Composable () -> Unit) {
    BoxWithConstraints(modifier = Modifier.fillMaxSize().testTag(tag)) {
        Column(
            modifier = Modifier
                .verticalScroll(rememberScrollState())
                .heightIn(min = maxHeight)
                .fillMaxWidth()
                .padding(horizontal = Spacing.s8),
            verticalArrangement = Arrangement.spacedBy(Spacing.s3, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) { content() }
    }
}

@Composable
private fun Loading() {
    CentredState(TestTags.HOME_LOADING) {
        CircularProgressIndicator(color = PubkyColors.Brand)
        Text(
            text = stringResource(R.string.home_loading),
            style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 20.sp),
            color = PubkyColors.MutedForeground,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun Empty() {
    CentredState(TestTags.HOME_EMPTY) {
        Text(
            text = stringResource(R.string.home_empty_title),
            style = MaterialTheme.typography.headlineLarge,
            textAlign = TextAlign.Center,
            modifier = Modifier.semantics { heading() },
        )
        Text(
            text = stringResource(R.string.home_empty_network),
            style = MaterialTheme.typography.bodyLarge,
            color = PubkyColors.MutedForeground,
            textAlign = TextAlign.Center,
        )
    }
}

/** iOS `FeedErrorView`: the first load failed with nothing cached. */
@Composable
private fun FailedFirstLoad(error: NexusException, retry: () -> Unit) {
    CentredState(TestTags.HOME_ERROR) {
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
            modifier = Modifier.testTag(TestTags.HOME_RETRY),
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

/** The first post on screen and how far it is scrolled past; null when no post is on screen. */
private fun anchorOf(listState: LazyListState): ScrollAnchor? {
    val visible = listState.layoutInfo.visibleItemsInfo
    val first = visible.firstOrNull { it.index == listState.firstVisibleItemIndex }
    (first?.key as? String)?.let { return ScrollAnchor(it, listState.firstVisibleItemScrollOffset) }
    // The refresh error row is on top: the first post under it, from its own top.
    val post = visible.firstOrNull { it.key is String } ?: return null
    return ScrollAnchor(post.key as String, 0)
}

/** The list generation and refresh error [PostList] last saw; not state, as reading or writing it must not recompose. */
private class SeenTop(var generation: Int, var error: NexusException?)

/** Keys and content types of the rows that are not posts (posts are keyed by their composite id, a String). */
internal enum class RowKey { RefreshError, Post, Paging, PagingError }
