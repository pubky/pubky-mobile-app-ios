package app.pubky.compose

import android.view.WindowManager
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import app.pubky.R
import app.pubky.home.REFLOW_FONT_SCALE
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
            windowTitle = stringResource(ComposerCopy.of(model).title),
        ),
    ) {
        val window = (LocalView.current.parent as? DialogWindowProvider)?.window
        // Before Android 11 the keyboard's insets reach only a window that asks to be resized for it.
        @Suppress("DEPRECATION")
        SideEffect { window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE) }
        ComposerContent(model, pickers, cancel)
        if (asksToDiscard) {
            DiscardQuestion(
                title = stringResource(ComposerCopy.of(model).discard),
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
 * An article has one part of its editor in the place of the post, under its title and the tabs ([ArticleSections]).
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun ComposerContent(model: ComposerModel, pickers: ComposerPickers, cancel: () -> Unit) {
    val text = remember { FocusRequester() }
    val article = model.article
    val section = article?.section
    // The other parts of an article have no such field.
    val hasText = section == null || section == ArticleSection.CONTENT
    val toText = { if (hasText) text.requestFocus() }
    LaunchedEffect(section) { toText() }
    // Every change of the text, the caret and what is being composed, once it is in place: the field itself is never told back.
    LaunchedEffect(model) {
        snapshotFlow { Triple(model.textField.text, model.textField.selection, model.textField.composition) }.collect { model.textChanged() }
    }
    LaunchedEffect(article) {
        val title = article?.title?.field ?: return@LaunchedEffect
        snapshotFlow { Triple(title.text, title.selection, title.composition) }.collect { model.titleChanged() }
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
        // With a keyboard on a low screen, or in large text, what stands over an article's part or a post would leave no line of it: there it scrolls
        // with the text, and so does a post's toolbar.
        val hasTitleLine = hasTitleLine(model, maxWidth)
        val isLow = maxHeight < lowHeight(model, hasTitleLine)
        val message = inlineMessage(model)
        // The bar of a low screen has no room for it and the people suggested both.
        val hasPeople = model.mentions.suggestions.isNotEmpty()
        val hasMessageInText = isLow && message != null && hasPeople
        val messagePlace = remember { BringIntoViewRequester() }
        // The same one in both layouts: its menu closes the keyboard, which changes the layout under the open menu.
        val toolbar = remember(model) {
            movableContentOf { itsPickers: ComposerPickers, back: () -> Unit -> ComposerToolbar(model, itsPickers, back) }
        }
        val header: @Composable () -> Unit = {
            if (hasTitleLine) ComposerTitle(model, Modifier.fillMaxWidth().padding(horizontal = Spacing.s4))
            if (article != null) ArticleSections(article, model::show) else if (isLow) toolbar(pickers, toText)
            if (hasMessageInText) InlineMessage(message.orEmpty(), Modifier.bringIntoViewRequester(messagePlace))
        }
        val caret = remember { CaretPlace() }
        var room by remember { mutableStateOf(IntSize.Zero) }
        // The people come after the letter they are suggested for, and take room from its line.
        LaunchedEffect(isLow, room) { if (isLow || hasPeople) caret.bringIntoView() }
        val barHeight = maxHeight / if (isLow) 4 else 2
        val scrolled = Scrolled(isLow, hasMessageInText)
        var lastScrolled by remember { mutableStateOf(scrolled) }
        var lastMessage by remember { mutableStateOf(message) }
        LaunchedEffect(scrolled, message) {
            val isNew = message != lastMessage
            val hasMoved = scrolled != lastScrolled
            lastMessage = message
            lastScrolled = scrolled
            // What is in the scrolling column over the text has changed, which moved the text under the same offset. Known once that is laid out.
            if (isNew || hasMoved) withFrameNanos {}
            // A new message is shown, and so said. One that was in the bar has been.
            if (isNew && hasMessageInText) messagePlace.bringIntoView() else if (hasMoved) caret.bringIntoView()
        }
        Column(Modifier.fillMaxSize()) {
            ComposerTopBar(model, hasTitleLine, cancel)
            if (!isLow) header()
            if (article != null && section == ArticleSection.PREVIEW) {
                ArticlePreview(model, article, Modifier.weight(1f), header.takeIf { isLow })
            } else {
                // Each part of an article has its own place.
                val scroll = key(section) { rememberScrollState() }
                Column(Modifier.weight(1f).fillMaxWidth().onSizeChanged { room = it }.verticalScroll(scroll)) {
                    if (isLow) header()
                    // The same place in both layouts, so that the field keeps the focus from one to the other.
                    key(section) {
                        Column(
                            Modifier
                                .fillMaxWidth()
                                // The empty space leads back to the text. For fingers only: a listener finds the text field itself.
                                .pointerInput(text) { detectTapGestures { toText() } }
                                .padding(start = Spacing.s4, end = Spacing.s4, top = Spacing.s4, bottom = Spacing.s6)
                                .heightIn(min = 240.dp),
                        ) { if (article == null) ComposerBody(model, text, caret) else ArticleEditor(model, article, pickers, text, caret, toText) }
                    }
                }
            }
            ComposerBar(model, { toolbar(pickers, toText) }, message.takeUnless { hasMessageInText }, isLow, barHeight, toText)
        }
    }
}

/** Where the caret of the text, or of an article's title, is, for the layout of a low screen to show its line. */
internal class CaretPlace {
    private val requester = BringIntoViewRequester()
    private var layout: () -> TextLayoutResult? = { null }
    private var field: TextFieldState? = null

    /** For the field of [state]; it is that of [bringIntoView] while it has the focus. */
    fun Modifier.follow(state: TextFieldState): Modifier =
        bringIntoViewRequester(requester).onFocusChanged { if (it.isFocused) field = state else if (field === state) field = null }

    fun laidOut(result: () -> TextLayoutResult?) {
        layout = result
    }

    suspend fun bringIntoView() {
        val text = layout() ?: return
        val caret = field?.selection?.end?.takeIf { it <= text.layoutInput.text.length } ?: return
        val line = text.getCursorRect(caret)
        // A title scrolls along its line by itself.
        requester.bringIntoView(Rect(0f, line.top, 1f, line.bottom))
    }
}

/** What scrolls with the text, over it: the header where the screen [isLow], and with it the message if it [hasMessage]. */
private data class Scrolled(val isLow: Boolean, val hasMessage: Boolean)

/**
 * Less than this over the keyboard is low. A post's is told by what has to fit into the half that the bar leaves at most: the buttons, the title's own
 * line and a line of the text. Not by whether people are suggested, so that the layout does not change as they come and go.
 */
@Composable
private fun lowHeight(model: ComposerModel, hasTitleLine: Boolean): Dp = with(LocalDensity.current) {
    if (model.isArticle) return LOW_HEIGHT * fontScale
    val title = if (hasTitleLine) titleStyle().lineHeight.toDp() else 0.dp
    val line = TextFieldStyle.lineHeight
    LOW_HEIGHT + (title + line.toDp() - line.value.dp) * 2
}

/** Whether the title has a line of its own: "Publish Article" in large text leaves no room for it, nor do two buttons on a narrow screen [width] wide. */
@Composable
private fun hasTitleLine(model: ComposerModel, width: Dp): Boolean {
    val density = LocalDensity.current
    val copy = ComposerCopy.of(model)
    val words = rememberTextMeasurer()
    val label = MaterialTheme.typography.labelLarge
    fun wide(text: String, style: TextStyle): Dp = with(density) { words.measure(text, style, softWrap = false, maxLines = 1).size.width.toDp() }
    fun button(text: String): Dp = maxOf(wide(text, label) + PubkyButtonSize.Small.horizontalPadding * 2, ButtonDefaults.MinWidth)
    val buttons = button(stringResource(R.string.composer_cancel)) + button(stringResource(copy.publish))
    val room = width - Spacing.s4 * 2 - Spacing.s2 * 2 - buttons
    return model.isArticle && density.fontScale >= REFLOW_FONT_SCALE || wide(stringResource(copy.title), titleStyle()) > room
}

@Composable
private fun titleStyle(): TextStyle = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Bold)

@Composable
private fun ComposerTitle(model: ComposerModel, modifier: Modifier) = Text(
    text = stringResource(ComposerCopy.of(model).title),
    style = titleStyle(),
    color = PubkyColors.Foreground,
    textAlign = TextAlign.Center,
    maxLines = 1,
    overflow = TextOverflow.Ellipsis,
    modifier = modifier.semantics { heading() },
)

@Composable
private fun ComposerTopBar(model: ComposerModel, hasTitleLine: Boolean, cancel: () -> Unit) {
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
        if (hasTitleLine) Spacer(Modifier.weight(1f)) else ComposerTitle(model, Modifier.weight(1f))
        PublishButton(model)
    }
}

/** While publishing a spinner takes the label's place and the button keeps its full colour: the spinner says why it does nothing. */
@Composable
private fun PublishButton(model: ComposerModel) {
    val name = stringResource(ComposerCopy.of(model).publish)
    val spoken = publishPhrase(model)
    val label = MaterialTheme.typography.labelLarge
    Box(contentAlignment = Alignment.Center) {
        PubkyButton(
            name,
            onClick = model::publish,
            variant = PubkyButtonVariant.Action,
            size = PubkyButtonSize.Small,
            fullWidth = false,
            enabled = model.canPublish || model.isPublishing,
            labelStyle = if (model.isPublishing) label.copy(color = Color.Transparent) else label,
            // The label is its name, which TalkBack would say twice with the same words beside it.
            modifier = Modifier.testTag(TestTags.COMPOSER_POST).semantics { if (spoken != name) contentDescription = spoken },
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
private fun ComposerBody(model: ComposerModel, focus: FocusRequester, caret: CaretPlace) {
    val context = model.context
    if (context is ComposeContext.Reply) ComposerParent(context.parent, model.mentionNames)
    val beside = Modifier.padding(top = Spacing.s4, start = AVATAR + Spacing.s3)
    Row(horizontalArrangement = Arrangement.spacedBy(Spacing.s3)) {
        Avatar(name = model.author?.name, size = AVATAR, user = model.author)
        ComposerTextField(model, focus, Modifier.weight(1f).padding(top = 10.dp), caret)
    }
    ComposerAttachments(model, beside)
    when (context) {
        is ComposeContext.Edit -> EditedFiles(context.post, beside)
        is ComposeContext.Repost -> ComposerOriginal(context.original, model.mentionNames, beside)
        else -> Unit
    }
    if (!model.isEdit) ComposerTags(model, beside) { focus.requestFocus() }
}

/** The text, which is the body of an article. The keyboard and [model] change it in one place, [ComposerModel.textField]. */
@Composable
internal fun ComposerTextField(model: ComposerModel, focus: FocusRequester, modifier: Modifier, caret: CaretPlace) = ComposerField(
    model.textField,
    model.inputTransformation,
    stringResource(ComposerCopy.of(model).placeholder),
    model.isEditable,
    modifier.focusRequester(focus).testTag(if (model.isArticle) TestTags.COMPOSER_ARTICLE_BODY else TestTags.COMPOSER_TEXT),
    caret = caret,
)

/** A field that looks like what it writes, without a frame. */
@Composable
internal fun ComposerField(
    state: TextFieldState,
    transformation: InputTransformation,
    placeholder: String,
    isEditable: Boolean,
    modifier: Modifier,
    style: TextStyle = TextFieldStyle,
    lines: TextFieldLineLimits = TextFieldLineLimits.Default,
    caret: CaretPlace? = null,
) {
    BasicTextField(
        state = state,
        modifier = (caret?.run { modifier.follow(state) } ?: modifier).fillMaxWidth().semantics { contentDescription = placeholder },
        onTextLayout = caret?.let { { result -> it.laidOut(result) } },
        readOnly = !isEditable,
        inputTransformation = transformation,
        textStyle = style,
        lineLimits = lines,
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
        cursorBrush = SolidColor(PubkyColors.Brand),
        decorator = { field ->
            Box {
                if (state.text.isEmpty()) {
                    Text(placeholder, style = style, color = PubkyColors.MutedForeground, modifier = Modifier.clearAndSetSemantics {})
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

/** Less than this over the keyboard, for text of the usual size, is low: the buttons, the tabs, a failure in three lines and a line or two of the field. */
private val LOW_HEIGHT = 200.dp

/** iOS `PostTextView.compactFont`: what is typed looks like what gets published. */
internal val TextFieldStyle =
    TextStyle(fontFamily = InterTight, fontWeight = FontWeight.Medium, fontSize = 16.sp, lineHeight = 24.sp, color = PubkyColors.Foreground)
