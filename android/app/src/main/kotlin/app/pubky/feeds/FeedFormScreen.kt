package app.pubky.feeds

import android.view.WindowManager
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import app.pubky.R
import app.pubky.home.CardShape
import app.pubky.home.TagShape
import app.pubky.home.TagStyle
import app.pubky.home.tagColour
import app.pubky.ui.PubkyButton
import app.pubky.ui.PubkyButtonSize
import app.pubky.ui.PubkyButtonVariant
import app.pubky.ui.SectionLabel
import app.pubky.ui.TestTags
import app.pubky.ui.theme.CaptionStyle
import app.pubky.ui.theme.InterTight
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.Spacing

/**
 * [form] over the whole screen (iOS `CustomFeedSheet`, a sheet there): a window of its own, as the composer is. System back closes it and
 * drops what was typed without a question, as pulling the sheet down does. While it writes nothing closes it ([SavedFeeds.closeForm]).
 */
@Composable
internal fun FeedFormWindow(form: FeedForm, close: () -> Unit) {
    Dialog(
        onDismissRequest = close,
        properties = DialogProperties(
            dismissOnClickOutside = false,
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
            windowTitle = stringResource(form.title),
        ),
    ) {
        val window = (LocalView.current.parent as? DialogWindowProvider)?.window
        // Before Android 11 the keyboard's insets reach only a window that asks to be resized for it.
        @Suppress("DEPRECATION")
        SideEffect { window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE) }
        FeedFormContent(form, close)
    }
}

private val FeedForm.title: Int @StringRes get() = if (edited == null) R.string.feed_create else R.string.feed_edit

/** What is in the window, all of which scrolls. Split from it so a test can size it: a dialog ignores a test's. */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun FeedFormContent(form: FeedForm, close: () -> Unit) {
    Column(
        verticalArrangement = Arrangement.spacedBy(Spacing.s6),
        modifier = Modifier
            .fillMaxSize()
            // Another window than the app's, so it says again that tags double as resource IDs.
            .semantics { testTagsAsResourceId = true }
            .testTag(TestTags.FEED_FORM)
            .background(PubkyColors.Background)
            // The keyboard is one of them.
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .verticalScroll(rememberScrollState())
            .padding(Spacing.s6),
    ) {
        Header(form, close)
        NameField(form)
        Menus(form)
        PostTags(form)
        if (form.domainTags.isNotEmpty()) {
            Tags(R.string.feed_profile_tags, R.string.feed_profile_tags_detail) {
                for (label in form.domainTags) Tag(label, remove = null)
            }
        }
        form.error?.let { Problem(stringResource(it), TestTags.FEED_ERROR) }
        Buttons(form)
    }
}

@Composable
private fun Header(form: FeedForm, close: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.s3)) {
        Text(
            text = stringResource(form.title),
            style = TextStyle(fontFamily = InterTight, fontWeight = FontWeight.Bold, fontSize = 24.sp, lineHeight = 32.sp),
            color = PubkyColors.Foreground,
            modifier = Modifier.weight(1f).semantics { heading() },
        )
        IconButton(onClick = close, enabled = !form.isWorking, modifier = Modifier.testTag(TestTags.FEED_CLOSE)) {
            Icon(painterResource(R.drawable.ic_x), stringResource(R.string.feed_close), tint = PubkyColors.Foreground, modifier = Modifier.size(20.dp))
        }
    }
}

@Composable
private fun NameField(form: FeedForm) {
    val label = stringResource(R.string.feed_name)
    // The field has the text and tells the form of each change.
    val typed = remember(form) { TextFieldState(form.name) }
    LaunchedEffect(form) { snapshotFlow { typed.text.toString() }.collect { form.name = it } }
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.s2)) {
        SectionLabel(label, Modifier.clearAndSetSemantics {})
        BasicTextField(
            state = typed,
            enabled = !form.isWorking,
            lineLimits = TextFieldLineLimits.SingleLine,
            textStyle = FieldStyle.copy(color = PubkyColors.Foreground),
            cursorBrush = SolidColor(PubkyColors.Brand),
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, autoCorrectEnabled = false, imeAction = ImeAction.Done),
            modifier = Modifier.fillMaxWidth().testTag(TestTags.FEED_NAME).semantics { contentDescription = label },
            decorator = { field ->
                Box(
                    contentAlignment = Alignment.CenterStart,
                    modifier = Modifier.border(1.dp, PubkyColors.Border, CardShape).heightIn(min = 56.dp).padding(horizontal = Spacing.s3, vertical = Spacing.s2),
                ) {
                    if (typed.text.isEmpty()) {
                        Text(stringResource(R.string.feed_name_hint), style = FieldStyle, color = PubkyColors.MutedForeground, modifier = Modifier.clearAndSetSemantics {})
                    }
                    field()
                }
            },
        )
    }
}

@Composable
private fun Menus(form: FeedForm) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.s4), verticalArrangement = Arrangement.spacedBy(Spacing.s4)) {
        val taggedAs = FeedOption("", R.string.feed_reach_tagged_as, R.drawable.ic_tags)
        val unsupported = FeedOption("", R.string.feed_unsupported, R.drawable.ic_circle_question_mark)
        Menu("reach", R.string.filter_reach, FeedForm.REACHES, form.reachOption, if (form.isTaggedAs) taggedAs else unsupported, !form.isWorking, form::pickReach)
        Menu("sort", R.string.filter_sort, FeedForm.SORTS, form.sortOption, unsupported, !form.isWorking, form::pickSort)
        Menu("layout", R.string.feed_layout, FeedForm.LAYOUTS, form.layoutOption, unsupported, !form.isWorking, form::pickLayout)
        Menu("content", R.string.filter_content, form.contents, form.contentOption, unsupported, !form.isWorking, form::pickContent)
    }
}

/** A titled button with what is [chosen], which opens the [options]. When none of them is, it shows [other], an entry that only says what is set. */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun Menu(name: String, @StringRes title: Int, options: List<FeedOption>, chosen: FeedOption?, other: FeedOption, isEnabled: Boolean, pick: (String) -> Unit) {
    var isOpen by remember { mutableStateOf(false) }
    val label = stringResource(title)
    val shown = chosen ?: other
    val value = stringResource(shown.title)
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.s2)) {
        SectionLabel(label, Modifier.clearAndSetSemantics {})
        Box {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Spacing.s2),
                modifier = Modifier
                    .testTag(TestTags.feedMenu(name))
                    .clip(CardShape)
                    .border(1.dp, PubkyColors.Border, CardShape)
                    .clickable(enabled = isEnabled, role = Role.DropdownList) { isOpen = true }
                    .semantics {
                        contentDescription = label
                        stateDescription = value
                    }
                    .heightIn(min = TARGET)
                    .padding(horizontal = Spacing.s3, vertical = Spacing.s2),
            ) {
                Icon(painterResource(shown.icon), contentDescription = null, tint = PubkyColors.Foreground, modifier = Modifier.size(16.dp))
                Text(value, style = CaptionStyle, color = PubkyColors.Foreground, modifier = Modifier.weight(1f, fill = false).clearAndSetSemantics {})
                Icon(painterResource(R.drawable.ic_chevron_down), contentDescription = null, tint = PubkyColors.MutedForeground, modifier = Modifier.size(16.dp))
            }
            DropdownMenu(
                expanded = isOpen,
                onDismissRequest = { isOpen = false },
                shape = CardShape,
                containerColor = PubkyColors.Background,
                border = BorderStroke(1.dp, PubkyColors.Border),
                // A window of its own, which the form's semantics do not reach.
                modifier = Modifier.semantics { testTagsAsResourceId = true },
            ) {
                if (chosen == null) MenuEntry(other, isChosen = true, isEnabled = false, Modifier) {}
                for (option in options) {
                    MenuEntry(option, isChosen = option == chosen, isEnabled = isEnabled, Modifier.testTag(TestTags.feedOption(name, option.value))) {
                        isOpen = false
                        pick(option.value)
                    }
                }
            }
        }
    }
}

/** With its icon, or a check when it is the current one, as on iOS. */
@Composable
private fun MenuEntry(option: FeedOption, isChosen: Boolean, isEnabled: Boolean, modifier: Modifier, pick: () -> Unit) {
    val colour = if (isEnabled) PubkyColors.Foreground else PubkyColors.MutedForeground
    DropdownMenuItem(
        text = { Text(stringResource(option.title), style = MaterialTheme.typography.bodyLarge, color = colour) },
        leadingIcon = {
            Icon(painterResource(if (isChosen) R.drawable.ic_check else option.icon), contentDescription = null, tint = colour, modifier = Modifier.size(16.dp))
        },
        onClick = pick,
        enabled = isEnabled,
        modifier = modifier.semantics { selected = isChosen },
    )
}

@Composable
private fun PostTags(form: FeedForm) = Column(verticalArrangement = Arrangement.spacedBy(Spacing.s2)) {
    Tags(R.string.feed_tags, R.string.feed_tags_detail) {
        for (label in form.tags) Tag(label, remove = { form.removeTag(label) }.takeUnless { form.isWorking })
        TagField(form)
    }
    form.tagProblem?.let { problem ->
        val (words, limit) = when (problem) {
            FeedForm.TagProblem.INVALID -> R.plurals.composer_tag_invalid to form.limits.tagLength
            FeedForm.TagProblem.TOO_MANY -> R.plurals.composer_tag_too_many to form.limits.tags
        }
        Problem(pluralStringResource(words, limit, limit), TestTags.FEED_TAG_MESSAGE)
    }
}

@Composable
private fun Tags(@StringRes title: Int, @StringRes detail: Int, tags: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.s2)) {
        SectionLabel(stringResource(title))
        Text(stringResource(detail), style = FieldStyle, color = PubkyColors.SecondaryForeground)
        // Each tag brings the space above and below it.
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.s2), itemVerticalAlignment = Alignment.CenterVertically) { tags() }
    }
}

/** 32 dp high to look at and 48 dp to touch. Without [remove], a profile tag or while the form writes, it only says itself. */
@Composable
private fun Tag(label: String, remove: (() -> Unit)?) {
    val spoken = stringResource(R.string.composer_a11y_tag, label)
    val colour = remember(label) { tagColour(label) }
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .testTag(TestTags.feedTag(label))
            .then(if (remove == null) Modifier else Modifier.clickable(onClickLabel = stringResource(R.string.composer_a11y_remove_tag), role = Role.Button, onClick = remove))
            .semantics(mergeDescendants = true) { contentDescription = spoken }
            .defaultMinSize(minWidth = TARGET, minHeight = TARGET),
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .clip(TagShape)
                .background(colour)
                .background(PubkyColors.Background.copy(alpha = 0.7f))
                .heightIn(min = 32.dp)
                .padding(horizontal = Spacing.s3, vertical = 6.dp),
        ) {
            Text(label, style = TagStyle, color = PubkyColors.Foreground, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false).clearAndSetSemantics {})
            if (remove != null) {
                Icon(painterResource(R.drawable.ic_x), contentDescription = null, tint = PubkyColors.Foreground.copy(alpha = 0.5f), modifier = Modifier.size(12.dp))
            }
        }
    }
}

/** Done adds the tag and closes the keyboard, so that Save is in reach; a refused one stays in the field with its message. */
@Composable
private fun TagField(form: FeedForm) {
    val label = stringResource(R.string.composer_a11y_add_tag)
    val typed = remember(form) { TextFieldState(form.tagDraft) }
    LaunchedEffect(form) { snapshotFlow { typed.text.toString() }.collect { form.tagDraft = it } }
    val focusManager = LocalFocusManager.current
    val isFull = form.tags.size >= form.limits.tags
    BasicTextField(
        state = typed,
        enabled = form.canAddTag,
        lineLimits = TextFieldLineLimits.SingleLine,
        textStyle = TagStyle.copy(color = PubkyColors.Foreground),
        cursorBrush = SolidColor(PubkyColors.Brand),
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, imeAction = ImeAction.Done),
        onKeyboardAction = {
            form.tagDraft = typed.text.toString()
            if (form.addTag()) {
                typed.clearText()
                focusManager.clearFocus()
            }
        },
        modifier = Modifier.width(128.dp).testTag(TestTags.FEED_TAG_FIELD).semantics { contentDescription = label },
        decorator = { field ->
            Box(
                contentAlignment = Alignment.CenterStart,
                // As the tags beside it.
                modifier = Modifier.heightIn(min = TARGET).padding(vertical = Spacing.s2).border(1.dp, PubkyColors.Border, TagShape).padding(horizontal = Spacing.s3, vertical = 6.dp),
            ) {
                if (typed.text.isEmpty()) {
                    val hint = stringResource(if (isFull) R.string.feed_tags_full else R.string.composer_tag_hint)
                    Text(hint, style = TagStyle, color = PubkyColors.MutedForeground, modifier = Modifier.clearAndSetSemantics {})
                }
                field()
            }
        },
    )
}

/** Said when it appears, and shown. */
@Composable
private fun Problem(text: String, tag: String) {
    val view = remember { BringIntoViewRequester() }
    LaunchedEffect(text) { view.bringIntoView() }
    Text(
        text = text,
        style = CaptionStyle,
        color = PubkyColors.Destructive,
        modifier = Modifier.bringIntoViewRequester(view).testTag(tag).semantics { liveRegion = LiveRegionMode.Polite },
    )
}

@Composable
private fun Buttons(form: FeedForm) = Column(verticalArrangement = Arrangement.spacedBy(Spacing.s3)) {
    if (form.edited != null) {
        PubkyButton(
            text = stringResource(R.string.feed_delete),
            onClick = form::delete,
            variant = PubkyButtonVariant.DestructiveOutline,
            size = PubkyButtonSize.Large,
            enabled = !form.isWorking,
            icon = R.drawable.ic_trash_2,
            modifier = Modifier.testTag(TestTags.FEED_DELETE),
        )
    }
    PubkyButton(
        text = stringResource(R.string.feed_save),
        onClick = form::save,
        variant = PubkyButtonVariant.Secondary,
        size = PubkyButtonSize.Large,
        enabled = form.canSave,
        busy = form.isWorking,
        icon = R.drawable.ic_check,
        modifier = Modifier.testTag(TestTags.FEED_SAVE),
    )
}

private val TARGET = 48.dp
private val FieldStyle = TextStyle(fontFamily = InterTight, fontWeight = FontWeight.Medium, fontSize = 16.sp, lineHeight = 24.sp)
