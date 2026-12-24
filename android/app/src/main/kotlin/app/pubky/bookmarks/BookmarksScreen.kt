package app.pubky.bookmarks

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.viewmodel.compose.viewModel
import app.pubky.R
import app.pubky.home.HomeTimelineViewModel
import app.pubky.home.TimelineList
import app.pubky.nexus.NexusReader
import app.pubky.posttext.PostLink
import app.pubky.ui.ScreenTopBar
import app.pubky.ui.TestTags
import app.pubky.ui.pane

/**
 * Everything the viewer saved, newest first (iOS `BookmarksScreen`). A list as Home's, which keeps its place as Home does; what is in it
 * comes from the viewer's homeserver ([Bookmarks.addresses]), and Nexus gives the posts.
 */
@Composable
internal fun BookmarksScreen(
    reader: NexusReader,
    bookmarks: Bookmarks,
    openPost: (PostLink.Post) -> Unit,
    openProfile: (PostLink.Profile) -> Unit,
    back: () -> Unit,
) = key(reader.viewer) {
    val holder: HomeTimelineViewModel = viewModel(
        key = "bookmarks:${reader.viewer}",
        factory = HomeTimelineViewModel.bookmarksFactory(reader, Bookmarks.bookmarksFilter(), bookmarks::addresses),
    )
    val title = stringResource(R.string.bookmarks_title)
    Column(Modifier.fillMaxSize().testTag(TestTags.SCREEN_BOOKMARKS).pane(title)) {
        ScreenTopBar(title, back, TestTags.BOOKMARKS_BACK)
        Box(Modifier.fillMaxSize()) {
            TimelineList(
                holder = holder,
                viewer = reader.viewer,
                tags = TestTags.BOOKMARKS,
                emptyTitle = stringResource(R.string.bookmarks_empty_title),
                emptyDetail = stringResource(R.string.bookmarks_empty_detail),
                openPost = openPost,
                openProfile = openProfile,
            )
        }
    }
}
