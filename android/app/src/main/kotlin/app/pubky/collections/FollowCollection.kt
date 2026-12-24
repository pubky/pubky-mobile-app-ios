package app.pubky.collections

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import app.pubky.R
import app.pubky.bookmarks.LocalBookmarks
import app.pubky.nexus.TimelinePost
import app.pubky.ui.PubkyButton
import app.pubky.ui.PubkyButtonSize
import app.pubky.ui.PubkyButtonVariant
import app.pubky.ui.TestTags

/** Follow or Unfollow, in the card of the collection [post] on its own page (iOS `CollectionHeroActions`); nothing on the viewer's own, or where nothing can be written. */
@Composable
internal fun FollowCollection(post: TimelinePost, viewer: String) {
    val bookmarks = LocalBookmarks.current ?: return
    if (post.details.author == viewer) return
    val isFollowing = bookmarks.isSaved(post)
    PubkyButton(
        text = stringResource(if (isFollowing) R.string.collection_unfollow else R.string.collection_follow),
        onClick = { bookmarks.follow(post) },
        variant = PubkyButtonVariant.Secondary,
        modifier = Modifier.testTag(TestTags.COLLECTION_FOLLOW),
        size = PubkyButtonSize.Small,
        fullWidth = false,
        enabled = !bookmarks.isPending(post),
        icon = if (isFollowing) R.drawable.ic_minus else R.drawable.ic_plus,
    )
}
