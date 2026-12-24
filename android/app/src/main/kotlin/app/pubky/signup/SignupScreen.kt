package app.pubky.signup

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.placeCursorAtEnd
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.blur
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.pubky.R
import app.pubky.account.FooterLink
import app.pubky.account.linkedCopy
import app.pubky.auth.AuthSigner
import app.pubky.ui.PubkyButton
import app.pubky.ui.PubkyButtonSize
import app.pubky.ui.PubkyButtonVariant
import app.pubky.ui.TestTags
import app.pubky.ui.theme.CaptionStyle
import app.pubky.ui.theme.InterTight
import app.pubky.ui.theme.LeadStyle
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.PubkyTheme
import app.pubky.ui.theme.Spacing

/** What a message says: iOS's and web's words. */
@get:StringRes
internal val SignupMessage.text: Int
    get() = when (this) {
        SignupMessage.INVALID_PHONE -> R.string.sign_up_invalid_phone
        SignupMessage.BLOCKED -> R.string.sign_up_blocked
        SignupMessage.RATE_LIMITED -> R.string.sign_up_rate_limited
        SignupMessage.SEND_FAILED -> R.string.sign_up_send_failed
        SignupMessage.SEND_UNREACHABLE -> R.string.sign_up_send_unreachable
        SignupMessage.INVALID_CODE -> R.string.sign_up_invalid_code
        SignupMessage.VERIFY_FAILED -> R.string.sign_up_verify_failed
    }

// Selection

/** "Prove you’re not a Robot.": iOS `SelectionStep`. System back is its Back. */
@Composable
internal fun SelectionStep(state: SignupState, actions: SignupActions, openLink: (String) -> Unit) {
    BackHandler(onBack = actions::leave)
    StepScaffold(TestTags.SCREEN_SIGN_UP, R.string.sign_up_selection_lead, R.string.sign_up_selection_highlight, stringResource(R.string.sign_up_selection_subtitle)) {
        when (state.availability) {
            null -> CheckingCard()
            SmsAvailability.AVAILABLE -> SmsCard(isAvailable = true, actions::receiveCode)
            SmsAvailability.GEOBLOCKED -> RefusedCard(R.string.sign_up_geoblocked)
            SmsAvailability.UNAVAILABLE -> RefusedCard(R.string.sign_up_unavailable)
        }
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.s3)) {
            LinkedText(
                R.string.sign_up_legal,
                listOf(
                    stringResource(R.string.sign_in_legal_terms) to { openLink(FooterLink.TERMS.url) },
                    stringResource(R.string.sign_in_legal_privacy) to { openLink(FooterLink.PRIVACY.url) },
                ),
                Modifier.testTag(TestTags.SIGN_UP_LEGAL_TERMS),
            )
            LinkedText(
                R.string.sign_up_powered_by,
                listOf(stringResource(R.string.sign_in_legal_core) to { openLink(FooterLink.PUBKY_CORE.url) }),
                Modifier.testTag(TestTags.SIGN_UP_LEGAL_POWERED_BY),
            )
        }
        PubkyButton(
            text = stringResource(R.string.sign_up_back),
            onClick = actions::leave,
            variant = PubkyButtonVariant.Outline,
            size = PubkyButtonSize.Large,
            fullWidth = false,
            modifier = Modifier.testTag(TestTags.SIGN_UP_BACK),
        )
    }
}

@Composable
private fun CheckingCard() {
    val checking = stringResource(R.string.sign_up_checking)
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 200.dp)
            .background(PubkyColors.Card, CardShape)
            .testTag(TestTags.SIGN_UP_CHECKING)
            .semantics { contentDescription = checking },
    ) {
        CircularProgressIndicator(color = PubkyColors.MutedForeground, modifier = Modifier.clearAndSetSemantics {})
    }
}

/** The card out of focus under the reason, which is what a listener is told. Before Android 12 it is only dimmed. */
@Composable
private fun RefusedCard(@StringRes reason: Int) {
    Box(contentAlignment = Alignment.Center) {
        Box(Modifier.alpha(0.6f).blur(5.dp)) { SmsCard(isAvailable = false, onReceive = {}) }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.s3),
            modifier = Modifier
                .padding(Spacing.s4)
                .background(PubkyColors.Background, CardShape)
                .background(PubkyColors.Destructive.copy(alpha = 0.6f), CardShape)
                .padding(horizontal = Spacing.s6, vertical = Spacing.s3),
        ) {
            Icon(painterResource(R.drawable.ic_triangle_alert), contentDescription = null, tint = PubkyColors.Foreground, modifier = Modifier.size(16.dp))
            Text(
                text = stringResource(reason),
                style = MaterialTheme.typography.labelLarge,
                color = PubkyColors.Foreground,
                modifier = Modifier.testTag(TestTags.SIGN_UP_UNAVAILABLE).semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
    }
}

@Composable
private fun SmsCard(isAvailable: Boolean, onReceive: () -> Unit) = StepCard {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.s3)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.s4)) {
            Text(
                text = stringResource(R.string.sign_up_sms_title),
                style = TextStyle(fontFamily = InterTight, fontWeight = FontWeight.Bold, fontSize = 20.sp, lineHeight = 28.sp),
                color = PubkyColors.Foreground,
                modifier = Modifier.weight(1f).semantics { heading() },
            )
            Text(
                text = stringResource(R.string.sign_up_sms_free),
                style = MaterialTheme.typography.labelLarge.copy(letterSpacing = 0.35.sp),
                color = PubkyColors.PrimaryForeground,
                modifier = Modifier.background(PubkyColors.Foreground, CardShape).padding(horizontal = Spacing.s2, vertical = 2.dp),
            )
        }
        Text(
            text = stringResource(R.string.sign_up_sms_kind),
            style = MaterialTheme.typography.labelLarge.copy(letterSpacing = 1.4.sp),
            color = PubkyColors.MutedForeground,
        )
    }
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.s2)) {
        for (point in listOf(R.string.sign_up_sms_storage, R.string.sign_up_sms_speed)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.s2)) {
                Icon(painterResource(R.drawable.ic_check), contentDescription = null, tint = PubkyColors.Foreground, modifier = Modifier.size(24.dp))
                Text(stringResource(point), style = CardTextStyle, color = CardTextColor)
            }
        }
    }
    PubkyButton(
        text = stringResource(R.string.sign_up_receive_code),
        onClick = onReceive,
        variant = PubkyButtonVariant.Secondary,
        size = PubkyButtonSize.Large,
        enabled = isAvailable,
        icon = R.drawable.ic_smartphone,
        modifier = Modifier.testTag(TestTags.SIGN_UP_RECEIVE_CODE),
    )
}

// Phone

/** iOS `PhoneStep`. System back is its Back, which waits while a code is being sent. */
@Composable
internal fun PhoneStep(state: SignupState, actions: SignupActions) {
    BackHandler(onBack = actions::backToSelection)
    StepScaffold(TestTags.SCREEN_SIGN_UP_PHONE, R.string.sign_up_enter, R.string.sign_up_phone_highlight, stringResource(R.string.sign_up_phone_subtitle)) {
        StepCard {
            CardHeader(R.string.sign_up_phone_label, listOf(stringResource(R.string.sign_up_phone_hint)))
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.s2)) {
                PhoneField(state, actions::typePhone)
                MessageLine(state.message)
            }
        }
        ButtonPair(
            leading = {
                PubkyButton(
                    text = stringResource(R.string.sign_up_back),
                    onClick = actions::backToSelection,
                    variant = PubkyButtonVariant.Outline,
                    size = PubkyButtonSize.Large,
                    enabled = state.canGoBack,
                    modifier = Modifier.testTag(TestTags.SIGN_UP_BACK),
                )
            },
            trailing = {
                PubkyButton(
                    text = stringResource(R.string.sign_up_send_code),
                    onClick = actions::sendCode,
                    variant = PubkyButtonVariant.Action,
                    size = PubkyButtonSize.Large,
                    enabled = !state.isSending,
                    busy = state.isSending,
                    modifier = Modifier.testTag(TestTags.SIGN_UP_SEND_CODE),
                )
            },
        )
    }
}

/** What is typed is kept here and in the process, and never saved with the activity. */
@Composable
private fun PhoneField(state: SignupState, type: (String) -> Unit) {
    val before = remember { state.phoneInput }
    val typed = remember { TextFieldState(before) }
    OnTyped(typed, before, type)
    val label = stringResource(R.string.sign_up_phone_label)
    val wrong = state.message?.let { stringResource(it.text) }
    BasicTextField(
        state = typed,
        lineLimits = TextFieldLineLimits.SingleLine,
        textStyle = CardTextStyle.copy(color = PubkyColors.Brand),
        cursorBrush = SolidColor(PubkyColors.Brand),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone, autoCorrectEnabled = false, imeAction = ImeAction.Done),
        modifier = Modifier
            .fillMaxWidth()
            .focusRequester(focusedOnce())
            .testTag(TestTags.SIGN_UP_PHONE)
            .semantics {
                contentDescription = label
                if (wrong != null) error(wrong)
            },
        decorator = { field ->
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Spacing.s3),
                modifier = Modifier
                    .fieldFrame(PubkyColors.Input)
                    .heightIn(min = 48.dp)
                    .padding(horizontal = 20.dp, vertical = Spacing.s2),
            ) {
                Box(contentAlignment = Alignment.CenterStart, modifier = Modifier.weight(1f)) {
                    if (typed.text.isEmpty()) {
                        Text(
                            stringResource(R.string.sign_up_phone_placeholder),
                            style = CardTextStyle,
                            color = PubkyColors.Brand.copy(alpha = 0.5f),
                            maxLines = 1,
                            modifier = Modifier.clearAndSetSemantics {},
                        )
                    }
                    field()
                }
                if (state.isPhoneValid) {
                    Icon(
                        painterResource(R.drawable.ic_circle_check),
                        contentDescription = stringResource(R.string.sign_up_phone_valid),
                        tint = PubkyColors.Brand,
                        modifier = Modifier.size(24.dp).testTag(TestTags.SIGN_UP_PHONE_VALID),
                    )
                }
            }
        },
    )
}

// Code

/** iOS `CodeStep`. It has no Back, as on iOS and web, so system back is not taken: it leaves the app, and the step waits. */
@Composable
internal fun CodeStep(state: SignupState, actions: SignupActions) {
    StepScaffold(
        TestTags.SCREEN_SIGN_UP_CODE,
        R.string.sign_up_enter,
        R.string.sign_up_code_highlight,
        stringResource(R.string.sign_up_code_subtitle, state.phoneNumber),
    ) {
        StepCard {
            CardHeader(
                R.string.sign_up_code_label,
                listOf(stringResource(R.string.sign_up_code_hint, state.phoneNumber), stringResource(R.string.sign_up_code_channels)),
            )
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.s2)) {
                CodeField(state, actions::typeCode)
                MessageLine(state.message)
            }
        }
        ButtonPair(
            leading = {
                PubkyButton(
                    text = if (state.resendSeconds > 0) stringResource(R.string.sign_up_resend_in, state.resendSeconds) else stringResource(R.string.sign_up_resend),
                    onClick = actions::resend,
                    variant = PubkyButtonVariant.Secondary,
                    size = PubkyButtonSize.Large,
                    enabled = state.canResend,
                    modifier = Modifier.testTag(TestTags.SIGN_UP_RESEND),
                )
            },
            trailing = {
                PubkyButton(
                    text = stringResource(R.string.sign_up_verify_code),
                    onClick = actions::verifyCode,
                    variant = PubkyButtonVariant.Action,
                    size = PubkyButtonSize.Large,
                    enabled = state.isCodeComplete && !state.isVerifying,
                    busy = state.isVerifying,
                    modifier = Modifier.testTag(TestTags.SIGN_UP_VERIFY),
                )
            },
        )
    }
}

/**
 * Six boxes, each showing its digit, drawn by the one field that takes the typing: a tap anywhere on them focuses it, a
 * whole code can be pasted, and the system may offer the one from the text message. A listener hears the field, not the boxes.
 */
@Composable
private fun CodeField(state: SignupState, type: (String) -> Unit) {
    val before = remember { state.code }
    val typed = remember { TextFieldState(before) }
    OnTyped(typed, before, type)
    var isFocused by remember { mutableStateOf(false) }
    val label = stringResource(R.string.sign_up_code_label)
    val wrong = state.message?.let { stringResource(it.text) }
    BasicTextField(
        state = typed,
        inputTransformation = OnlyCodeDigits,
        lineLimits = TextFieldLineLimits.SingleLine,
        textStyle = CardTextStyle.copy(color = Color.Transparent),
        cursorBrush = SolidColor(Color.Transparent),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, autoCorrectEnabled = false, imeAction = ImeAction.Done),
        modifier = Modifier
            .fillMaxWidth()
            .focusRequester(focusedOnce())
            .onFocusChanged { isFocused = it.isFocused }
            .testTag(TestTags.SIGN_UP_CODE)
            .semantics {
                contentDescription = label
                contentType = ContentType.SmsOtpCode
                if (wrong != null) error(wrong)
            },
        decorator = { field ->
            Box {
                CodeBoxes(typed.text.toString(), isFocused)
                Box(contentAlignment = Alignment.CenterStart, modifier = Modifier.matchParentSize()) { field() }
            }
        },
    )
}

/** What does not count is not kept in the field either. */
private val OnlyCodeDigits = InputTransformation {
    val digits = SignupState.digitsOf(asCharSequence().toString())
    if (digits.length != length) {
        replace(0, length, digits)
        placeCursorAtEnd()
    }
}

/**
 * Tells [type] every change of [typed], which began as [before]. A change is told a moment after it is made, so the last one may still
 * be untold when a rotation takes the field away: it is told then.
 */
@Composable
private fun OnTyped(typed: TextFieldState, before: String, type: (String) -> Unit) {
    val current by rememberUpdatedState(type)
    val tell = remember(typed) {
        var told = before
        { text: String ->
            if (text != told) {
                told = text
                current(text)
            }
        }
    }
    LaunchedEffect(typed) { snapshotFlow { typed.text.toString() }.collect { tell(it) } }
    DisposableEffect(typed) { onDispose { tell(typed.text.toString()) } }
}

/** They grow with the text size, and wrap where six do not fit. */
@Composable
private fun CodeBoxes(code: String, isFocused: Boolean) {
    val (width, height) = with(LocalDensity.current) { 33.sp.toDp() to 56.sp.toDp() }
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(Spacing.s3),
        verticalArrangement = Arrangement.spacedBy(Spacing.s3),
        modifier = Modifier.clearAndSetSemantics {},
    ) {
        repeat(SignupState.CODE_LENGTH) { index ->
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(width, height)
                    .fieldFrame(if (isFocused && index == code.length) PubkyColors.Brand else PubkyColors.Input),
            ) {
                Text(code.getOrNull(index)?.toString().orEmpty(), style = CardTextStyle, color = PubkyColors.Brand)
            }
        }
    }
}

// Pieces the steps share

/** The logo, a title of two colours and what the step shows. Each step starts at its top, and names its pane for TalkBack. */
@Composable
internal fun StepScaffold(
    tag: String,
    @StringRes lead: Int,
    @StringRes highlight: Int,
    subtitle: String,
    lineBreak: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    val first = stringResource(lead)
    val second = stringResource(highlight)
    Column(
        verticalArrangement = Arrangement.spacedBy(Spacing.s6),
        modifier = Modifier
            .fillMaxSize()
            .background(PubkyColors.Background)
            .safeDrawingPadding()
            .semantics { paneTitle = "$first $second" }
            .testTag(tag)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = Spacing.s4, vertical = Spacing.s6),
    ) {
        Image(painterResource(R.drawable.pubky_logo), contentDescription = stringResource(R.string.app_name))
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.s4)) {
            Text(
                text = buildAnnotatedString {
                    append(first)
                    append(if (lineBreak) "\n" else " ")
                    withStyle(SpanStyle(color = PubkyColors.Brand)) { append(second) }
                },
                style = TextStyle(fontFamily = InterTight, fontWeight = FontWeight.Bold, fontSize = 48.sp, lineHeight = 48.sp),
                color = PubkyColors.Foreground,
                modifier = Modifier.testTag(TestTags.SIGN_UP_TITLE).semantics { heading() },
            )
            Text(subtitle, style = LeadStyle, color = PubkyColors.MutedForeground, modifier = Modifier.testTag(TestTags.SIGN_UP_SUBTITLE))
        }
        content()
    }
}

@Composable
internal fun StepCard(content: @Composable ColumnScope.() -> Unit) = Column(
    verticalArrangement = Arrangement.spacedBy(Spacing.s6),
    modifier = Modifier.fillMaxWidth().background(PubkyColors.Card, CardShape).padding(Spacing.s6),
    content = content,
)

@Composable
private fun CardHeader(@StringRes title: Int, lines: List<String>) = Column(verticalArrangement = Arrangement.spacedBy(Spacing.s3)) {
    Text(
        text = stringResource(title),
        style = TextStyle(fontFamily = InterTight, fontWeight = FontWeight.Bold, fontSize = 24.sp, lineHeight = 32.sp),
        color = PubkyColors.Foreground,
        modifier = Modifier.semantics { heading() },
    )
    Column { for (line in lines) Text(line, style = CardTextStyle, color = CardTextColor) }
}

/** A live region, so TalkBack says a message that appears without moving its focus. */
@Composable
private fun MessageLine(message: SignupMessage?) {
    if (message == null) return
    Text(
        text = stringResource(message.text),
        style = CaptionStyle,
        color = PubkyColors.Destructive,
        modifier = Modifier.testTag(TestTags.SIGN_UP_MESSAGE).semantics { liveRegion = LiveRegionMode.Polite },
    )
}

@Composable
internal fun LinkedText(@StringRes copy: Int, links: List<Pair<String, () -> Unit>>, modifier: Modifier = Modifier) =
    Text(linkedCopy(copy, links), style = CaptionStyle, color = PubkyColors.MutedForeground, modifier = modifier)

/** Side by side, [trailing] taking the room that is left; where their labels do not fit, [trailing] above [leading]. */
@Composable
internal fun ButtonPair(leading: @Composable () -> Unit, trailing: @Composable () -> Unit) {
    Layout(contents = listOf(leading, trailing), modifier = Modifier.fillMaxWidth()) { (first, second), constraints ->
        val width = constraints.maxWidth
        val own = first.single().maxIntrinsicWidth(Constraints.Infinity)
        val others = second.single().maxIntrinsicWidth(Constraints.Infinity)
        val gap = Spacing.s4.roundToPx()
        if (own + gap + others <= width) {
            val start = first.single().measure(Constraints.fixedWidth(own))
            val end = second.single().measure(Constraints.fixedWidth(width - own - gap))
            val height = maxOf(start.height, end.height)
            layout(width, height) {
                start.placeRelative(0, (height - start.height) / 2)
                end.placeRelative(own + gap, (height - end.height) / 2)
            }
        } else {
            val above = second.single().measure(Constraints.fixedWidth(width))
            val below = first.single().measure(Constraints.fixedWidth(width))
            val top = above.height + Spacing.s3.roundToPx()
            layout(width, top + below.height) {
                above.placeRelative(0, 0)
                below.placeRelative(0, top)
            }
        }
    }
}

/** Takes the focus, and with it the keyboard, as its step appears. */
@Composable
private fun focusedOnce(): FocusRequester {
    val focus = remember { FocusRequester() }
    LaunchedEffect(focus) { focus.requestFocus() }
    return focus
}

private fun Modifier.fieldFrame(line: Color): Modifier =
    background(PubkyColors.Background.copy(alpha = 0.2f), CardShape).border(1.dp, line, CardShape)

private val CardShape = RoundedCornerShape(8.dp)
internal val CardTextStyle = TextStyle(fontFamily = InterTight, fontWeight = FontWeight.Medium, fontSize = 16.sp, lineHeight = 24.sp)
internal val CardTextColor = PubkyColors.SecondaryForeground.copy(alpha = 0.8f)

private object NoActions : SignupActions {
    override fun open() = Unit
    override fun leave() = Unit
    override fun receiveCode() = Unit
    override fun typePhone(text: String) = Unit
    override fun backToSelection() = Unit
    override fun sendCode() = Unit
    override fun typeCode(text: String) = Unit
    override fun verifyCode() = Unit
    override fun resend() = Unit
    override fun continueWith(signer: AuthSigner) = Unit
    override fun startOver() = Unit
}

@Preview(widthDp = 375, heightDp = 812)
@Composable
private fun SelectionPreview() {
    PubkyTheme { SelectionStep(SignupState(SignupStep.SELECTION, SmsAvailability.AVAILABLE), NoActions) {} }
}

@Preview(widthDp = 375, heightDp = 812)
@Preview(widthDp = 320, heightDp = 640, fontScale = 2f)
@Composable
private fun CodePreview() {
    PubkyTheme {
        CodeStep(SignupState(SignupStep.CODE, phoneNumber = "+12015550123", code = "123", message = SignupMessage.INVALID_CODE, resendSeconds = 42), NoActions)
    }
}
