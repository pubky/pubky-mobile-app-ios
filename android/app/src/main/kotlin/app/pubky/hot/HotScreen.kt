package app.pubky.hot

import androidx.annotation.DrawableRes
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.pubky.R
import app.pubky.home.CaptionStyle
import app.pubky.home.CentredState
import app.pubky.home.FailedFirstLoad
import app.pubky.home.FilterDrawer
import app.pubky.home.HomeTopBar
import app.pubky.home.LoadPhase
import app.pubky.home.Option
import app.pubky.home.REFLOW_FONT_SCALE
import app.pubky.home.RefreshableList
import app.pubky.home.Section
import app.pubky.home.TimelineList
import app.pubky.home.iconRes
import app.pubky.home.titleRes
import app.pubky.nexus.HotFilter
import app.pubky.nexus.HotTimeframe
import app.pubky.nexus.NexusReader
import app.pubky.posttext.PostLink
import app.pubky.profile.UserCard
import app.pubky.ui.ListTags
import app.pubky.ui.TestTags
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.Spacing

/**
 * Hot (iOS `HotView`): featured hot tags and the tag cloud, active users, and trending posts, under one filter.
 *
 * The tab, the filter and each tab's place in its list survive another destination, a screen opened on top, rotation and process
 * death; the lists are read again after the last, from the cache while it is fresh.
 */
@Composable
fun HotRoute(
    reader: NexusReader,
    openPost: (PostLink.Post) -> Unit,
    openProfile: (PostLink.Profile) -> Unit,
    /** Null where a tag leads nowhere: it is no button then. */
    openTag: ((String) -> Unit)?,
) {
    key(reader.viewer) {
        val holder: HotViewModel = viewModel(key = "hot:${reader.viewer}", factory = HotViewModel.factory(reader))
        HotScreen(holder, reader.viewer, openPost, openProfile, openTag)
    }
}

@Composable
internal fun HotScreen(
    holder: HotViewModel,
    viewer: String,
    openPost: (PostLink.Post) -> Unit,
    openProfile: (PostLink.Profile) -> Unit,
    openTag: ((String) -> Unit)?,
) {
    val state by holder.state.collectAsStateWithLifecycle()
    LaunchedEffect(holder) { holder.onAppear() }
    var showsFilters by rememberSaveable { mutableStateOf(false) }
    val filtersButton = remember { FocusRequester() }
    val sections = rememberSaveableStateHolder()
    val title = stringResource(R.string.destination_hot)
    Column(Modifier.fillMaxSize().testTag(TestTags.SCREEN_HOT).semantics { paneTitle = title }) {
        HomeTopBar(openFilters = { showsFilters = true }, filtersButton, TestTags.HOT_FILTERS_BUTTON)
        HotTabBar(state.section, holder::select)
        sections.SaveableStateProvider(state.section.rawValue) {
            // Another filter's lists start from their top; Posts sees to it itself.
            when (state.section) {
                HotSection.TAGS -> key(state.filter.cacheKeyComponent) { HotTags(state, holder, openProfile, openTag) }
                HotSection.USERS -> key(state.filter.cacheKeyComponent) { HotUsers(state, holder, viewer, openProfile) }
                HotSection.POSTS -> TimelineList(
                    holder = holder.posts,
                    viewer = viewer,
                    tags = TestTags.HOT_POSTS,
                    emptyTitle = stringResource(R.string.hot_posts_empty_title),
                    emptyDetail = stringResource(R.string.hot_posts_empty),
                    openPost = openPost,
                    openProfile = openProfile,
                )
            }
        }
    }
    // A choice applies at once and leaves the drawer open, as on iOS.
    FilterDrawer(isOpen = showsFilters, close = { showsFilters = false }, onClosed = { filtersButton.requestFocus() }) {
        HotFilterSections(state.filter, holder::change)
    }
}

/** iOS `LabelTabsBar`: an icon and a name for each tab over a line, bright for the open one. The name goes under the icon at the large font sizes. */
@Composable
private fun HotTabBar(selected: HotSection, select: (HotSection) -> Unit) {
    val stacked = LocalDensity.current.fontScale >= REFLOW_FONT_SCALE
    Row(Modifier.fillMaxWidth().padding(horizontal = Spacing.s4).selectableGroup()) {
        for (section in HotSection.entries) {
            val isSelected = section == selected
            val colour = if (isSelected) PubkyColors.Foreground else PubkyColors.MutedForeground
            val icon = @Composable { Icon(painterResource(section.iconRes), contentDescription = null, tint = colour, modifier = Modifier.size(20.dp)) }
            val name = @Composable { Text(stringResource(section.titleRes), style = CaptionStyle, color = colour, textAlign = TextAlign.Center) }
            Column(
                Modifier
                    .weight(1f)
                    .testTag(TestTags.hotTab(section.rawValue))
                    .selectable(selected = isSelected, role = Role.Tab) { select(section) },
            ) {
                val content = Modifier.fillMaxWidth().heightIn(min = 47.dp).padding(vertical = Spacing.s2)
                if (stacked) {
                    Column(content, Arrangement.spacedBy(Spacing.s1, Alignment.CenterVertically), Alignment.CenterHorizontally) { icon(); name() }
                } else {
                    Row(content, Arrangement.spacedBy(Spacing.s2, Alignment.CenterHorizontally), Alignment.CenterVertically) { icon(); name() }
                }
                Box(Modifier.fillMaxWidth().height(1.dp).background(if (isSelected) PubkyColors.Foreground else PubkyColors.Border))
            }
        }
    }
}

@Composable
private fun HotTags(state: HotState, holder: HotViewModel, openProfile: (PostLink.Profile) -> Unit, openTag: ((String) -> Unit)?) {
    HotListStates(state.tags, TestTags.HOT_TAGS, stringResource(R.string.hot_tags_empty), holder) {
        itemsIndexed(state.featured, key = { _, tag -> tag.label }, contentType = { _, _ -> "featured" }) { index, tag ->
            HotTagCard(index + 1, tag, state.filter.timeframe, state.taggers, openProfile, openTag)
        }
        if (state.overview.isNotEmpty()) {
            item(key = CLOUD, contentType = CLOUD) {
                // iOS leaves 24 pt between the cards and the cloud; each chip brings 8 dp above and below it.
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.s2), modifier = Modifier.padding(top = Spacing.s1)) {
                    for (tag in state.overview) HotTagChip(tag, openTag)
                }
            }
        }
    }
}

@Composable
private fun HotUsers(state: HotState, holder: HotViewModel, viewer: String, openProfile: (PostLink.Profile) -> Unit) {
    HotListStates(state.users, TestTags.HOT_USERS, stringResource(R.string.hot_users_empty), holder) {
        items(state.users.items, key = { it.details.id }, contentType = { "user" }) { UserCard(it, viewer, openProfile) }
    }
}

/** The states of [list], and its [rows] once there are any. With none it says [empty], and can be pulled as well. */
@Composable
private fun HotListStates(
    list: HotList<*>,
    tags: ListTags,
    empty: String,
    holder: HotViewModel,
    rows: LazyListScope.() -> Unit,
) {
    when (val phase = list.phase) {
        LoadPhase.Idle, LoadPhase.Loading -> CentredState(tags.loading) { CircularProgressIndicator(color = PubkyColors.Brand) }
        is LoadPhase.Failed -> FailedFirstLoad(phase.error, tags) { holder.refresh() }
        LoadPhase.Loaded -> {
            // Made only with the list, so a position restored after process death finds its rows.
            val listState = rememberLazyListState()
            RefreshableList(refresh = { holder.refresh().join() }) { refreshAction ->
                LazyColumn(
                    state = listState,
                    contentPadding = PaddingValues(horizontal = Spacing.s4, vertical = Spacing.s6),
                    verticalArrangement = Arrangement.spacedBy(Spacing.s3),
                    modifier = Modifier.fillMaxSize().testTag(tags.list).semantics { customActions = listOf(refreshAction) },
                ) {
                    if (list.items.isEmpty()) {
                        item(key = EMPTY, contentType = EMPTY) {
                            Text(empty, style = MaterialTheme.typography.bodyLarge, color = PubkyColors.MutedForeground, modifier = Modifier.testTag(tags.empty))
                        }
                    }
                    rows()
                }
            }
        }
    }
}

/** iOS `HotFilterDrawerView`. */
@Composable
internal fun HotFilterSections(filter: HotFilter, change: ((HotFilter) -> HotFilter) -> Unit) {
    // The first title takes the focus as the drawer opens, as in Home's.
    val start = remember { FocusRequester() }
    LaunchedEffect(start) { start.requestFocus() }
    Section("reach", R.string.filter_reach, start) {
        for (reach in HotFilter.REACHES) {
            Option("reach", reach.rawValue, reach.titleRes, reach.iconRes, filter.reach == reach) { change { it.copy(reach = reach) } }
        }
    }
    Section("timeframe", R.string.filter_timeframe) {
        for (timeframe in HotTimeframe.entries) {
            Option("timeframe", timeframe.wire, timeframe.titleRes, R.drawable.ic_clock, filter.timeframe == timeframe) {
                change { it.copy(timeframe = timeframe) }
            }
        }
    }
}

private const val CLOUD = "hot:cloud"
private const val EMPTY = "hot:empty"

private val HotSection.titleRes: Int
    @StringRes get() = when (this) {
        HotSection.TAGS -> R.string.hot_tab_tags
        HotSection.USERS -> R.string.hot_tab_users
        HotSection.POSTS -> R.string.hot_tab_posts
    }

private val HotSection.iconRes: Int
    @DrawableRes get() = when (this) {
        HotSection.TAGS -> R.drawable.ic_tag
        HotSection.USERS -> R.drawable.ic_users_round
        HotSection.POSTS -> R.drawable.ic_sticky_note
    }

private val HotTimeframe.titleRes: Int
    @StringRes get() = when (this) {
        HotTimeframe.TODAY -> R.string.filter_timeframe_today
        HotTimeframe.THIS_WEEK -> R.string.filter_timeframe_this_week
        HotTimeframe.THIS_MONTH -> R.string.filter_timeframe_this_month
        HotTimeframe.ALL_TIME -> R.string.filter_timeframe_all_time
    }

/** Web `TIMEFRAME_POST_COUNT_LABEL`. */
internal val HotTimeframe.postsRes: Int
    @PluralsRes get() = when (this) {
        HotTimeframe.TODAY -> R.plurals.hot_posts_today
        HotTimeframe.THIS_WEEK -> R.plurals.hot_posts_this_week
        HotTimeframe.THIS_MONTH -> R.plurals.hot_posts_this_month
        HotTimeframe.ALL_TIME -> R.plurals.hot_posts_all_time
    }
