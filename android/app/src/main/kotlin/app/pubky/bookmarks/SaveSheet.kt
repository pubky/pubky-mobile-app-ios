package app.pubky.bookmarks

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.pubky.R
import app.pubky.collections.CollectionCuration
import app.pubky.collections.CollectionTargets
import app.pubky.compose.Banner
import app.pubky.home.BodyStyle
import app.pubky.home.CardShape
import app.pubky.home.CardTitleStyle
import app.pubky.nexus.TimelinePost
import app.pubky.profile.ProfileSheet
import app.pubky.ui.SectionLabel
import app.pubky.ui.TestTags
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.Spacing
import kotlinx.coroutines.delay

/**
 * "Save post" (iOS `PostSaveSheet`), over the app while [bookmarks] has a post for it. It belongs to the shell and not to the card that
 * opened it, so it survives a rotation and the card's list. Its own banner says what a press came to: the shell's would be behind it.
 */
@Composable
internal fun SaveSheet(bookmarks: Bookmarks, collections: CollectionCuration? = null) {
    LaunchedEffect(bookmarks, collections) {
        bookmarks.sync()
        collections?.load()
    }
    val post = bookmarks.sheet
    LaunchedEffect(collections, post?.id) { if (post == null) collections?.sheetClosed() else collections?.sheetOpened(post) }
    // Stays drawn while the sheet slides away.
    var last by remember { mutableStateOf(post) }
    LaunchedEffect(post) { if (post != null) last = post }
    ProfileSheet(stringResource(R.string.save_title), isOpen = post != null, close = bookmarks::closeSheet) { (post ?: last)?.let { SaveTargets(it, bookmarks, collections) } }
}

/** What the sheet holds. Split from it so a test can size it: a sheet is a window of its own and ignores a test's size. */
@Composable
internal fun SaveTargets(post: TimelinePost, bookmarks: Bookmarks, collections: CollectionCuration? = null) {
    // Counted, as the room can change and be the same again before this is composed.
    var resizes by remember { mutableIntStateOf(0) }
    // Above the keyboard, which the name of a new collection brings up.
    Column(Modifier.fillMaxWidth().testTag(TestTags.SAVE_SHEET).imePadding().padding(bottom = Spacing.s6)) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = Spacing.s4, end = Spacing.s2, bottom = Spacing.s2)) {
            Text(stringResource(R.string.save_title), style = CardTitleStyle, color = PubkyColors.Foreground, modifier = Modifier.weight(1f).semantics { heading() })
            IconButton(onClick = bookmarks::closeSheet, modifier = Modifier.testTag(TestTags.SAVE_CLOSE)) {
                Icon(painterResource(R.drawable.ic_x), stringResource(R.string.save_close), tint = PubkyColors.Foreground, modifier = Modifier.size(20.dp))
            }
        }
        Column(
            verticalArrangement = Arrangement.spacedBy(Spacing.s3),
            modifier = Modifier.weight(1f, fill = false).onSizeChanged { resizes++ }.verticalScroll(rememberScrollState()).padding(horizontal = Spacing.s4),
        ) {
            SectionLabel(stringResource(R.string.save_section), Modifier.semantics { heading() })
            SaveTarget(
                icon = R.drawable.ic_bookmark,
                title = stringResource(R.string.bookmarks_title),
                isSaved = bookmarks.isSaved(post),
                isBusy = bookmarks.isPending(post),
                tag = TestTags.SAVE_BOOKMARKS,
            ) { bookmarks.toggle(post) }
            if (collections != null) CollectionTargets(post, collections, resizes)
        }
        bookmarks.notice?.let { BookmarkBanner(it, { bookmarks.dismissNotice(it) }, Modifier.padding(top = Spacing.s3).testTag(TestTags.SAVE_NOTICE)) }
    }
}

/** Somewhere a post can be saved: a check when it is there, a spinner while that changes. */
@Composable
internal fun SaveTarget(@DrawableRes icon: Int, title: String, isSaved: Boolean, isBusy: Boolean, tag: String, toggle: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.s3),
        modifier = Modifier
            .fillMaxWidth()
            .testTag(tag)
            .clip(CardShape)
            .background(PubkyColors.Card)
            .toggleable(isSaved, enabled = !isBusy, role = Role.Checkbox) { toggle() }
            .heightIn(min = 52.dp)
            .padding(horizontal = Spacing.s4),
    ) {
        Icon(painterResource(icon), contentDescription = null, tint = PubkyColors.Foreground, modifier = Modifier.size(20.dp))
        Text(title, style = BodyStyle, color = PubkyColors.Foreground, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        if (isBusy) {
            CircularProgressIndicator(color = PubkyColors.MutedForeground, strokeWidth = 2.dp, modifier = Modifier.size(20.dp).clearAndSetSemantics {})
        } else if (isSaved) {
            Icon(painterResource(R.drawable.ic_check), contentDescription = null, tint = PubkyColors.Brand, modifier = Modifier.size(16.dp))
        }
    }
}

/** For iOS's four seconds, or five for a failure, or as long as an accessibility service asks for. */
@Composable
internal fun BookmarkBanner(notice: BookmarkNotice, dismiss: () -> Unit, modifier: Modifier = Modifier) {
    val accessibility = LocalAccessibilityManager.current
    LaunchedEffect(notice.id) {
        val time = if (notice.isError) ERROR_MILLIS else NOTICE_MILLIS
        delay(accessibility?.calculateRecommendedTimeoutMillis(time, containsText = true, containsControls = true) ?: time)
        dismiss()
    }
    Banner(
        icon = if (notice.isError) R.drawable.ic_triangle_alert else R.drawable.ic_check,
        tint = if (notice.isError) PubkyColors.Destructive else PubkyColors.Brand,
        message = stringResource(notice.message),
        dismiss = dismiss,
        modifier = modifier,
    )
}

private const val NOTICE_MILLIS = 4_000L
private const val ERROR_MILLIS = 5_000L
