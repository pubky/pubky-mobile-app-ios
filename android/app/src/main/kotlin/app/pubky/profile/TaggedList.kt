package app.pubky.profile

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pubky.R
import app.pubky.home.CentredState
import app.pubky.home.EmptyList
import app.pubky.home.FailedFirstLoad
import app.pubky.home.LabelStyle
import app.pubky.home.LoadMoreAtEnd
import app.pubky.home.TagLabel
import app.pubky.home.pagingRow
import app.pubky.home.shortPubky
import app.pubky.nexus.NexusTag
import app.pubky.nexus.NexusUser
import app.pubky.nexus.NexusUserDetails
import app.pubky.posttext.PostLink
import app.pubky.ui.Avatar
import app.pubky.ui.ListTags
import app.pubky.ui.TestTags
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.Spacing

/**
 * The Tagged tab (iOS `TaggedTabView`): every tag with who applied it, a page at a time. The user view's own five tags
 * stand in until the first page arrives; when it has none, the first page loads, or fails, as any other list's. As on iOS
 * the tab does not refresh, and while the profile itself is not there it waits for it.
 */
@Composable
internal fun TaggedList(holder: ProfileTagsViewModel, user: NexusUser?, tags: ListTags, openProfile: (PostLink.Profile) -> Unit) {
    val state by holder.state.collectAsStateWithLifecycle()
    val known = user != null
    LaunchedEffect(holder, known) { if (known) holder.onAppear() }
    val shown = if (state.hasLoaded) state.tags else user?.tags.orEmpty()
    // As the other lists' positions, kept through process death: the first page's rows must be there to return to.
    val listState = rememberLazyListState()
    val restoring = remember { listState.firstVisibleItemIndex > 0 }
    val failure = state.pagingError
    when {
        user == null || (!state.hasLoaded && failure == null && (restoring || shown.isEmpty())) ->
            CentredState(tags.loading) { CircularProgressIndicator(color = PubkyColors.Brand) }
        !state.hasLoaded && failure != null && shown.isEmpty() -> FailedFirstLoad(failure, tags) { holder.loadMore() }
        shown.isEmpty() -> EmptyList(
            stringResource(R.string.profile_tagged_empty_title),
            stringResource(R.string.profile_tagged_empty),
            tags,
        )
        else -> {
            val taggers = remember(shown) { shown.flatMapTo(LinkedHashSet()) { it.taggers.take(TAGGERS_SHOWN) } }
            LaunchedEffect(holder, taggers) { holder.loadTaggers(taggers) }
            // The list is not Nexus's until the first page is in, which is asked for already.
            val last = if (state.hasLoaded) shown.last().label else null
            LoadMoreAtEnd(listState, generation = 0, lastKey = last, progress = state.consumed) { holder.loadMore() }
            LazyColumn(
                state = listState,
                contentPadding = PaddingValues(horizontal = Spacing.s4, vertical = Spacing.s1),
                verticalArrangement = Arrangement.spacedBy(Spacing.s2),
                modifier = Modifier.fillMaxSize().testTag(tags.list),
            ) {
                items(shown, key = { it.label }, contentType = { "tag" }) { TaggedRow(it, state.taggers, openProfile) }
                pagingRow(state.isLoadingMore && state.hasLoaded, state.pagingError != null, tags) { holder.loadMore() }
            }
        }
    }
}

/**
 * iOS `TaggedTagRow`: the tag, up to five of the people who applied it, each opening their profile, and how many more. The
 * people go under the tag, on as many lines as they need, where they do not fit beside it.
 */
@Composable
private fun TaggedRow(tag: NexusTag, taggers: Map<String, NexusUserDetails>, openProfile: (PostLink.Profile) -> Unit) {
    FlowRow(
        horizontalArrangement = Arrangement.SpaceBetween,
        itemVerticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().testTag(TestTags.profileTag(tag.label)),
    ) {
        TagLabel(tag, Modifier.testTag(TestTags.profileTagLabel(tag.label)))
        val more = tag.taggersCount - TAGGERS_SHOWN
        // Without "+N" after it, the last picture ends at the row's edge, as "+N" does; its target goes on past it.
        FlowRow(
            itemVerticalAlignment = Alignment.CenterVertically,
            modifier = if (more > 0) Modifier else Modifier.reachingPastItsEnd((TAGGER_TARGET - TAGGER_PICTURE) / 2),
        ) {
            for (pubky in tag.taggers.distinct().take(TAGGERS_SHOWN)) {
                val details = taggers[pubky]
                val name = details?.let { shownName(it) } ?: shortPubky(pubky)
                val spoken = stringResource(R.string.post_a11y_open_profile, name)
                // Beside each other, where iOS overlaps them by 8 pt, each in a target of its own.
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .testTag(TestTags.tagger(tag.label, pubky))
                        .size(TAGGER_TARGET)
                        .clip(CircleShape)
                        .clickable(role = Role.Button) { openProfile(PostLink.Profile(pubky)) }
                        .semantics { contentDescription = spoken },
                ) {
                    Avatar(name = if (details == null) pubky else details.name.trim().ifEmpty { null }, size = TAGGER_PICTURE, user = details)
                }
            }
            if (more > 0) {
                val spoken = pluralStringResource(R.plurals.profile_a11y_more_taggers, more.toInt(), more)
                Text(
                    text = stringResource(R.string.profile_more_taggers, more),
                    style = LabelStyle,
                    color = PubkyColors.MutedForeground,
                    modifier = Modifier.padding(start = Spacing.s1).semantics { contentDescription = spoken },
                )
            }
        }
    }
}

/** Takes [by] less room than it needs, and draws and takes taps over that much of what comes after its end. */
private fun Modifier.reachingPastItsEnd(by: Dp): Modifier = layout { measurable, constraints ->
    val placeable = measurable.measure(constraints)
    layout((placeable.width - by.roundToPx()).coerceAtLeast(0), placeable.height) { placeable.placeRelative(0, 0) }
}

private val TAGGER_TARGET = 48.dp
private val TAGGER_PICTURE = 28.dp
private const val TAGGERS_SHOWN = 5
