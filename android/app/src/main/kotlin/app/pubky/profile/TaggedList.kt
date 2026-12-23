package app.pubky.profile

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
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
import app.pubky.home.FailedFirstLoad
import app.pubky.home.LabelStyle
import app.pubky.home.LoadMoreAtEnd
import app.pubky.home.LocalOpenTag
import app.pubky.home.TagChip
import app.pubky.home.TagLabel
import app.pubky.home.pagingRow
import app.pubky.home.shortPubky
import app.pubky.nexus.NexusTag
import app.pubky.nexus.NexusUser
import app.pubky.nexus.NexusUserDetails
import app.pubky.posttext.PostLink
import app.pubky.social.LocalTagging
import app.pubky.social.TagTarget
import app.pubky.social.Tagging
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
    val nexus = if (state.hasLoaded) state.tags else user?.tags.orEmpty()
    val target = remember(user?.details?.id) { TagTarget(user?.details?.id.orEmpty()) }
    val tagging = LocalTagging.current
    val shown = tagging?.own?.shown(target, nexus) ?: nexus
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
            val last = if (state.hasLoaded) nexus.lastOrNull()?.label else null
            LoadMoreAtEnd(listState, generation = 0, lastKey = last, progress = state.consumed) { holder.loadMore() }
            LazyColumn(
                state = listState,
                contentPadding = PaddingValues(horizontal = Spacing.s4, vertical = Spacing.s1),
                verticalArrangement = Arrangement.spacedBy(Spacing.s2),
                modifier = Modifier.fillMaxSize().testTag(tags.list),
            ) {
                items(shown, key = { it.label }, contentType = { "tag" }) { TaggedRow(it, state.taggers, openProfile, tagging, target, nexus) }
                pagingRow(state.isLoadingMore && state.hasLoaded, state.pagingError != null, tags) { holder.loadMore() }
            }
        }
    }
}

/**
 * iOS `TaggedTagRow`: the tag, which with [tagging] adds or removes the viewer's own, up to five of the people who applied it, each opening their profile, and how many more. The
 * people go under the tag, still at the end, where they do not fit beside it.
 */
@Composable
internal fun TaggedRow(
    tag: NexusTag,
    taggers: Map<String, NexusUserDetails>,
    /** Null leaves the people without a way to open them. */
    openProfile: ((PostLink.Profile) -> Unit)?,
    /** Null where nothing can be written: the tag is a label then. */
    tagging: Tagging?,
    target: TagTarget,
    /** The tags of [target] as Nexus gave them. */
    nexus: List<NexusTag>,
) {
    val people = tag.taggers.distinct().take(TAGGERS_SHOWN)
    val more = tag.taggersCount - TAGGERS_SHOWN
    TagAndPeople(
        tag = {
            val name = TestTags.profileTagLabel(tag.label)
            Row(verticalAlignment = Alignment.CenterVertically) {
                // Measured after the button, so that a long label is shortened and the button keeps its size.
                Box(Modifier.weight(1f, fill = false)) {
                    if (tagging == null) TagLabel(tag, Modifier.testTag(name)) else TagChip(tagging, target, tag, nexus, name)
                }
                LocalOpenTag.current?.let { SearchTagButton(tag.label, it) }
            }
        },
        pictures = people.size,
        modifier = Modifier.fillMaxWidth().testTag(TestTags.profileTag(tag.label)),
    ) {
        for (pubky in people) {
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
                    .then(if (openProfile == null) Modifier else Modifier.clickable(role = Role.Button) { openProfile(PostLink.Profile(pubky)) })
                    // An item of its own also in a card's panel.
                    .semantics(mergeDescendants = true) { contentDescription = spoken },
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
                modifier = Modifier
                    .padding(start = Spacing.s1)
                    .testTag(TestTags.moreTaggers(tag.label))
                    .semantics(mergeDescendants = true) { contentDescription = spoken },
            )
        }
    }
}

/** iOS's button beside a tag on a profile: opens Search with it. 32 dp to look at and 48 dp to touch. */
@Composable
private fun SearchTagButton(label: String, open: (String) -> Unit) {
    val spoken = stringResource(R.string.profile_a11y_search_tag, label)
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .testTag(TestTags.profileSearchTag(label))
            .size(TAGGER_TARGET)
            .clip(CircleShape)
            .clickable(role = Role.Button) { open(label) }
            .semantics { contentDescription = spoken },
    ) {
        Box(Modifier.size(32.dp).background(PubkyColors.Secondary, CircleShape), contentAlignment = Alignment.Center) {
            Icon(painterResource(R.drawable.ic_search), contentDescription = null, tint = PubkyColors.SecondaryForeground, modifier = Modifier.size(16.dp))
        }
    }
}

/**
 * The tag at the start, and at the end [people]: the first [pictures] of them pictures in their targets, then "+N" if there
 * are more. Beside the tag where all fit, else under it, on as many lines as they need. Every line ends at the same edge to the
 * eye: a picture that is last on its line ends there, and its wider target goes on past it.
 */
@Composable
private fun TagAndPeople(tag: @Composable () -> Unit, pictures: Int, modifier: Modifier, people: @Composable () -> Unit) {
    Layout(contents = listOf(tag, people), modifier = modifier) { (tags, others), constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val label = tags.single().measure(loose)
        val placeables = others.map { it.measure(loose) }
        val past = ((TAGGER_TARGET - TAGGER_PICTURE) / 2).roundToPx()
        fun pastTheEnd(line: List<Int>): Int = if (line.last() < pictures) past else 0
        fun widthOf(line: List<Int>): Int = line.sumOf { placeables[it].width } - pastTheEnd(line)

        val width = constraints.maxWidth
        val lines = mutableListOf<List<Int>>()
        for (index in placeables.indices) {
            val longer = lines.lastOrNull()?.plus(index)
            if (longer != null && widthOf(longer) <= width) lines[lines.lastIndex] = longer else lines += listOf(index)
        }
        val beside = lines.isEmpty() || (lines.size == 1 && label.width + widthOf(lines.single()) <= width)
        val heights = lines.map { line -> line.maxOf { placeables[it].height } }
        val first = if (beside) maxOf(label.height, heights.firstOrNull() ?: 0) else label.height
        layout(width, if (beside) first else first + heights.sum()) {
            label.placeRelative(0, (first - label.height) / 2)
            var top = if (beside) 0 else first
            lines.forEachIndexed { index, line ->
                val height = if (beside) first else heights[index]
                var start = width - widthOf(line)
                for (person in line) {
                    placeables[person].placeRelative(start, top + (height - placeables[person].height) / 2)
                    start += placeables[person].width
                }
                top += height
            }
        }
    }
}

private val TAGGER_TARGET = 48.dp
private val TAGGER_PICTURE = 28.dp
internal const val TAGGERS_SHOWN = 5
