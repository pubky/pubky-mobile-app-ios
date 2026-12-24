package app.pubky.collections

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import app.pubky.R
import app.pubky.bookmarks.Bookmarks
import app.pubky.home.BodyStyle
import app.pubky.home.CardShape
import app.pubky.home.CardTitleStyle
import app.pubky.home.CountCapsule
import app.pubky.home.RefreshableList
import app.pubky.nexus.NexusReader
import app.pubky.ui.ScreenTopBar
import app.pubky.ui.TestTags
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.Spacing

/** The Collections destination (iOS `CollectionsView`). So far it has the way to the viewer's Bookmarks. */
@Composable
internal fun CollectionsRoute(reader: NexusReader, bookmarks: Bookmarks, openBookmarks: () -> Unit) = key(reader.viewer) {
    val holder: CollectionsViewModel = viewModel(key = "collections:${reader.viewer}", factory = CollectionsViewModel.factory(reader))
    LaunchedEffect(holder) { holder.onAppear() }
    Column(Modifier.fillMaxSize().testTag(TestTags.SCREEN_COLLECTIONS)) {
        ScreenTopBar(stringResource(R.string.destination_collections), back = null, backTag = "")
        RefreshableList(refresh = { holder.refresh().join() }) { refreshAction ->
            LazyColumn(
                contentPadding = PaddingValues(horizontal = Spacing.s4, vertical = Spacing.s3),
                verticalArrangement = Arrangement.spacedBy(Spacing.s3),
                modifier = Modifier.fillMaxSize().testTag(TestTags.COLLECTIONS_LIST).semantics { customActions = listOf(refreshAction) },
            ) {
                item(key = "bookmarks") { BookmarksCard(bookmarks.count(holder.bookmarkCount), openBookmarks) }
            }
        }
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
