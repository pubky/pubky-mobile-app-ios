package app.pubky.profile

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pubky.R
import app.pubky.home.CardShape
import app.pubky.home.CentredState
import app.pubky.home.EmptyList
import app.pubky.home.FailedFirstLoad
import app.pubky.home.LabelStyle
import app.pubky.home.LoadMoreAtEnd
import app.pubky.home.LoadPhase
import app.pubky.home.LocalOpenTag
import app.pubky.home.REFLOW_FONT_SCALE
import app.pubky.home.RefreshableList
import app.pubky.home.TagStyle
import app.pubky.home.Tags
import app.pubky.home.pagingRow
import app.pubky.home.shortPubky
import app.pubky.hot.TagButton
import app.pubky.nexus.NexusTag
import app.pubky.nexus.NexusUser
import app.pubky.posttext.PostLink
import app.pubky.ui.Avatar
import app.pubky.ui.ListTags
import app.pubky.ui.TestTags
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.Spacing
import java.util.Locale

/** Followers, following or friends (iOS `UserListView`): their cards, paged, and the list's states. */
@Composable
internal fun UserList(
    holder: UserListViewModel,
    tags: ListTags,
    emptyTitle: String,
    emptyDetail: String,
    openProfile: (PostLink.Profile) -> Unit,
) {
    val state by holder.state.collectAsStateWithLifecycle()
    LaunchedEffect(holder) { holder.onAppear() }
    when (val phase = state.phase) {
        LoadPhase.Idle, LoadPhase.Loading -> CentredState(tags.loading) { CircularProgressIndicator(color = PubkyColors.Brand) }
        is LoadPhase.Failed -> FailedFirstLoad(phase.error, tags) { holder.refresh() }
        LoadPhase.Loaded -> if (state.users.isEmpty()) {
            EmptyList(emptyTitle, emptyDetail, tags)
        } else {
            People(holder, state, tags, openProfile)
        }
    }
}

@Composable
private fun People(holder: UserListViewModel, state: UserListState, tags: ListTags, openProfile: (PostLink.Profile) -> Unit) {
    // Made only with the list, so a position restored after process death finds its rows.
    val listState = rememberLazyListState()
    LoadMoreAtEnd(listState, state.generation, state.users.lastOrNull()?.details?.id, state.consumed) { holder.loadMore() }
    RefreshableList(refresh = { holder.refresh().join() }) { refreshAction ->
        LazyColumn(
            state = listState,
            contentPadding = PaddingValues(horizontal = Spacing.s4, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(Spacing.s3),
            modifier = Modifier.fillMaxSize().testTag(tags.list).semantics { customActions = listOf(refreshAction) },
        ) {
            items(state.users, key = { it.details.id }, contentType = { "user" }) { UserCard(it, holder.viewer, openProfile) }
            pagingRow(state.isLoadingMore, state.pagingError != null, tags) { holder.loadMore() }
        }
    }
}

/**
 * iOS `UserCardView`: who they are, two figures, their two top tags and Follow. The whole card is one button that opens their
 * profile, where on iOS only the person's row is; Follow lies on it and is a button of its own.
 */
@Composable
internal fun UserCard(user: NexusUser, viewer: String, openProfile: (PostLink.Profile) -> Unit) {
    val details = user.details
    val name = shownName(details)
    val large = LocalDensity.current.fontScale >= REFLOW_FONT_SCALE
    Column(
        verticalArrangement = Arrangement.spacedBy(Spacing.s3),
        modifier = Modifier
            .fillMaxWidth()
            .testTag(TestTags.userCard(details.id))
            .semantics(mergeDescendants = true) {}
            .clip(CardShape)
            .background(PubkyColors.Card)
            .clickable(onClickLabel = stringResource(R.string.post_a11y_open_profile, name), role = Role.Button) {
                openProfile(PostLink.Profile(details.id))
            }
            .padding(Spacing.s6),
    ) {
        val stats = @Composable {
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.s3)) {
                Stat(stringResource(R.string.user_card_tags), user.counts.tagged)
                Stat(stringResource(R.string.user_card_posts), user.counts.posts)
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.s2)) {
            Avatar(name = details.name.trim().ifEmpty { null }, size = 32.dp, user = details)
            Column(Modifier.weight(1f)) {
                Text(
                    text = name,
                    style = TagStyle,
                    color = PubkyColors.Foreground,
                    maxLines = if (large) Int.MAX_VALUE else 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = shortPubky(details.id).uppercase(Locale.ROOT),
                    style = LabelStyle,
                    color = PubkyColors.MutedForeground,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.clearAndSetSemantics {},
                )
            }
            if (!large) stats()
        }
        if (large) stats()
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.s3), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { UserTags(user.tags.take(2), viewer) }
            FollowCircle(user)
        }
    }
}

/** Each opens Search with it, as iOS's opens the tag's feed, and those [viewer] gave them too are marked; labels where there is no Search. */
@Composable
private fun UserTags(tags: List<NexusTag>, viewer: String) {
    val open = LocalOpenTag.current
    when {
        tags.isEmpty() -> Unit
        open == null -> Tags(tags)
        else -> FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.s2)) {
            for (tag in tags) TagButton(tag, TestTags.tagChip(tag.label), tag.isTaggedBy(viewer), open)
        }
    }
}

/** A caption over its figure, said as one ("Posts, 12"). */
@Composable
internal fun Stat(label: String, value: Long) {
    val spoken = stringResource(R.string.profile_tab_with_count, label, value)
    Column(Modifier.clearAndSetSemantics { text = AnnotatedString(spoken) }) {
        Text(label.uppercase(Locale.ROOT), style = LabelStyle, color = PubkyColors.MutedForeground)
        Text(value.toString(), style = TagStyle, color = PubkyColors.Foreground)
    }
}
