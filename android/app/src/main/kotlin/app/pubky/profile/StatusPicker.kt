package app.pubky.profile

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.pubky.R
import app.pubky.compose.ComposeRules
import app.pubky.home.NameStyle
import app.pubky.nexus.NexusUserDetails
import app.pubky.ui.SectionLabel
import app.pubky.ui.TestTags
import app.pubky.ui.pane
import app.pubky.ui.theme.InterTight
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.Spacing
import kotlinx.coroutines.launch

/**
 * The viewer's status at the end of their own header, and what it opens to choose another: iOS `StatusPickerButton` and
 * `StatusPickerSheet`. A choice closes the sheet at once. An open sheet and what was typed in it survive a rotation.
 */
@Composable
internal fun StatusPicker(model: ProfileStatusModel, details: NexusUserDetails) {
    val status = model.shown(details)
    var isOpen by rememberSaveable { mutableStateOf(false) }
    var openings by rememberSaveable { mutableIntStateOf(0) }
    // Each opening starts with what is stored. Kept outside the sheet, a window whose own saved state is another.
    val typed = key(openings) { rememberTextFieldState(ProfileStatus.customText(status)) }
    StatusButton(ProfileStatus.ownLine(status), isOpen) {
        if (!isOpen) openings++
        isOpen = true
    }
    ProfileSheet(stringResource(R.string.profile_status_title), isOpen, close = { isOpen = false }) {
        StatusChoices(status, typed, model.maxLength) { choice ->
            isOpen = false
            model.set(choice, details.indexedAt)
        }
    }
}

@Composable
private fun StatusButton(line: ProfileStatus.Line, isOpen: Boolean, open: () -> Unit) {
    val hint = stringResource(R.string.profile_status_hint)
    val words = line.words()
    val turn by animateFloatAsState(if (isOpen) 180f else 0f, tween(TURN_MILLIS), label = "status")
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.s1),
        modifier = Modifier
            .testTag(TestTags.PROFILE_STATUS)
            .clickable(role = Role.Button, onClickLabel = hint, onClick = open)
            .heightIn(min = 48.dp)
            // The emoji is not read out, as on iOS.
            .semantics { contentDescription = words },
    ) {
        if (line.emoji.isNotEmpty()) Text(line.emoji, style = NameStyle, modifier = Modifier.clearAndSetSemantics {})
        Text(words, style = NameStyle, color = PubkyColors.Foreground, modifier = Modifier.weight(1f, fill = false).clearAndSetSemantics {})
        Icon(painterResource(R.drawable.ic_chevron_down), contentDescription = null, tint = PubkyColors.Foreground, modifier = Modifier.size(24.dp).rotate(turn))
    }
}

/**
 * Material's sheet, as tall as what is in it: back, a tap beside it and a drag close it, and so does TalkBack's own dismiss. None of them
 * while it [stays]. TalkBack says [title] when it opens.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalComposeUiApi::class)
@Composable
internal fun ProfileSheet(title: String, isOpen: Boolean, close: () -> Unit, stays: Boolean = false, content: @Composable () -> Unit) {
    val sheet = rememberBottomSheetState(SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded))
    var isShown by remember { mutableStateOf(isOpen) }
    LaunchedEffect(isOpen) {
        if (isOpen) {
            isShown = true
        } else if (isShown) {
            sheet.hide()
            isShown = false
        }
    }
    if (!isOpen && !isShown) return
    val scope = rememberCoroutineScope()
    // Whatever hid it all the same, such as a dismissal under way when it began to stay, or TalkBack's: it comes back. Not before it is laid
    // out, as Material shows a new one itself.
    LaunchedEffect(stays, sheet.targetValue) {
        if (stays && sheet.targetValue == SheetValue.Hidden && sheet.hasExpandedState) sheet.show()
    }
    ModalBottomSheet(
        // One that slid away as it began to stay comes back.
        onDismissRequest = { if (stays) scope.launch { sheet.show() } else close() },
        sheetState = sheet,
        sheetGesturesEnabled = !stays,
        properties = ModalBottomSheetProperties(shouldDismissOnBackPress = !stays, shouldDismissOnClickOutside = !stays),
        containerColor = PubkyColors.Background,
        contentColor = PubkyColors.Foreground,
        // Another window than the app's, so it says again that tags double as resource IDs. Without the title Material calls it "Bottom Sheet".
        modifier = Modifier.semantics { testTagsAsResourceId = true }.pane(title),
    ) { content() }
}

/** What the sheet holds. Split from it so a test can size it: a sheet is a window of its own and ignores a test's size. */
@Composable
internal fun StatusChoices(current: String, typed: TextFieldState, maxLength: Int, choose: (String) -> Unit) {
    // By itself the field shows no more than its line over a keyboard that opens: its frame would be cut off.
    val field = remember { BringIntoViewRequester() }
    var isTyping by remember { mutableStateOf(false) }
    // Counted, as the room can change and be the same again before this is composed.
    var resizes by remember { mutableIntStateOf(0) }
    LaunchedEffect(isTyping, resizes) { if (isTyping) field.bringIntoView() }
    Column(
        verticalArrangement = Arrangement.spacedBy(Spacing.s2),
        modifier = Modifier
            .testTag(TestTags.STATUS_PICKER)
            .fillMaxWidth()
            .imePadding()
            .onSizeChanged { resizes++ }
            .verticalScroll(rememberScrollState())
            .padding(start = Spacing.s4, end = Spacing.s4, bottom = Spacing.s6),
    ) {
        Text(
            text = stringResource(R.string.profile_status_title),
            style = TextStyle(fontFamily = InterTight, fontWeight = FontWeight.Bold, fontSize = 24.sp, lineHeight = 32.sp),
            modifier = Modifier.padding(bottom = Spacing.s2).semantics { heading() },
        )
        Column(Modifier.selectableGroup()) {
            for (option in ProfileStatus.OPTIONS) StatusOption(option, ProfileStatus.isSelected(option, current)) { choose(option.value) }
        }
        val label = stringResource(R.string.profile_status_custom)
        SectionLabel(label, Modifier.padding(top = Spacing.s1))
        CustomStatus(typed, label, maxLength, choose, Modifier.bringIntoViewRequester(field).onFocusChanged { isTyping = it.isFocused })
    }
}

@Composable
private fun StatusOption(option: ProfileStatus.Option, isSelected: Boolean, choose: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.s2),
        modifier = Modifier
            .fillMaxWidth()
            .testTag(TestTags.statusOption(option.value))
            .selectable(isSelected, role = Role.RadioButton, onClick = choose)
            .heightIn(min = 48.dp),
    ) {
        val emoji = option.line.emoji
        Box(contentAlignment = Alignment.Center) {
            // Without one, that of another keeps its place, so that all the words begin in one line.
            val place = emoji.ifEmpty { ProfileStatus.OPTIONS.first { it.line.emoji.isNotEmpty() }.line.emoji }
            Text(place, style = MediumBody, modifier = Modifier.alpha(if (emoji.isEmpty()) 0f else 1f).clearAndSetSemantics {})
            if (emoji.isEmpty()) Box(Modifier.size(16.dp).border(1.dp, PubkyColors.Border, CircleShape))
        }
        Text(
            text = option.line.words(),
            style = MediumBody,
            color = if (isSelected) PubkyColors.Foreground else PubkyColors.MutedForeground,
            modifier = Modifier.weight(1f),
        )
        if (isSelected) Icon(painterResource(R.drawable.ic_check), contentDescription = null, tint = PubkyColors.Foreground, modifier = Modifier.size(20.dp))
    }
}

/** The viewer's own words, stored with the keyboard's Done. An emoji among them is typed on the keyboard, as on iOS. */
@Composable
private fun CustomStatus(typed: TextFieldState, label: String, maxLength: Int, choose: (String) -> Unit, modifier: Modifier) {
    val cut = remember(maxLength) { cutTo(maxLength) }
    BasicTextField(
        state = typed,
        inputTransformation = cut,
        lineLimits = TextFieldLineLimits.SingleLine,
        textStyle = MediumBody.copy(color = PubkyColors.Foreground),
        cursorBrush = SolidColor(PubkyColors.Brand),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
        // Without words the keyboard closes, as it does for any field.
        onKeyboardAction = { default -> ProfileStatus.submission(typed.text.toString())?.let(choose) ?: default() },
        modifier = modifier.fillMaxWidth().testTag(TestTags.STATUS_CUSTOM).semantics { contentDescription = label },
        decorator = { field ->
            Box(
                contentAlignment = Alignment.CenterStart,
                modifier = Modifier
                    .border(1.dp, PubkyColors.Border, FieldShape)
                    .heightIn(min = 56.dp)
                    .padding(horizontal = 20.dp, vertical = Spacing.s4),
            ) {
                if (typed.text.isEmpty()) {
                    Text(stringResource(R.string.profile_status_custom_hint), style = MediumBody, color = PubkyColors.MutedForeground, modifier = Modifier.clearAndSetSemantics {})
                }
                field()
            }
        },
    )
}

/** Keeps a field at [limit] UTF-16 units, cut between characters; what was there stays, and what was put in gives way. */
internal fun cutTo(limit: Int) = InputTransformation {
    val fitting = ComposeRules.fittingEdit(originalText.toString(), asCharSequence().toString(), selection.end, limit)
    if (fitting.text.length != length) {
        replace(0, length, fitting.text)
        placeCursorBeforeCharAt(fitting.caret)
    }
}

@Composable
internal fun ProfileStatus.Line.words(): String = text ?: label?.let { stringResource(it) }.orEmpty()

private const val TURN_MILLIS = 300
private val FieldShape = RoundedCornerShape(6.dp)
