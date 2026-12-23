package app.pubky.compose

import android.view.WindowManager
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import app.pubky.R
import app.pubky.ui.Avatar
import app.pubky.ui.PubkyButton
import app.pubky.ui.PubkyButtonSize
import app.pubky.ui.PubkyButtonVariant
import app.pubky.ui.TestTags
import app.pubky.ui.theme.InterTight
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.Spacing

/**
 * [model]'s composer over the whole screen (iOS `ComposerView`, a sheet there): a window of its own, as the media viewer is, so nothing
 * behind it can be reached. System back is Cancel. [close] is asked for once it is to go, after the user has decided about what is in it.
 */
@Composable
internal fun Composer(model: ComposerModel, close: () -> Unit) {
    // Outside the window, whose saved state is another: the question stays open through a rotation.
    val pickers = rememberComposerPickers(model)
    var asksToDiscard by rememberSaveable { mutableStateOf(false) }
    val cancel = {
        when {
            model.isPublishing || model.phase == ComposerModel.Phase.Published -> Unit
            model.hasContent -> asksToDiscard = true
            else -> {
                model.discard()
                close()
            }
        }
    }
    Dialog(
        onDismissRequest = cancel,
        properties = DialogProperties(
            dismissOnClickOutside = false,
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
            windowTitle = stringResource(ComposerCopy.of(model.context).title),
        ),
    ) {
        val window = (LocalView.current.parent as? DialogWindowProvider)?.window
        // Before Android 11 the keyboard's insets reach only a window that asks to be resized for it.
        @Suppress("DEPRECATION")
        SideEffect { window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE) }
        ComposerContent(model, pickers, cancel)
        if (asksToDiscard) {
            DiscardQuestion(
                title = stringResource(ComposerCopy.of(model.context).discard),
                keep = { asksToDiscard = false },
                discard = {
                    asksToDiscard = false
                    model.discard()
                    close()
                },
            )
        }
    }
}

/**
 * What is in the composer's window: Cancel, the title and Post; what is answered, the text beside the viewer's avatar, its
 * attachments, what is reposted, and the tags, which scroll; and above the keyboard the last failure and the suggested people or the toolbar.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun ComposerContent(model: ComposerModel, pickers: ComposerPickers, cancel: () -> Unit) {
    val text = remember { FocusRequester() }
    LaunchedEffect(Unit) { text.requestFocus() }
    // Every change of the text, the caret and what is being composed, once it is in place: the field itself is never told back.
    LaunchedEffect(model) {
        snapshotFlow { Triple(model.textField.text, model.textField.selection, model.textField.composition) }.collect { model.textChanged() }
    }
    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            // Another window than the app's, so it says again that tags double as resource IDs.
            .semantics { testTagsAsResourceId = true }
            .testTag(TestTags.SCREEN_COMPOSER)
            .background(PubkyColors.Background)
            // The keyboard is one of them.
            .windowInsetsPadding(WindowInsets.safeDrawing),
    ) {
        val barHeight = maxHeight / 2
        Column(Modifier.fillMaxSize()) {
            ComposerTopBar(model, cancel)
            Column(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    // The empty space leads back to the text. For fingers only: a listener finds the text field itself.
                    .pointerInput(text) { detectTapGestures { text.requestFocus() } }
                    .padding(start = Spacing.s4, end = Spacing.s4, top = Spacing.s4, bottom = Spacing.s6)
                    .heightIn(min = 240.dp),
            ) { ComposerBody(model, text) }
            ComposerBar(model, pickers, Modifier.heightIn(max = barHeight)) { text.requestFocus() }
        }
    }
}

@Composable
private fun ComposerTopBar(model: ComposerModel, cancel: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.s2),
        modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.s4, vertical = Spacing.s1),
    ) {
        PubkyButton(
            stringResource(R.string.composer_cancel),
            onClick = cancel,
            variant = PubkyButtonVariant.Outline,
            size = PubkyButtonSize.Small,
            fullWidth = false,
            enabled = !model.isPublishing,
            modifier = Modifier.testTag(TestTags.COMPOSER_CANCEL),
        )
        Text(
            text = stringResource(ComposerCopy.of(model.context).title),
            style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Bold),
            color = PubkyColors.Foreground,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).semantics { heading() },
        )
        PublishButton(model)
    }
}

/** While publishing a spinner takes the label's place and the button keeps its full colour: the spinner says why it does nothing. */
@Composable
private fun PublishButton(model: ComposerModel) {
    val spoken = publishPhrase(model)
    val label = MaterialTheme.typography.labelLarge
    Box(contentAlignment = Alignment.Center) {
        PubkyButton(
            stringResource(ComposerCopy.of(model.context).publish),
            onClick = model::publish,
            variant = PubkyButtonVariant.Action,
            size = PubkyButtonSize.Small,
            fullWidth = false,
            enabled = model.canPublish || model.isPublishing,
            labelStyle = if (model.isPublishing) label.copy(color = Color.Transparent) else label,
            modifier = Modifier.testTag(TestTags.COMPOSER_POST).semantics { contentDescription = spoken },
        )
        if (model.isPublishing) {
            CircularProgressIndicator(
                color = PubkyColors.PrimaryForeground,
                strokeWidth = 2.dp,
                modifier = Modifier.size(16.dp).clearAndSetSemantics {},
            )
        }
    }
}

@Composable
private fun ComposerBody(model: ComposerModel, focus: FocusRequester) {
    val context = model.context
    if (context is ComposeContext.Reply) ComposerParent(context.parent, model.mentionNames)
    val beside = Modifier.padding(top = Spacing.s4, start = AVATAR + Spacing.s3)
    Row(horizontalArrangement = Arrangement.spacedBy(Spacing.s3)) {
        Avatar(name = model.author?.name, size = AVATAR, user = model.author)
        ComposerTextField(model, focus, Modifier.weight(1f).padding(top = 10.dp))
    }
    ComposerAttachments(model, beside)
    when (context) {
        is ComposeContext.Edit -> EditedFiles(context.post, beside)
        is ComposeContext.Repost -> ComposerOriginal(context.original, model.mentionNames, beside)
        else -> Unit
    }
    if (!model.isEdit) ComposerTags(model, beside) { focus.requestFocus() }
}

/** The text. The keyboard and [model] change it in one place, [ComposerModel.textField]. */
@Composable
private fun ComposerTextField(model: ComposerModel, focus: FocusRequester, modifier: Modifier) {
    val placeholder = stringResource(ComposerCopy.of(model.context).placeholder)
    BasicTextField(
        state = model.textField,
        modifier = modifier
            .fillMaxWidth()
            .focusRequester(focus)
            .testTag(TestTags.COMPOSER_TEXT)
            .semantics { contentDescription = placeholder },
        readOnly = !model.isEditable,
        inputTransformation = model.inputTransformation,
        textStyle = TextFieldStyle,
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
        cursorBrush = SolidColor(PubkyColors.Brand),
        decorator = { field ->
            Box {
                if (model.textField.text.isEmpty()) {
                    Text(placeholder, style = TextFieldStyle, color = PubkyColors.MutedForeground, modifier = Modifier.clearAndSetSemantics {})
                }
                field()
            }
        },
    )
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun DiscardQuestion(title: String, keep: () -> Unit, discard: () -> Unit) {
    AlertDialog(
        onDismissRequest = keep,
        title = { Text(title) },
        confirmButton = {
            TextButton(onClick = discard, modifier = Modifier.testTag(TestTags.COMPOSER_DISCARD)) {
                Text(stringResource(R.string.composer_discard), color = PubkyColors.Destructive)
            }
        },
        dismissButton = {
            TextButton(onClick = keep, modifier = Modifier.testTag(TestTags.COMPOSER_KEEP_EDITING)) {
                Text(stringResource(R.string.composer_keep_editing), color = PubkyColors.Foreground)
            }
        },
        modifier = Modifier.semantics { testTagsAsResourceId = true },
    )
}

/** The avatar's diameter, and so where what hangs under the text begins. */
internal val AVATAR = 40.dp

/** iOS `PostTextView.compactFont`: what is typed looks like what gets published. */
internal val TextFieldStyle =
    TextStyle(fontFamily = InterTight, fontWeight = FontWeight.Medium, fontSize = 16.sp, lineHeight = 24.sp, color = PubkyColors.Foreground)
