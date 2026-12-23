package app.pubky.compose

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.pubky.R
import app.pubky.home.CardShape
import app.pubky.home.LabelStyle
import app.pubky.ui.PicturePhase
import app.pubky.ui.TestTags
import app.pubky.ui.rememberPicture
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.Spacing

/** The toolbar's "Add image" with its two items, those of iOS. Off at the limit of files. */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun AddImageButton(model: ComposerModel, pickers: ComposerPickers) {
    var isOpen by remember { mutableStateOf(false) }
    Box {
        IconButton(
            onClick = {
                // Without a keyboard the people would take the toolbar's place, and the menu would go with it.
                model.mentions.dismiss()
                isOpen = true
            },
            enabled = model.canAttach,
            modifier = Modifier.size(48.dp).testTag(TestTags.COMPOSER_ADD_IMAGE),
        ) {
            Icon(
                painterResource(R.drawable.ic_picture),
                contentDescription = stringResource(R.string.composer_add_image),
                tint = if (model.canAttach) PubkyColors.Foreground else PubkyColors.MutedForeground,
                modifier = Modifier.size(20.dp),
            )
        }
        DropdownMenu(
            expanded = isOpen,
            onDismissRequest = { isOpen = false },
            shape = CardShape,
            containerColor = PubkyColors.Background,
            border = BorderStroke(1.dp, PubkyColors.Border),
            // A window of its own, which the composer's semantics do not reach.
            modifier = Modifier.semantics { testTagsAsResourceId = true },
        ) {
            @Composable
            fun item(label: Int, icon: Int, tag: String, pick: () -> Unit) = DropdownMenuItem(
                text = { Text(stringResource(label), style = MaterialTheme.typography.bodyLarge, color = PubkyColors.Foreground) },
                leadingIcon = { Icon(painterResource(icon), contentDescription = null, tint = PubkyColors.MutedForeground, modifier = Modifier.size(16.dp)) },
                onClick = {
                    isOpen = false
                    pick()
                },
                contentPadding = PaddingValues(horizontal = Spacing.s4),
                modifier = Modifier.testTag(tag),
            )
            item(R.string.composer_pick_photos, R.drawable.ic_picture, TestTags.COMPOSER_PICK_PHOTOS, pickers.photos)
            item(R.string.composer_pick_files, R.drawable.ic_file, TestTags.COMPOSER_PICK_FILES, pickers.files)
        }
    }
}

/** The draft's attachments under its text, one tile each (iOS `ComposerAttachmentsRow`). None can be removed while publishing. */
@Composable
internal fun ComposerAttachments(model: ComposerModel, modifier: Modifier) {
    val items = model.attachments.items
    if (items.isEmpty()) return
    Row(
        horizontalArrangement = Arrangement.spacedBy(Spacing.s2),
        modifier = modifier.testTag(TestTags.COMPOSER_ATTACHMENTS).horizontalScroll(rememberScrollState()),
    ) {
        items.forEachIndexed { index, item ->
            key(item.id) {
                Box {
                    Tile(item, index, items.size)
                    RemoveButton(index, model.isEditable, Modifier.align(Alignment.TopEnd)) { model.removeAttachment(item.id) }
                }
            }
        }
    }
}

/** The picture of [item], which stays while its sanitized copy, which takes its place, is read. For one item only: `key` it. */
@Composable
internal fun rememberDraftPicture(item: DraftAttachment, side: Dp): PicturePhase {
    val file = item.attachment?.file?.takeIf { item.kind == DraftAttachment.Kind.IMAGE }
    // Its name is random, and it is no address: only the file is ever read.
    val phase = rememberPicture(file?.name, side, file)
    var last by remember { mutableStateOf<PicturePhase.Loaded?>(null) }
    LaunchedEffect(phase) { if (phase is PicturePhase.Loaded) last = phase }
    return if (phase is PicturePhase.Loaded) phase else last ?: if (item.isLoading) PicturePhase.Loading else phase
}

@Composable
private fun Tile(item: DraftAttachment, index: Int, count: Int) {
    val shown = (rememberDraftPicture(item, SIDE) as? PicturePhase.Loaded)?.image
    val spoken = attachmentPhrase(item, index, count)
    val fill = if (shown != null || item.kind == DraftAttachment.Kind.VIDEO) Color.Black else PubkyColors.Secondary
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(SIDE)
            .clip(CardShape)
            .background(fill)
            .testTag(TestTags.composerAttachment(index))
            .clearAndSetSemantics { contentDescription = spoken },
    ) {
        when {
            item.isLoading -> CircularProgressIndicator(color = PubkyColors.MutedForeground, strokeWidth = 2.dp, modifier = Modifier.size(24.dp))
            shown != null -> Image(shown, contentDescription = null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
            item.kind == DraftAttachment.Kind.IMAGE -> Unit
            item.kind == DraftAttachment.Kind.VIDEO -> Icon(painterResource(R.drawable.ic_play), contentDescription = null, tint = Color.White, modifier = Modifier.size(24.dp))
            else -> Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(Spacing.s1),
                modifier = Modifier.padding(Spacing.s2),
            ) {
                val icon = if (item.kind == DraftAttachment.Kind.AUDIO) R.drawable.ic_music else R.drawable.ic_file_text
                Icon(painterResource(icon), contentDescription = null, tint = PubkyColors.Foreground, modifier = Modifier.size(20.dp))
                Text(
                    text = item.name.orEmpty(),
                    style = LabelStyle,
                    color = PubkyColors.SecondaryForeground,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** A trash can on a dark disc of 32 dp, which stays readable on any picture, in a target of 48. */
@Composable
private fun RemoveButton(index: Int, isEnabled: Boolean, modifier: Modifier, remove: () -> Unit) {
    val label = stringResource(R.string.composer_a11y_remove_attachment)
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .size(48.dp)
            .testTag(TestTags.composerRemoveAttachment(index))
            .clickable(enabled = isEnabled, role = Role.Button, onClick = remove)
            .semantics { contentDescription = label },
    ) {
        Box(Modifier.size(32.dp).background(Color.Black.copy(alpha = 0.7f), CircleShape), contentAlignment = Alignment.Center) {
            Icon(painterResource(R.drawable.ic_trash_2), contentDescription = null, tint = Color.White, modifier = Modifier.size(16.dp))
        }
    }
}

private val SIDE = 96.dp
