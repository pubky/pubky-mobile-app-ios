package app.pubky.profile

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pubky.R
import app.pubky.home.CentredState
import app.pubky.home.EmptyList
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
 * stand in until the first page arrives. As on iOS it does not refresh, and while the profile itself is not there it
 * waits for it.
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
    when {
        user == null || (restoring && !state.hasLoaded && state.pagingError == null) ->
            CentredState(tags.loading) { CircularProgressIndicator(color = PubkyColors.Brand) }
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
            LoadMoreAtEnd(listState, generation = 0, lastKey = last, count = shown.size) { holder.loadMore() }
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

/** iOS `TaggedTagRow`: the tag, up to five of the people who applied it, each opening their profile, and how many more. */
@Composable
private fun TaggedRow(tag: NexusTag, taggers: Map<String, NexusUserDetails>, openProfile: (PostLink.Profile) -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.s3),
        modifier = Modifier.fillMaxWidth().heightIn(min = 40.dp).testTag(TestTags.profileTag(tag.label)),
    ) {
        Box(Modifier.weight(1f)) { TagLabel(tag) }
        // Beside each other, where iOS overlaps them by 8 pt, so that a tap finds the one it is meant for.
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.s1), verticalAlignment = Alignment.CenterVertically) {
            for (pubky in tag.taggers.distinct().take(TAGGERS_SHOWN)) {
                val details = taggers[pubky]
                val name = details?.let { shownName(it) } ?: shortPubky(pubky)
                val spoken = stringResource(R.string.post_a11y_open_profile, name)
                Box(
                    Modifier
                        .testTag(TestTags.tagger(tag.label, pubky))
                        .clip(CircleShape)
                        .clickable(role = Role.Button) { openProfile(PostLink.Profile(pubky)) }
                        .semantics { contentDescription = spoken },
                ) {
                    Avatar(name = if (details == null) pubky else details.name.trim().ifEmpty { null }, size = 28.dp)
                }
            }
            val more = tag.taggersCount - TAGGERS_SHOWN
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

private const val TAGGERS_SHOWN = 5
