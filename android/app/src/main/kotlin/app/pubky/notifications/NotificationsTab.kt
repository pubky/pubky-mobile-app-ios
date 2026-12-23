package app.pubky.notifications

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pubky.R
import app.pubky.home.CardShape
import app.pubky.home.FailedFirstLoad
import app.pubky.home.LabelStyle
import app.pubky.home.LoadMoreAtEnd
import app.pubky.home.LoadPhase
import app.pubky.home.PostAge
import app.pubky.home.REFLOW_FONT_SCALE
import app.pubky.home.RefreshableList
import app.pubky.home.SpinnerRow
import app.pubky.home.ageText
import app.pubky.home.pagingRow
import app.pubky.nexus.NexusUserDetails
import app.pubky.posttext.PostLink
import app.pubky.profile.SectionTitle
import app.pubky.profile.withCount
import app.pubky.ui.Avatar
import app.pubky.ui.TestTags
import app.pubky.ui.theme.InterTight
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.Spacing
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * iOS `NotificationsView`: how many there are, the type filter, and a row for each, on one list that scrolls. Showing it reads them
 * ([Notifications.markSeen]), which empties the badge; what was new keeps its dot.
 */
@Composable
internal fun NotificationsTab(
    notifications: Notifications,
    viewer: String,
    openPost: (PostLink.Post) -> Unit,
    openProfile: (PostLink.Profile) -> Unit,
) {
    val state by notifications.state.collectAsStateWithLifecycle()
    LaunchedEffect(notifications) { notifications.onAppear() }
    // Once they are loaded, and again when a refresh has brought a newer one: older pages have nothing to mark.
    LaunchedEffect(notifications, state.phase, state.items.firstOrNull()?.id) { notifications.markSeen() }
    // A page that landed and a filter that was chosen can show people nobody asked for yet, or no row that would page on.
    LaunchedEffect(notifications, state.generation, state.items.size, state.typeFilter) { notifications.fillVisibleRows() }

    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val visible = state.visible
    // The header is before the rows, so the last row is at their number, and the paging row after it.
    val whileEndIsShown: (suspend () -> Unit) -> Unit = { load ->
        scope.launch { whileShown({ listState.layoutInfo.visibleItemsInfo.lastOrNull().let { it != null && it.index >= visible.size } }, load) }
    }
    LoadMoreAtEnd(listState, state.generation, visible.lastOrNull()?.id, state.items.size) {
        visible.lastOrNull()?.let { last -> whileEndIsShown { notifications.loadMoreIfNeeded(last) } }
    }
    val now = remember(state.generation, state.items.size) { System.currentTimeMillis() }
    RefreshableList(refresh = { notifications.refresh().join() }) { refreshAction ->
        LazyColumn(
            state = listState,
            contentPadding = PaddingValues(horizontal = Spacing.s4, vertical = Spacing.s6),
            modifier = Modifier.fillMaxSize().testTag(TestTags.NOTIFICATIONS.list).semantics { customActions = listOf(refreshAction) },
        ) {
            item(key = Part.HEADER, contentType = Part.HEADER) {
                SectionTitle(withCount(stringResource(R.string.notifications_title), state.items.size.toLong()), Modifier.testTag(TestTags.PROFILE_TAB_TITLE))
                TypeFilter(NotificationFilter.of(state.typeFilter)) { notifications.filter(it.type) }
            }
            when (val phase = state.phase) {
                LoadPhase.Idle, LoadPhase.Loading -> loading()
                is LoadPhase.Failed -> item(key = Part.STATE, contentType = Part.STATE) {
                    // It centres itself, and scrolls when it is too tall, in a height of its own.
                    Box(Modifier.fillParentMaxHeight(FAILURE_HEIGHT)) { FailedFirstLoad(phase.error, TestTags.NOTIFICATIONS) { notifications.refresh() } }
                }
                LoadPhase.Loaded -> {
                    itemsIndexed(visible, key = { _, item -> item.id }, contentType = { _, _ -> "notification" }) { index, item ->
                        NotificationRow(
                            item = item,
                            actor = item.actor?.let(state.actors::get),
                            isNew = state.isNew(item),
                            now = now,
                            viewer = viewer,
                            isFirst = index == 0,
                            isLast = index == visible.lastIndex,
                        ) { link ->
                            when (link) {
                                is PostLink.Post -> openPost(link)
                                is PostLink.Profile -> openProfile(link)
                                else -> Unit
                            }
                        }
                    }
                    when {
                        state.isLoadingMore || state.pagingError != null ->
                            pagingRow(state.isLoadingMore, state.pagingError != null, TestTags.NOTIFICATIONS) { whileEndIsShown { notifications.loadMore() } }
                        visible.isNotEmpty() -> Unit
                        state.items.isEmpty() -> empty(R.string.notifications_empty)
                        state.reachedEnd || state.isStalled -> empty(R.string.notifications_empty_filtered)
                        // About to page on.
                        else -> loading()
                    }
                }
            }
        }
    }
}

/**
 * Runs [load] until it is done or what asked for it is no longer shown, as iOS's row does with its task: under a filter it would else read
 * on to the end of the history for a row that has scrolled away. The page under way lands all the same ([Notifications.loadMore]).
 */
internal suspend fun whileShown(isShown: () -> Boolean, load: suspend () -> Unit) = coroutineScope {
    val loading = launch { load() }
    val watching = launch {
        snapshotFlow(isShown).first { !it }
        loading.cancel()
    }
    loading.join()
    watching.cancel()
}

private enum class Part { HEADER, STATE }

private fun LazyListScope.loading() = item(key = Part.STATE, contentType = Part.STATE) { SpinnerRow(Modifier.testTag(TestTags.NOTIFICATIONS.loading)) }

private fun LazyListScope.empty(text: Int) = item(key = Part.STATE, contentType = Part.STATE) {
    Text(
        text = stringResource(text),
        style = MaterialTheme.typography.bodyLarge,
        color = PubkyColors.MutedForeground,
        modifier = Modifier.testTag(TestTags.NOTIFICATIONS.empty).padding(vertical = Spacing.s4),
    )
}

/** iOS's menu of types: the one chosen, and the others under it. */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun TypeFilter(chosen: NotificationFilter, choose: (NotificationFilter) -> Unit) {
    var isOpen by remember { mutableStateOf(false) }
    Box(Modifier.padding(vertical = Spacing.s1)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.s1),
            modifier = Modifier
                .testTag(TestTags.NOTIFICATIONS_FILTER)
                .clickable(role = Role.DropdownList) { isOpen = true }
                .heightIn(min = 48.dp),
        ) {
            Text(stringResource(chosen.title), style = FilterStyle, color = PubkyColors.Foreground)
            Icon(painterResource(R.drawable.ic_chevron_down), contentDescription = null, tint = PubkyColors.Foreground, modifier = Modifier.size(24.dp))
        }
        DropdownMenu(
            expanded = isOpen,
            onDismissRequest = { isOpen = false },
            shape = CardShape,
            containerColor = PubkyColors.Background,
            border = BorderStroke(1.dp, PubkyColors.Border),
            // A window of its own, which the shell's semantics do not reach.
            modifier = Modifier.semantics { testTagsAsResourceId = true },
        ) {
            for (entry in NotificationFilter.entries) {
                val isChosen = entry == chosen
                DropdownMenuItem(
                    text = { Text(stringResource(entry.title), style = FilterStyle, color = PubkyColors.Foreground) },
                    trailingIcon = if (isChosen) {
                        { Icon(painterResource(R.drawable.ic_check), contentDescription = null, tint = PubkyColors.Foreground, modifier = Modifier.size(16.dp)) }
                    } else {
                        null
                    },
                    onClick = {
                        isOpen = false
                        choose(entry)
                    },
                    modifier = Modifier.testTag(TestTags.notificationsFilter(entry.type)).semantics { selected = isChosen },
                )
            }
        }
    }
}

/** One line of the card all rows are on: one button, said as iOS says it, also when it leads nowhere and is disabled. */
@Composable
private fun NotificationRow(
    item: NexusNotification,
    actor: NexusUserDetails?,
    isNew: Boolean,
    now: Long,
    viewer: String,
    isFirst: Boolean,
    isLast: Boolean,
    open: (PostLink) -> Unit,
) {
    val shown = remember(item, viewer) { NotificationPresentation.of(item, viewer) }
    val name = NotificationPresentation.nameOf(item, actor?.name) ?: stringResource(R.string.notification_someone)
    val text = if (shown.unknownType == null) stringResource(shown.text, name) else stringResource(shown.text, name, shown.unknownType)
    val spoken = if (isNew) stringResource(R.string.notifications_a11y_new, text) else text
    val large = LocalDensity.current.fontScale >= REFLOW_FONT_SCALE
    val top = if (isFirst) CORNER else 0.dp
    val bottom = if (isLast) CORNER else 0.dp
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.s2),
        modifier = Modifier
            .fillMaxWidth()
            .background(PubkyColors.Card, RoundedCornerShape(topStart = top, topEnd = top, bottomStart = bottom, bottomEnd = bottom))
            .padding(top = if (isFirst) Spacing.s4 else 0.dp, bottom = if (isLast) Spacing.s4 else 0.dp)
            .testTag(TestTags.notification(item.id))
            .clickable(enabled = shown.destination != null, role = Role.Button) { shown.destination?.let(open) }
            .semantics { contentDescription = spoken }
            .heightIn(min = 48.dp)
            .padding(horizontal = if (large) Spacing.s4 else Spacing.s6, vertical = Spacing.s2),
    ) {
        Avatar(name = actor?.name ?: item.actor, size = 24.dp, user = actor)
        // At the large font sizes the time goes under the text, which is then shown whole.
        val time = @Composable { Text(ageText(PostAge.of(item.timestamp, now)), style = LabelStyle, color = PubkyColors.MutedForeground, modifier = Modifier.clearAndSetSemantics {}) }
        Column(Modifier.weight(1f)) {
            Text(
                text = text,
                style = RowStyle,
                color = PubkyColors.Foreground,
                maxLines = if (large) Int.MAX_VALUE else 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.clearAndSetSemantics {},
            )
            if (large) time()
        }
        if (!large) time()
        Box {
            Icon(painterResource(shown.icon), contentDescription = null, tint = PubkyColors.Foreground, modifier = Modifier.size(24.dp))
            if (isNew) Box(Modifier.align(Alignment.BottomEnd).offset(2.dp, 2.dp).size(8.dp).background(PubkyColors.Brand, CircleShape))
        }
    }
}

/** How much of the list's height a failed first load takes under the header. */
private const val FAILURE_HEIGHT = 0.7f

private val CORNER = 8.dp

/** `text-base/bold`. */
private val FilterStyle = TextStyle(fontFamily = InterTight, fontWeight = FontWeight.Bold, fontSize = 16.sp, lineHeight = 24.sp)

/** `text-sm/medium`. */
private val RowStyle = TextStyle(fontFamily = InterTight, fontWeight = FontWeight.Medium, fontSize = 14.sp, lineHeight = 20.sp)
