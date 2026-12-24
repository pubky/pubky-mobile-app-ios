package app.pubky.home

import android.content.ClipData
import android.os.PersistableBundle
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.pubky.R
import app.pubky.compose.isComposerKind
import app.pubky.nexus.TimelinePost
import app.pubky.posttext.PostTextCache
import app.pubky.support.SupportTags
import app.pubky.ui.LocalAnnouncer
import app.pubky.ui.TestTags
import app.pubky.ui.theme.InterTight
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.Spacing
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** What the "More" menu of a post offers: iOS's `PostMenuActions`. */
data class PostMenuEntries(
    val link: String,
    /** Null when there is none: an article's and a collection's content is an envelope, and a plain repost has no text. */
    val text: String?,
    /**
     * The viewer's own post of a kind the composer writes, neither deleted nor locked (the edit would drop the lock), and of a repost only
     * with its original at hand.
     */
    val canEdit: Boolean,
    /** The viewer's own post, but no collection. */
    val canDelete: Boolean,
    /** Somebody else's post, of any kind, that is not deleted. */
    val canReport: Boolean = false,
) {
    /** iOS's `hint` of the button, after its name. As there, it says "text" also of a post that has none to copy. */
    @get:StringRes
    val spoken: Int
        get() = when {
            canEdit && canDelete -> R.string.post_a11y_menu_edit_delete
            canDelete -> R.string.post_a11y_menu_delete
            canReport -> R.string.post_a11y_menu_report
            else -> R.string.post_a11y_menu_copy
        }

    override fun toString(): String = "PostMenuEntries(<redacted>)"

    companion object {
        /** For [post] with the text it has now. */
        fun of(
            post: TimelinePost,
            viewer: String?,
            /** It is shown as deleted. */
            isDeleted: Boolean = post.isTombstone,
            /** See [app.pubky.compose.DeletedPosts.takesNoEdit]. */
            takesNoEdit: Boolean = isDeleted,
            cache: PostTextCache = PostTextCache.shared,
        ): PostMenuEntries {
            val details = post.details
            val isOwn = viewer != null && viewer == details.author
            val isCollection = details.kind == COLLECTION
            val hasOriginal = post.post.relationships.reposted == null || post.original != null
            return PostMenuEntries(
                link = "https://pubky.app/post/${details.author}/${details.id}",
                text = details.content.takeUnless { isDeleted || isCollection || it.isBlank() || articleOf(details, cache) != null },
                canEdit = isOwn && !isDeleted && !takesNoEdit && isComposerKind(details.kind) && details.lock == null && hasOriginal,
                canDelete = isOwn && !isDeleted && !isCollection,
                canReport = viewer != null && !isOwn && !isDeleted,
            )
        }
    }
}

/** The "More" menu of the card of [post], as Nexus gave it. The pill opens it, and so does the card's action ([menuAction]). */
@Stable
internal class PostMenu(val post: TimelinePost, val actions: PostActions) {
    var isOpen by mutableStateOf(false)
}

/** Null where nothing can be written, as [rememberCardPills]. */
@Composable
internal fun rememberPostMenu(loaded: TimelinePost): PostMenu? {
    val actions = LocalPostActions.current ?: return null
    return remember(actions, loaded) { PostMenu(loaded, actions) }
}

/**
 * The pill is no item of its own for TalkBack, so what it offers cannot be a hint or a click label: an action has only its label, which
 * TalkBack reads out as it is. It is the button's name and then iOS's hint, for what the menu offers now.
 */
@Composable
internal fun menuAction(menu: PostMenu?): List<CustomAccessibilityAction> {
    if (menu == null) return emptyList()
    return listOf(CustomAccessibilityAction(stringResource(menu.actions.menu(menu.post).spoken)) { menu.isOpen = true; true })
}

/**
 * The pill of [menu] with the menu it opens, and the question before a deletion: iOS's `PostMenuButton`. It shows a check for a moment
 * after something was copied. [isCovered] is a moderated post whose text is not shown: the system, which may show what is copied, is
 * told not to.
 */
@Composable
internal fun MorePill(menu: PostMenu, isCovered: Boolean) {
    val clipboard = LocalClipboard.current
    val haptics = LocalHapticFeedback.current
    val announcer = LocalAnnouncer.current
    val scope = rememberCoroutineScope()
    var copies by remember { mutableIntStateOf(0) }
    var showsCheck by remember { mutableStateOf(false) }
    var asksToDelete by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(copies) {
        if (copies == 0) return@LaunchedEffect
        showsCheck = true
        delay(COPIED_MILLIS)
        showsCheck = false
    }
    fun copy(text: String, @StringRes said: Int) {
        val clip = ClipData.newPlainText(null, text)
        if (isCovered) clip.description.extras = PersistableBundle().apply { putBoolean(SENSITIVE, true) }
        scope.launch {
            clipboard.setClipEntry(ClipEntry(clip))
            copies += 1
            haptics.performHapticFeedback(HapticFeedbackType.Confirm)
            announcer.say(said)
        }
    }
    Box {
        PostPill(if (showsCheck) R.drawable.ic_check else R.drawable.ic_ellipsis, count = null, TestTags.POST_MENU) { menu.isOpen = true }
        MenuPanel(menu, ::copy) { asksToDelete = true }
    }
    if (asksToDelete) {
        DeleteQuestion(
            cancel = { asksToDelete = false },
            delete = {
                asksToDelete = false
                menu.actions.delete(menu.post)
            },
        )
    }
}

/** Figma "Pubky / Dropdown / Menu More". Its rows are 48 dp high, for a finger, where iOS's are closer together. */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun MenuPanel(menu: PostMenu, copy: (String, Int) -> Unit, askToDelete: () -> Unit) {
    fun closing(act: () -> Unit): () -> Unit = {
        menu.isOpen = false
        act()
    }
    DropdownMenu(
        expanded = menu.isOpen,
        onDismissRequest = { menu.isOpen = false },
        shape = CardShape,
        containerColor = PubkyColors.Background,
        border = BorderStroke(1.dp, PubkyColors.Border),
        // A window of its own, which the shell's semantics do not reach.
        modifier = Modifier.semantics { testTagsAsResourceId = true },
    ) {
        val entries = menu.actions.menu(menu.post)
        Entry(R.string.post_menu_copy_link, R.drawable.ic_link, TestTags.POST_MENU_COPY_LINK, closing { copy(entries.link, R.string.post_a11y_link_copied) })
        entries.text?.let { text ->
            Entry(R.string.post_menu_copy_text, R.drawable.ic_file_text, TestTags.POST_MENU_COPY_TEXT, closing { copy(text, R.string.post_a11y_text_copied) })
        }
        if (entries.canEdit) {
            Entry(R.string.post_menu_edit, R.drawable.ic_square_pen, TestTags.POST_MENU_EDIT, closing { menu.actions.edit(menu.post) })
        }
        if (entries.canReport) {
            Entry(R.string.post_menu_report, R.drawable.ic_flag, SupportTags.POST_MENU_REPORT, closing { menu.actions.report(menu.post) })
        }
        if (entries.canDelete) {
            HorizontalDivider(Modifier.padding(horizontal = Spacing.s4), color = PubkyColors.Border)
            Entry(R.string.post_menu_delete, R.drawable.ic_trash_2, TestTags.POST_MENU_DELETE, closing(askToDelete), PubkyColors.Destructive)
        }
    }
}

@Composable
private fun Entry(@StringRes label: Int, @DrawableRes icon: Int, tag: String, act: () -> Unit, color: Color = PubkyColors.MutedForeground) =
    DropdownMenuItem(
        text = { Text(stringResource(label), style = MenuStyle, color = color) },
        leadingIcon = { Icon(painterResource(icon), contentDescription = null, tint = color, modifier = Modifier.size(16.dp)) },
        onClick = act,
        contentPadding = PaddingValues(horizontal = Spacing.s4),
        modifier = Modifier.testTag(tag),
    )

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun DeleteQuestion(cancel: () -> Unit, delete: () -> Unit) = AlertDialog(
    onDismissRequest = cancel,
    title = { Text(stringResource(R.string.post_delete_title)) },
    text = { Text(stringResource(R.string.post_delete_message)) },
    confirmButton = {
        TextButton(onClick = delete, modifier = Modifier.testTag(TestTags.POST_DELETE_CONFIRM)) {
            Text(stringResource(R.string.post_delete_confirm), color = PubkyColors.Destructive)
        }
    },
    dismissButton = {
        TextButton(onClick = cancel, modifier = Modifier.testTag(TestTags.POST_DELETE_CANCEL)) {
            Text(stringResource(R.string.post_delete_cancel), color = PubkyColors.Foreground)
        }
    },
    modifier = Modifier.semantics { testTagsAsResourceId = true },
)

/** `text-base/medium`. */
private val MenuStyle = TextStyle(fontFamily = InterTight, fontWeight = FontWeight.Medium, fontSize = 16.sp, lineHeight = 24.sp)

private const val COPIED_MILLIS = 1_500L

/** `ClipDescription.EXTRA_IS_SENSITIVE`, which has a constant from Android 13 on. */
private const val SENSITIVE = "android.content.extra.IS_SENSITIVE"
