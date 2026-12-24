package app.pubky.collections

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import app.pubky.R
import app.pubky.nexus.TimelinePost
import app.pubky.posttext.PostLink
import app.pubky.ui.LocalAnnouncer
import app.pubky.ui.PubkyButton
import app.pubky.ui.PubkyButtonSize
import app.pubky.ui.PubkyButtonVariant
import app.pubky.ui.TestTags
import app.pubky.ui.theme.PubkyColors

/** Delete, in the card of the viewer's own collection [post] on its page (iOS `CollectionHeroActions`), and the question before it. [items] are the posts the page shows. */
@Composable
internal fun DeleteCollection(post: TimelinePost, name: String, items: List<TimelinePost>) {
    val curation = LocalCollectionCuration.current ?: return
    if (!curation.canDelete(post)) return
    var asks by rememberSaveable { mutableStateOf(false) }
    PubkyButton(
        text = stringResource(R.string.collection_delete),
        onClick = { asks = true },
        variant = PubkyButtonVariant.Secondary,
        modifier = Modifier.testTag(TestTags.COLLECTION_DELETE),
        size = PubkyButtonSize.Small,
        fullWidth = false,
        enabled = !curation.isDeleting(post),
        icon = R.drawable.ic_trash_2,
    )
    if (asks) {
        DeleteQuestion(
            name = name.trim().ifEmpty { post.details.author },
            cancel = { asks = false },
            delete = {
                asks = false
                curation.delete(post, items)
            },
        )
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun DeleteQuestion(name: String, cancel: () -> Unit, delete: () -> Unit) = AlertDialog(
    onDismissRequest = cancel,
    title = { Text(stringResource(R.string.collection_delete_title)) },
    text = { Text(stringResource(R.string.collection_delete_message, name)) },
    confirmButton = {
        TextButton(onClick = delete, modifier = Modifier.testTag(TestTags.COLLECTION_DELETE_CONFIRM)) {
            Text(stringResource(R.string.collection_delete), color = PubkyColors.Destructive)
        }
    },
    dismissButton = {
        TextButton(onClick = cancel, modifier = Modifier.testTag(TestTags.COLLECTION_DELETE_CANCEL)) {
            Text(stringResource(R.string.collection_delete_cancel), color = PubkyColors.Foreground)
        }
    },
    // A window of its own, which the shell's semantics do not reach.
    modifier = Modifier.semantics { testTagsAsResourceId = true },
)

/** [leave]s the page of a collection whose deletion begins; an accepted one is felt and said. Each once, also for a rebuilt activity. */
@Composable
internal fun CollectionDeletion(curation: CollectionCuration, leave: (PostLink.Post) -> Unit) {
    val leaving = curation.leaving
    LaunchedEffect(leaving) {
        if (leaving == null) return@LaunchedEffect
        leave(leaving)
        curation.hasLeft()
    }
    val haptics = LocalHapticFeedback.current
    val announcer = LocalAnnouncer.current
    val deletion = curation.deletion
    LaunchedEffect(deletion) {
        if (deletion == null) return@LaunchedEffect
        haptics.performHapticFeedback(HapticFeedbackType.Confirm)
        announcer.say(R.string.collection_a11y_deleted)
        curation.dismissDeletion(deletion)
    }
}
