package app.pubky.support

import android.view.WindowManager
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import app.pubky.R
import app.pubky.compose.AVATAR
import app.pubky.compose.ComposerField
import app.pubky.home.REFLOW_FONT_SCALE
import app.pubky.navigation.LocalExternalLinks
import app.pubky.posttext.WebUrl
import app.pubky.profile.dashedBorder
import app.pubky.ui.Announcement
import app.pubky.ui.Avatar
import app.pubky.ui.theme.CaptionStyle
import app.pubky.ui.theme.InterTight
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.Spacing
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter

/** The form of [support] that is open, over the app. Inside its [app.pubky.navigation.ExternalLinkGate], which a report can lead to. */
@Composable
fun SupportForms(support: Support) {
    support.feedback?.let { SupportWindow(R.string.feedback_title, dismiss = it::cancel) { FeedbackContent(it) } }
    val external = LocalExternalLinks.current
    support.report?.let { report ->
        SupportWindow(R.string.report_title, dismiss = report::cancel) {
            ReportContent(report, open = { address -> WebUrl.parse(address)?.let(external::open) })
        }
    }
}

/** A window over the whole screen, as the composer's, where iOS has a sheet: nothing behind it can be reached. System back is [dismiss]. */
@Composable
internal fun SupportWindow(@StringRes title: Int, dismiss: () -> Unit, content: @Composable () -> Unit) = Dialog(
    onDismissRequest = dismiss,
    properties = DialogProperties(
        dismissOnClickOutside = false,
        usePlatformDefaultWidth = false,
        decorFitsSystemWindows = false,
        windowTitle = stringResource(title),
    ),
) {
    val window = (LocalView.current.parent as? DialogWindowProvider)?.window
    // Before Android 11 the keyboard's insets reach only a window that asks to be resized for it.
    @Suppress("DEPRECATION")
    SideEffect { window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE) }
    content()
}

/**
 * What is in that window: [title], after [leading] where there is room beside it, then [content], which scrolls, and [bottom] over the keyboard.
 * Split from it so that a test can size it. [said] is told to accessibility services whenever [occasion] is another.
 * Another [page] starts at its top.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun SupportScreen(
    @StringRes title: Int,
    tag: String,
    occasion: Any?,
    said: String?,
    page: Any? = null,
    leading: (@Composable () -> Unit)? = null,
    bottom: @Composable () -> Unit = {},
    content: @Composable ColumnScope.() -> Unit,
) {
    val isLarge = LocalDensity.current.fontScale >= REFLOW_FONT_SCALE
    Column(
        Modifier
            .fillMaxSize()
            // Another window than the app's, so it says again that tags double as resource IDs.
            .semantics { testTagsAsResourceId = true }
            .testTag(tag)
            .background(PubkyColors.Background)
            // The keyboard is one of them.
            .windowInsetsPadding(WindowInsets.safeDrawing),
    ) {
        Announcement(occasion, said)
        if (leading != null || !isLarge) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Spacing.s3),
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = Spacing.s4, vertical = Spacing.s1),
            ) {
                leading?.invoke()
                if (!isLarge) Title(title)
            }
        }
        Column(
            verticalArrangement = Arrangement.spacedBy(Spacing.s4),
            modifier = Modifier.weight(1f).fillMaxWidth().verticalScroll(key(page) { rememberScrollState() }).padding(Spacing.s4),
        ) {
            if (isLarge) Title(title)
            content()
        }
        bottom()
    }
}

@Composable
private fun Title(@StringRes title: Int) = Text(
    text = stringResource(title),
    style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Bold),
    color = PubkyColors.Foreground,
    modifier = Modifier.semantics { heading() },
)

/**
 * The dashed frame of both forms: the viewer, [counter] when there is one, the field, and [below] it; then why the last try failed.
 * In large text the counter has a line of its own, as it would leave none of the name.
 */
@Composable
internal fun MessageFrame(
    form: SupportForm,
    @StringRes placeholder: Int,
    lines: TextFieldLineLimits,
    counter: (@Composable () -> Unit)?,
    failure: String?,
    failureTag: String,
    fieldTag: String,
    focus: FocusRequester = remember { FocusRequester() },
    below: @Composable ColumnScope.() -> Unit = {},
) {
    // Every change of the text and of what is being composed, once it is in place.
    LaunchedEffect(form) {
        val field = form.text.field
        snapshotFlow { Triple(field.text, field.selection, field.composition) }.collect { form.text.changed() }
    }
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.s3), modifier = Modifier.fillMaxWidth().dashedBorder(PubkyColors.Input).padding(Spacing.s4)) {
        val isLarge = LocalDensity.current.fontScale >= REFLOW_FONT_SCALE
        val name = form.viewer.name
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.s3)) {
            Avatar(name = name, size = AVATAR, user = form.viewer.details)
            Text(
                text = name?.trim() ?: stringResource(R.string.post_unnamed),
                style = NameStyle,
                color = PubkyColors.Foreground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (!isLarge) counter?.invoke()
        }
        if (isLarge) counter?.invoke()
        ComposerField(
            form.text.field,
            form.text.inputTransformation,
            stringResource(placeholder),
            isEditable = !form.isSubmitting,
            modifier = Modifier.focusRequester(focus).testTag(fieldTag),
            lines = lines,
        )
        below()
    }
    if (failure != null) Text(failure, style = CaptionStyle, color = PubkyColors.Destructive, modifier = Modifier.fillMaxWidth().testTag(failureTag))
}

@Composable
internal fun Counter(form: SupportForm, tag: String) = Text(
    text = "${form.characterCount}/${SupportForm.MAX_LENGTH}",
    style = CounterStyle,
    color = PubkyColors.MutedForeground,
    modifier = Modifier.testTag(tag),
)

/** [noAnswer] is the form's own. */
@Composable
internal fun SupportOutcome.Failed.words(@StringRes noAnswer: Int): String = when (this) {
    is SupportOutcome.Refused -> message
    is SupportOutcome.RefusedWithout -> stringResource(R.string.support_refused, status.toString())
    is SupportOutcome.NoAnswer -> stringResource(noAnswer)
    is SupportOutcome.NoName -> stringResource(R.string.support_no_name)
}

/** A sent message is felt once, not again after a rotation. */
@Composable
internal fun SentHaptics(form: SupportForm) {
    val haptics = LocalHapticFeedback.current
    LaunchedEffect(form) {
        snapshotFlow { form.isSent }.drop(1).filter { it }.collect { haptics.performHapticFeedback(HapticFeedbackType.Confirm) }
    }
}

private val NameStyle = TextStyle(fontFamily = InterTight, fontWeight = FontWeight.Bold, fontSize = 16.sp, lineHeight = 24.sp)

/** iOS's `PubkyFont.label`, whose digits are all as wide. */
private val CounterStyle = TextStyle(
    fontFamily = InterTight,
    fontWeight = FontWeight.Medium,
    fontSize = 12.sp,
    lineHeight = 16.sp,
    letterSpacing = 1.2.sp,
    fontFeatureSettings = "tnum",
)
