package app.pubky.search

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.pubky.R
import app.pubky.compose.LocalOwnPosts
import app.pubky.home.CardShape
import app.pubky.home.HomeTimelineState
import app.pubky.home.LabelStyle
import app.pubky.home.LoadMoreAtEnd
import app.pubky.home.LoadPhase
import app.pubky.home.LocalOpenTag
import app.pubky.home.NameStyle
import app.pubky.home.PostCard
import app.pubky.home.REFLOW_FONT_SCALE
import app.pubky.home.SpinnerRow
import app.pubky.home.TagShape
import app.pubky.home.TagStyle
import app.pubky.home.VisibleFeed
import app.pubky.home.anchorOf
import app.pubky.home.messageFor
import app.pubky.home.pagingRow
import app.pubky.home.shortPubky
import app.pubky.home.tagColour
import app.pubky.hot.TagButton
import app.pubky.nexus.NexusException
import app.pubky.nexus.NexusReader
import app.pubky.nexus.NexusTag
import app.pubky.nexus.NexusUserDetails
import app.pubky.nexus.TimelinePost
import app.pubky.posttext.PostLink
import app.pubky.profile.SectionTitle
import app.pubky.profile.shownName
import app.pubky.ui.Avatar
import app.pubky.ui.PubkyButton
import app.pubky.ui.PubkyButtonVariant
import app.pubky.ui.ScreenTopBar
import app.pubky.ui.SectionLabel
import app.pubky.ui.TestTags
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.Spacing
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import java.util.Locale

/**
 * Search (iOS `SearchView`): the field, with the chosen tags as chips; recent searches and hot tags while nothing is searched for; and what
 * was found. The bottom bar's own, or one that [initialTag], tapped on another screen, opened on top of that screen.
 *
 * The text, the tags and the place in the results survive another destination, a screen opened on top, rotation and process death; the results
 * are asked for again after the last.
 */
@Composable
fun SearchRoute(
    reader: NexusReader,
    recentSearches: RecentSearches,
    openPost: (PostLink.Post) -> Unit,
    openProfile: (PostLink.Profile) -> Unit,
    initialTag: String? = null,
    /** Null on the bottom bar's own. */
    back: (() -> Unit)? = null,
) {
    key(reader.viewer) {
        val holder: SearchViewModel = viewModel(key = "search:${reader.viewer}", factory = SearchViewModel.factory(reader, recentSearches, initialTag))
        SearchScreen(holder, reader.viewer, openPost, openProfile, back)
    }
}

@Composable
internal fun SearchScreen(
    holder: SearchViewModel,
    viewer: String,
    openPost: (PostLink.Post) -> Unit,
    openProfile: (PostLink.Profile) -> Unit,
    back: (() -> Unit)? = null,
) {
    val state by holder.state.collectAsStateWithLifecycle()
    LaunchedEffect(holder) { holder.onAppear() }
    val focus = remember { FocusRequester() }
    // As on iOS, whenever it shows with nothing in it.
    LaunchedEffect(holder) { if (holder.isEmpty) focus.requestFocus() }
    val title = stringResource(R.string.destination_search)
    val openTag = LocalOpenTag.current
    // The very tag these are the results of leads nowhere new.
    val openOther: ((String) -> Unit)? = remember(openTag, holder) {
        openTag?.let { open -> { label -> if (holder.state.value.tags != listOf(searchLabel(label))) open(label) } }
    }
    Column(Modifier.fillMaxSize().testTag(TestTags.SCREEN_SEARCH).semantics { paneTitle = title }) {
        if (back != null) {
            ScreenTopBar(title, back, TestTags.SEARCH_BACK)
        } else {
            Text(
                text = title,
                style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(vertical = Spacing.s3).semantics { heading() },
            )
        }
        SearchField(holder, state, focus)
        CompositionLocalProvider(LocalOpenTag provides openOther) {
            // What is searched for next starts from its top. Keyed by text: a hash would differ between processes.
            key(state.results?.query, state.tags.joinToString(",")) { Found(holder, state, viewer, openPost, openProfile) }
        }
    }
}

/** Figma "Pubky / Search": a capsule with the chosen tags, the text and, at its end, the "x" that clears both. */
@Composable
private fun SearchField(holder: SearchViewModel, state: SearchState, focus: FocusRequester) {
    val focusManager = LocalFocusManager.current
    val hint = stringResource(if (state.isTagMode) R.string.search_add_tag else R.string.destination_search)
    val scroll = rememberScrollState()
    // A chip that was just added must not push what is typed next out of sight.
    LaunchedEffect(state.tags) { scroll.scrollTo(scroll.maxValue) }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .padding(horizontal = Spacing.s4, vertical = Spacing.s2)
            .fillMaxWidth()
            .heightIn(min = TARGET)
            .clip(FieldShape)
            .background(PubkyColors.Foreground.copy(alpha = 0.05f))
            .border(1.dp, PubkyColors.Border, FieldShape)
            // Anywhere in the capsule, as the text itself may be short.
            .pointerInput(focus) { detectTapGestures { focus.requestFocus() } }
            .padding(start = 20.dp),
    ) {
        BoxWithConstraints(Modifier.weight(1f)) {
            val whole = maxWidth
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Spacing.s2),
                modifier = Modifier.horizontalScroll(scroll),
            ) {
                for (label in state.tags) key(label) { ChosenTag(label) { holder.removeTag(label) } }
                BasicTextField(
                    value = holder.field,
                    onValueChange = holder::type,
                    singleLine = true,
                    textStyle = NameStyle.copy(fontWeight = FontWeight.Medium, color = PubkyColors.Foreground),
                    cursorBrush = SolidColor(PubkyColors.Brand),
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(
                        onSearch = {
                            holder.submit()
                            focusManager.clearFocus()
                        },
                    ),
                    modifier = Modifier
                        .widthIn(min = if (state.isTagMode) 96.dp else whole)
                        .focusRequester(focus)
                        .testTag(TestTags.SEARCH_FIELD)
                        .semantics { contentDescription = hint },
                    decorationBox = { field ->
                        Box(contentAlignment = Alignment.CenterStart, modifier = Modifier.heightIn(min = TARGET)) {
                            if (holder.field.text.isEmpty()) {
                                Text(hint, style = NameStyle.copy(fontWeight = FontWeight.Medium), color = PubkyColors.MutedForeground, maxLines = 1, modifier = Modifier.clearAndSetSemantics {})
                            }
                            field()
                        }
                    },
                )
            }
        }
        Box(contentAlignment = Alignment.Center, modifier = Modifier.size(TARGET)) {
            when {
                state.isSearching -> CircularProgressIndicator(color = PubkyColors.MutedForeground, strokeWidth = 2.dp, modifier = Modifier.size(20.dp).testTag(TestTags.SEARCH_SPINNER))
                state.isTagMode || holder.field.text.isNotEmpty() -> CloseButton(stringResource(R.string.search_clear), TestTags.SEARCH_CLEAR, holder::clear)
                else -> Icon(painterResource(R.drawable.ic_search), contentDescription = null, tint = PubkyColors.MutedForeground, modifier = Modifier.size(16.dp))
            }
        }
    }
}

@Composable
private fun CloseButton(spoken: String, testTag: String, close: () -> Unit) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .testTag(testTag)
            .size(TARGET)
            .clip(FieldShape)
            .clickable(role = Role.Button, onClick = close)
            .semantics { contentDescription = spoken },
    ) { Icon(painterResource(R.drawable.ic_x), contentDescription = null, tint = PubkyColors.MutedForeground, modifier = Modifier.size(16.dp)) }
}

/** iOS `SearchTagChip`. Its "x" is 48 dp to touch, so the chip is as wide as that takes. */
@Composable
private fun ChosenTag(label: String, remove: () -> Unit) {
    val colour = remember(label) { tagColour(label) }
    Box(contentAlignment = Alignment.Center, modifier = Modifier.testTag(TestTags.searchTag(label))) {
        Box(Modifier.matchParentSize().padding(vertical = Spacing.s2).background(colour, TagShape).background(PubkyColors.Background.copy(alpha = 0.7f), TagShape))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = TagStyle, color = PubkyColors.Foreground, maxLines = 1, modifier = Modifier.padding(start = Spacing.s3))
            CloseButton(stringResource(R.string.search_a11y_remove_tag, label), TestTags.searchRemoveTag(label), remove)
        }
    }
}

/** Everything under the field, in one list. */
@Composable
private fun Found(
    holder: SearchViewModel,
    state: SearchState,
    viewer: String,
    openPost: (PostLink.Post) -> Unit,
    openProfile: (PostLink.Profile) -> Unit,
) {
    val recent by holder.recent.collectAsStateWithLifecycle()
    val removed = LocalOwnPosts.current?.deleted?.removedIds.orEmpty()
    val tagged = state.tagPosts?.let { posts ->
        val timeline by posts.state.collectAsStateWithLifecycle()
        // iOS leaves out what the viewer has just deleted, and neither hides muted people here nor adds new posts of the viewer's.
        val visible = remember(timeline, removed) { VisibleFeed(timeline, muted = emptySet(), removed = removed) }
        LaunchedEffect(posts, timeline.generation, timeline.consumed, visible.endsHidden) { if (visible.endsHidden) posts.loadMore() }
        Tagged(timeline, visible, loadMore = { posts.loadMore() }, retry = { posts.retry() })
    }
    val listState = rememberLazyListState()
    // As on iOS, scrolling puts the keyboard away.
    val focusManager = LocalFocusManager.current
    val isDragged by listState.interactionSource.collectIsDraggedAsState()
    LaunchedEffect(isDragged) { if (isDragged) focusManager.clearFocus() }
    if (tagged != null) {
        LoadMoreAtEnd(listState, tagged.timeline.generation, tagged.visible.posts.lastOrNull()?.let { POST + it.id }, tagged.timeline.consumed, tagged.loadMore)
    }

    // As Home's: after process death nothing is recorded until the list has returned to the restored position.
    var restorationSettled by remember(holder) { mutableStateOf(holder.restoredAnchor == null) }
    LaunchedEffect(holder, listState) {
        snapshotFlow { if (restorationSettled && !holder.isEmpty) anchorOf(listState) else null }
            .filterNotNull()
            .distinctUntilChanged()
            .collect { holder.onScrolled(it) }
    }
    val hasLoaded = if (tagged != null) state.tagPhase == LoadPhase.Loaded && tagged.timeline.phase == LoadPhase.Loaded else state.results != null && !state.isSearching
    val pairs = LocalDensity.current.fontScale < REFLOW_FONT_SCALE
    val rows = Rows(state, tagged, removed, recent, if (pairs) 2 else 1, holder::retry)
    val latestRows by rememberUpdatedState(rows)
    LaunchedEffect(holder, hasLoaded) {
        val anchor = holder.restoredAnchor
        if (!hasLoaded || anchor == null) return@LaunchedEffect
        val index = latestRows.keys.indexOf(anchor.postId)
        if (index >= 0) listState.scrollToItem(index, anchor.offset)
        holder.consumeRestoredAnchor()
        restorationSettled = true
    }

    val now = remember(state.results, state.tagPosts, tagged?.timeline?.posts?.size) { System.currentTimeMillis() }
    LazyColumn(
        state = listState,
        contentPadding = PaddingValues(horizontal = Spacing.s4, vertical = Spacing.s4),
        verticalArrangement = Arrangement.spacedBy(Spacing.s3),
        modifier = Modifier.fillMaxSize().testTag(TestTags.SEARCH.list),
    ) {
        for (row in rows.all) {
            item(key = row.key, contentType = row::class) {
                Shown(row, holder, now, viewer, openPost, openProfile)
            }
        }
        if (tagged != null && tagged.visible.body == VisibleFeed.Body.Posts && tagged.timeline.phase == LoadPhase.Loaded) {
            pagingRow(tagged.timeline.isLoadingMore, tagged.timeline.pagingError != null, TestTags.SEARCH, tagged.loadMore)
        }
    }
}

/** The posts with the chosen tags. */
private class Tagged(val timeline: HomeTimelineState, val visible: VisibleFeed, val loadMore: () -> Unit, val retry: () -> Unit)

/** One row of the list. Its key says what it is, for the place to return to. */
private sealed class ListRow(val key: String) {
    class Title(val text: Int) : ListRow("title:$text")

    class Recent(val terms: List<String>) : ListRow("recent")

    class HotTags(val labels: List<String>) : ListRow("hotTags")

    /** Tags that were found, or are suggested: each becomes a chip. */
    class Tags(val labels: List<String>) : ListRow("tags")

    class People(val people: List<NexusUserDetails>, val perRow: Int) : ListRow("people:" + people.first().id)

    class Post(prefix: String, val post: TimelinePost) : ListRow(prefix + post.id)

    class Loading(what: String) : ListRow("loading:$what")

    class Failed(val error: NexusException, val retry: () -> Unit) : ListRow("failed")

    class NothingFound(val query: String) : ListRow("nothing")

    class NothingTagged(val tags: List<String>) : ListRow("nothing")
}

private class Rows(state: SearchState, tagged: Tagged?, removed: Set<String>, recent: List<String>, private val peoplePerRow: Int, retry: () -> Unit) {
    val all: List<ListRow> = buildList {
        val results = state.results
        when {
            tagged != null -> tagged(state, tagged)
            results != null -> found(results, state, removed, retry)
            else -> {
                if (recent.isNotEmpty()) add(ListRow.Recent(recent))
                if (state.hotTags.isNotEmpty()) add(ListRow.HotTags(state.hotTags))
            }
        }
    }

    val keys: List<String> get() = all.map { it.key }

    private fun MutableList<ListRow>.found(results: SearchResults, state: SearchState, removed: Set<String>, retry: () -> Unit) {
        val posts = results.posts.filterNot { it.id in removed }
        val error = state.error
        if (error != null) {
            add(ListRow.Failed(error, retry))
            return
        }
        if (results.tags.isEmpty() && results.people.isEmpty() && posts.isEmpty()) {
            if (!state.isSearching) add(ListRow.NothingFound(results.query))
            return
        }
        if (results.tags.isNotEmpty()) {
            add(ListRow.Title(R.string.search_tags))
            add(ListRow.Tags(results.tags))
        }
        people(results.people)
        posts(R.string.search_posts, POST, posts)
    }

    private fun MutableList<ListRow>.tagged(state: SearchState, tagged: Tagged) {
        if (state.suggestions.isNotEmpty()) add(ListRow.Tags(state.suggestions))
        if (state.tagPhase == LoadPhase.Loaded) {
            people(state.tagPeople)
            posts(R.string.search_collections, COLLECTION, state.tagCollections)
        } else {
            add(ListRow.Loading("people"))
        }
        add(ListRow.Title(R.string.search_posts))
        when (val phase = tagged.timeline.phase) {
            LoadPhase.Idle, LoadPhase.Loading -> add(ListRow.Loading("posts"))
            is LoadPhase.Failed -> add(ListRow.Failed(phase.error, tagged.retry))
            LoadPhase.Loaded -> when (val body = tagged.visible.body) {
                VisibleFeed.Body.Posts -> tagged.visible.posts.forEach { add(ListRow.Post(POST, it)) }
                VisibleFeed.Body.Empty, VisibleFeed.Body.AllMuted -> add(ListRow.NothingTagged(state.tags))
                VisibleFeed.Body.Paging -> add(ListRow.Loading("posts"))
                is VisibleFeed.Body.PagingFailed -> add(ListRow.Failed(body.error, tagged.loadMore))
            }
        }
    }

    private fun MutableList<ListRow>.people(people: List<NexusUserDetails>) {
        if (people.isEmpty()) return
        add(ListRow.Title(R.string.search_people))
        people.chunked(peoplePerRow).forEach { add(ListRow.People(it, peoplePerRow)) }
    }

    private fun MutableList<ListRow>.posts(title: Int, prefix: String, posts: List<TimelinePost>) {
        if (posts.isEmpty()) return
        add(ListRow.Title(title))
        posts.forEach { add(ListRow.Post(prefix, it)) }
    }
}

@Composable
private fun Shown(
    row: ListRow,
    holder: SearchViewModel,
    now: Long,
    viewer: String,
    openPost: (PostLink.Post) -> Unit,
    openProfile: (PostLink.Profile) -> Unit,
) {
    when (row) {
        is ListRow.Title -> SectionTitle(stringResource(row.text), Modifier.padding(top = Spacing.s3))
        is ListRow.Recent -> Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                SectionLabel(stringResource(R.string.search_recent), Modifier.weight(1f).semantics { heading() })
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier.testTag(TestTags.SEARCH_CLEAR_RECENT).defaultMinSize(TARGET, TARGET).clip(TagShape).clickable(role = Role.Button) { holder.clearRecent() },
                ) { Text(stringResource(R.string.search_clear_recent), style = LabelStyle, color = PubkyColors.MutedForeground) }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.s2)) {
                for (term in row.terms) TagButton(NexusTag(term.removePrefix("#"), emptyList(), 0), TestTags.searchRecent(term)) { holder.recall(term) }
            }
        }
        is ListRow.HotTags -> Column(verticalArrangement = Arrangement.spacedBy(Spacing.s1)) {
            SectionLabel(stringResource(R.string.search_hot_tags), Modifier.semantics { heading() })
            FoundTags(row.labels, holder)
        }
        is ListRow.Tags -> FoundTags(row.labels, holder)
        is ListRow.People -> Row(horizontalArrangement = Arrangement.spacedBy(Spacing.s3), modifier = Modifier.height(IntrinsicSize.Min)) {
            for (person in row.people) {
                PersonCard(person, Modifier.weight(1f).fillMaxHeight()) {
                    holder.onPersonOpened()
                    openProfile(PostLink.Profile(person.id))
                }
            }
            repeat(row.perRow - row.people.size) { Spacer(Modifier.weight(1f)) }
        }
        is ListRow.Post -> PostCard(row.post, viewer, now, mentionNames = holder.mentionNames, openPost = openPost, openProfile = openProfile)
        is ListRow.Loading -> SpinnerRow(Modifier.testTag(TestTags.SEARCH.loading))
        is ListRow.Failed -> Failure(row.error, row.retry)
        is ListRow.NothingFound -> Nothing(stringResource(R.string.search_nothing_found, row.query))
        is ListRow.NothingTagged -> Nothing(stringResource(R.string.search_nothing_tagged, row.tags.joinToString(" ") { "#$it" }))
    }
}

/** Tags that each become a chip in the field. */
@Composable
private fun FoundTags(labels: List<String>, holder: SearchViewModel) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.s2)) {
        for (label in labels) TagButton(NexusTag(label, emptyList(), 0), TestTags.searchFoundTag(label), open = holder::addTag)
    }
}

/** iOS `UserRow` on a card, without Follow. */
@Composable
private fun PersonCard(user: NexusUserDetails, modifier: Modifier, open: () -> Unit) {
    val name = shownName(user)
    val spoken = stringResource(R.string.post_a11y_open_profile, name)
    Row(
        horizontalArrangement = Arrangement.spacedBy(Spacing.s2),
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .testTag(TestTags.searchPerson(user.id))
            .heightIn(min = 84.dp)
            .clip(CardShape)
            .background(PubkyColors.Card)
            .clickable(role = Role.Button, onClick = open)
            .semantics { contentDescription = spoken }
            .padding(Spacing.s4),
    ) {
        Avatar(name = user.name.trim().ifEmpty { null }, size = 32.dp, user = user)
        Column(Modifier.weight(1f)) {
            val large = LocalDensity.current.fontScale >= REFLOW_FONT_SCALE
            Text(name, style = TagStyle, color = PubkyColors.Foreground, maxLines = if (large) 2 else 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.clearAndSetSemantics {})
            Text(
                shortPubky(user.id).uppercase(Locale.ROOT),
                style = LabelStyle,
                color = PubkyColors.MutedForeground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.clearAndSetSemantics {},
            )
        }
    }
}

/** iOS `FeedErrorView`, as a row among others. */
@Composable
private fun Failure(error: NexusException, retry: () -> Unit) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(Spacing.s3),
        modifier = Modifier.fillMaxWidth().testTag(TestTags.SEARCH.error).padding(vertical = Spacing.s8),
    ) {
        Icon(painterResource(R.drawable.ic_triangle_alert), contentDescription = null, tint = PubkyColors.MutedForeground, modifier = Modifier.size(36.dp))
        Text(
            stringResource(messageFor(error)),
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
            modifier = Modifier.testTag(TestTags.SEARCH.retry),
        )
    }
}

@Composable
private fun Nothing(detail: String) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(Spacing.s3),
        modifier = Modifier.fillMaxWidth().padding(vertical = Spacing.s8).testTag(TestTags.SEARCH.empty).semantics { liveRegion = LiveRegionMode.Polite },
    ) {
        Text(stringResource(R.string.search_empty_title), style = MaterialTheme.typography.headlineLarge, textAlign = TextAlign.Center, modifier = Modifier.semantics { heading() })
        Text(detail, style = MaterialTheme.typography.bodyLarge, color = PubkyColors.MutedForeground, textAlign = TextAlign.Center)
    }
}

private const val POST = "post:"
private const val COLLECTION = "collection:"
private val TARGET = 48.dp
private val FieldShape = RoundedCornerShape(24.dp)
