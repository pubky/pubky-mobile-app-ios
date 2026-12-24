package app.pubky.support

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.unit.dp
import app.pubky.R
import app.pubky.compose.TextFieldStyle
import app.pubky.ui.PubkyButton
import app.pubky.ui.PubkyButtonSize
import app.pubky.ui.PubkyButtonVariant
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.Spacing

/** iOS `FeedbackView`: the viewer, a field and Send, then "Feedback Received". */
@Composable
internal fun FeedbackContent(model: FeedbackModel) {
    val form = model.form
    val failure = form.failure?.words(noAnswer = R.string.feedback_no_answer)
    val thanks = stringResource(R.string.feedback_sent)
    SentHaptics(form)
    SupportScreen(
        title = if (form.isSent) R.string.feedback_sent_title else R.string.feedback_title,
        tag = SupportTags.FEEDBACK,
        occasion = form.failure ?: form.isSent,
        said = if (form.isSent) thanks else failure,
        leading = {
            PubkyButton(
                stringResource(R.string.support_cancel),
                onClick = model::cancel,
                variant = PubkyButtonVariant.Outline,
                size = PubkyButtonSize.Small,
                fullWidth = false,
                enabled = !form.isSubmitting,
                modifier = Modifier.testTag(SupportTags.FEEDBACK_CANCEL),
            )
        },
        bottom = {
            if (form.isSent) {
                PubkyButton(
                    stringResource(R.string.support_done),
                    onClick = model::cancel,
                    variant = PubkyButtonVariant.Outline,
                    icon = R.drawable.ic_check,
                    modifier = Modifier.padding(Spacing.s4).testTag(SupportTags.FEEDBACK_DONE),
                )
            }
        },
    ) {
        if (form.isSent) {
            Text(thanks, style = TextFieldStyle, color = PubkyColors.SecondaryForeground)
        } else {
            val focus = remember { FocusRequester() }
            LaunchedEffect(Unit) { focus.requestFocus() }
            MessageFrame(
                form,
                placeholder = R.string.feedback_placeholder,
                lines = TextFieldLineLimits.MultiLine(minHeightInLines = 3, maxHeightInLines = 12),
                // Once something is typed, spaces too.
                counter = if (form.characterCount == 0) null else ({ Counter(form, SupportTags.FEEDBACK_COUNTER) }),
                failure = failure,
                failureTag = SupportTags.FEEDBACK_ERROR,
                fieldTag = SupportTags.FEEDBACK_TEXT,
                focus = focus,
            ) {
                // Its place is kept while there is nothing to send.
                Box(contentAlignment = Alignment.CenterEnd, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    if (form.hasContent) {
                        PubkyButton(
                            stringResource(R.string.feedback_send),
                            onClick = form::submit,
                            variant = PubkyButtonVariant.Secondary,
                            size = PubkyButtonSize.Small,
                            fullWidth = false,
                            enabled = form.canSubmit,
                            busy = form.isSubmitting,
                            icon = R.drawable.ic_send,
                            modifier = Modifier.testTag(SupportTags.FEEDBACK_SEND),
                        )
                    }
                }
            }
        }
    }
    if (model.asksToDiscard) DiscardQuestion(keep = model::keep, discard = model::discard)
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun DiscardQuestion(keep: () -> Unit, discard: () -> Unit) = AlertDialog(
    onDismissRequest = keep,
    title = { Text(stringResource(R.string.feedback_discard_title)) },
    text = { Text(stringResource(R.string.feedback_discard_detail)) },
    confirmButton = {
        TextButton(onClick = discard, modifier = Modifier.testTag(SupportTags.FEEDBACK_DISCARD)) {
            Text(stringResource(R.string.feedback_discard), color = PubkyColors.Destructive)
        }
    },
    dismissButton = {
        TextButton(onClick = keep, modifier = Modifier.testTag(SupportTags.FEEDBACK_KEEP)) {
            Text(stringResource(R.string.support_cancel), color = PubkyColors.Foreground)
        }
    },
    modifier = Modifier.semantics { testTagsAsResourceId = true },
)
