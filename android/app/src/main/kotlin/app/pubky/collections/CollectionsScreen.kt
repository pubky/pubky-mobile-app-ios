package app.pubky.collections

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.pubky.R
import app.pubky.bookmarks.Bookmarks
import app.pubky.compose.LocalOwnPosts
import app.pubky.home.BodyStyle
import app.pubky.home.CardShape
import app.pubky.home.CardTitleStyle
import app.pubky.home.CountCapsule
import app.pubky.home.HomeTimelineViewModel
import app.pubky.home.LoadPhase
import app.pubky.home.PostCard
import app.pubky.home.REFLOW_FONT_SCALE
import app.pubky.home.RefreshableList
import app.pubky.home.anchorOf
import app.pubky.home.messageFor
import app.pubky.nexus.NexusReader
import app.pubky.nexus.NexusUserDetails
import app.pubky.posttext.PostLink
import app.pubky.profile.SectionTitle
import app.pubky.ui.Avatar
import app.pubky.ui.PubkyButton
import app.pubky.ui.PubkyButtonSize
import app.pubky.ui.PubkyButtonVariant
import app.pubky.ui.ScreenTopBar
import app.pubky.ui.TestTags
import app.pubky.ui.pane
import app.pubky.ui.theme.CaptionStyle
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.Spacing
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.joinAll

/**
 * The Collections destination (iOS `CollectionsView`): the viewer's collections under their Bookmarks, those they follow, and the most popular ones. Each
 * section is a list of its own, a page at a time; the viewer's is their [curation]'s, which the "Save post" sheet shows too.
 */
@Composable
internal fun CollectionsRoute(
    reader: NexusReader,
    bookmarks: Bookmarks,
    curation: CollectionCuration?,
    openBookmarks: () -> Unit,
    openPost: (PostLink.Post) -> Unit,
    openProfile: (PostLink.Profile) -> Unit,
) = key(reader.viewer) {
    val holder: CollectionsViewModel = viewModel(key = "collections:${reader.viewer}", factory = CollectionsViewModel.factory(reader))
    val feeds = CollectionsSection.entries.associateWith { section ->
        if (section == CollectionsSection.MINE && curation != null) curation.list
        else viewModel<HomeTimelineViewModel>(
            key = "${section.tag}:${reader.viewer}",
            factory = HomeTimelineViewModel.bookmarksFactory(reader, section.filter(reader.viewer), bookmarks::addresses),
        )
    }
    val states = feeds.mapValues { it.value.state.collectAsStateWithLifecycle().value }
    LaunchedEffect(holder) {
        holder.onAppear()
        feeds.values.forEach { it.onAppear() }
    }
    val deleted = LocalOwnPosts.current?.deleted
    val rows = collectionsRows(states, canCreate = curation != null) { state ->
        val hidden = bookmarks.hidden(state.filter, state.posts)
        if (state.filter == CollectionsSection.MINE.filter(reader.viewer) && curation != null) return@collectionsRows curation.collections
        val posts = bookmarks.onTop(state.filter, state.posts) + state.posts.filterNot { it.id in hidden }
        deleted?.visible(posts) ?: posts
    }
    val listState = rememberLazyListState()
    KeepPlace(holder, listState, rows, isLoaded = states.values.none { it.phase == LoadPhase.Idle || it.phase == LoadPhase.Loading })

    val title = stringResource(R.string.destination_collections)
    Column(Modifier.fillMaxSize().testTag(TestTags.SCREEN_COLLECTIONS).pane(title)) {
        ScreenTopBar(title, back = null, backTag = "")
        RefreshableList(refresh = { (feeds.values.map { it.refresh() } + holder.refresh()).joinAll() }) { refreshAction ->
            val now = remember(states.values.map { it.generation to it.posts.size }) { System.currentTimeMillis() }
            LazyColumn(
                state = listState,
                contentPadding = PaddingValues(horizontal = Spacing.s4, vertical = Spacing.s3),
                verticalArrangement = Arrangement.spacedBy(Spacing.s3),
                modifier = Modifier.fillMaxSize().testTag(TestTags.COLLECTIONS_LIST).semantics { customActions = listOf(refreshAction) },
            ) {
                items(rows, key = { it.key }, contentType = { it.javaClass }) { row ->
                    when (row) {
                        is CollectionsRow.Title -> SectionHeading(row.section, holder.profile?.details, curation)
                        CollectionsRow.BookmarksCard -> BookmarksCard(bookmarks.count(holder.profile?.counts?.bookmarks), openBookmarks)
                        is CollectionsRow.Card ->
                            PostCard(row.post, reader.viewer, now, mentionNames = feeds.getValue(row.section).mentionNames, openPost = openPost, openProfile = openProfile)
                        is CollectionsRow.Status -> SectionStatus(row)
                        CollectionsRow.New -> if (curation != null) NewCollectionCard(curation)
                        is CollectionsRow.Empty -> Text(
                            stringResource(R.string.collections_discover_empty),
                            style = BodyStyle,
                            color = PubkyColors.MutedForeground,
                            modifier = Modifier.testTag(TestTags.collectionsStatus(row.section.tag)),
                        )
                        is CollectionsRow.More -> PubkyButton(
                            text = stringResource(R.string.collections_more),
                            onClick = { feeds.getValue(row.section).loadMore() },
                            variant = PubkyButtonVariant.Outline,
                            modifier = Modifier.testTag(TestTags.collectionsMore(row.section.tag)),
                            size = PubkyButtonSize.Small,
                            enabled = !row.isLoading,
                            busy = row.isLoading,
                        )
                    }
                }
            }
        }
    }
}

/** Records the row at the top, and after process death returns to it once every section [isLoaded], or to the top when it is not there any more. */
@Composable
private fun KeepPlace(holder: CollectionsViewModel, listState: LazyListState, rows: List<CollectionsRow>, isLoaded: Boolean) {
    var isSettled by remember(holder) { mutableStateOf(holder.restoredAnchor == null) }
    LaunchedEffect(holder, listState) {
        snapshotFlow { if (isSettled) anchorOf(listState) else null }.filterNotNull().distinctUntilChanged().collect { holder.onScrolled(it) }
    }
    LaunchedEffect(holder, isLoaded) {
        val anchor = holder.restoredAnchor
        if (!isLoaded || anchor == null) return@LaunchedEffect
        val index = rows.indexOfFirst { it.key == anchor.postId }
        if (index >= 0) listState.scrollToItem(index, anchor.offset) else listState.scrollToItem(0)
        holder.consumeRestoredAnchor()
        isSettled = true
    }
}

/** A section's title, the viewer's with their picture and "New". */
@Composable
private fun SectionHeading(section: CollectionsSection, viewer: NexusUserDetails?, curation: CollectionCuration?) {
    val isMine = section == CollectionsSection.MINE
    // Large letters leave the button no room beside them.
    val large = LocalDensity.current.fontScale >= REFLOW_FONT_SCALE
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.s2), modifier = Modifier.padding(top = if (isMine) 0.dp else Spacing.s3)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.s3),
            modifier = Modifier.fillMaxWidth(),
        ) {
            SectionTitle(stringResource(section.title), Modifier.weight(1f, fill = false).testTag(section.tag))
            if (isMine) Avatar(name = viewer?.name, size = 32.dp, user = viewer)
            if (isMine && curation != null && !large) NewCollectionButton(curation)
        }
        if (isMine && curation != null && large) NewCollectionButton(curation)
    }
}

/** iOS's 80 points of spinner, or why the section could not be loaded; pulling the list down asks again. */
@Composable
private fun SectionStatus(status: CollectionsRow.Status) {
    val tagged = Modifier.testTag(TestTags.collectionsStatus(status.section.tag))
    if (status.error == null) {
        Box(contentAlignment = Alignment.Center, modifier = tagged.fillMaxWidth().height(80.dp)) { CircularProgressIndicator(color = PubkyColors.Brand) }
    } else {
        Text(
            stringResource(messageFor(status.error)),
            style = CaptionStyle,
            color = PubkyColors.MutedForeground,
            modifier = tagged.semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
}

/** Figma "Pubky / Post / Collection", its Bookmarks variant: one button, with how many posts it has ([count]) when that is known. */
@Composable
internal fun BookmarksCard(count: Long?, open: () -> Unit) {
    Column(
        verticalArrangement = Arrangement.spacedBy(Spacing.s3),
        modifier = Modifier
            .fillMaxWidth()
            .testTag(TestTags.BOOKMARKS_CARD)
            .clip(CardShape)
            .background(PubkyColors.Card)
            .clickable(role = Role.Button, onClick = open)
            .padding(Spacing.s6),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.s2)) {
            Icon(painterResource(R.drawable.ic_bookmark), contentDescription = null, tint = PubkyColors.Foreground, modifier = Modifier.size(24.dp))
            Text(stringResource(R.string.bookmarks_title), style = CardTitleStyle, color = PubkyColors.Foreground)
        }
        if (count == null) {
            CountCapsule(stringResource(R.string.bookmarks_uncounted), stringResource(R.string.bookmarks_a11y_uncounted))
        } else {
            val posts = count.toInt()
            CountCapsule(pluralStringResource(R.plurals.collection_posts, posts, posts), pluralStringResource(R.plurals.collection_a11y_posts, posts, posts))
        }
        Text(stringResource(R.string.bookmarks_detail), style = BodyStyle, color = PubkyColors.SecondaryForeground)
    }
}
