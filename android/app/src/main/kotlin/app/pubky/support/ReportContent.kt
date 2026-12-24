package app.pubky.support

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.pubky.R
import app.pubky.compose.TextFieldStyle
import app.pubky.home.REFLOW_FONT_SCALE
import app.pubky.ui.PubkyButton
import app.pubky.ui.PubkyButtonVariant
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.Spacing

/** iOS `ReportPostView`: the issue, the reason, then "Report Sent". [open] opens a web page. */
@Composable
internal fun ReportContent(model: ReportModel, open: (address: String) -> Unit) {
    val form = model.form
    val failure = form.failure?.words(noAnswer = R.string.report_no_answer)
    val thanks = stringResource(R.string.report_sent)
    SentHaptics(form)
    SupportScreen(
        title = if (form.isSent) R.string.report_sent_title else R.string.report_title,
        tag = SupportTags.REPORT,
        occasion = form.failure ?: form.isSent,
        said = if (form.isSent) thanks else failure,
        // Each step starts at its top.
        page = model.step,
        bottom = { Footer(model, open) },
    ) {
        when (model.step) {
            ReportModel.Step.ISSUE -> {
                Paragraph(R.string.report_issue_question)
                Issues(model)
            }
            ReportModel.Step.REASON -> {
                Paragraph(R.string.report_reason_request)
                MessageFrame(
                    form,
                    placeholder = R.string.report_reason_placeholder,
                    lines = TextFieldLineLimits.MultiLine(minHeightInLines = 4, maxHeightInLines = 12),
                    counter = { Counter(form, SupportTags.REPORT_COUNTER) },
                    failure = failure,
                    failureTag = SupportTags.REPORT_ERROR,
                    fieldTag = SupportTags.REPORT_REASON,
                )
            }
            ReportModel.Step.SENT -> Paragraph(R.string.report_sent)
        }
    }
}

@Composable
private fun Paragraph(@StringRes text: Int) = Text(stringResource(text), style = TextFieldStyle, color = PubkyColors.SecondaryForeground)

@Composable
private fun Issues(model: ReportModel) {
    val name = stringResource(R.string.report_a11y_issues)
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.s1), modifier = Modifier.selectableGroup().semantics { contentDescription = name }) {
        for (issue in ReportIssue.entries) {
            val isSelected = model.issue == issue
            val color = if (isSelected) PubkyColors.Foreground else PubkyColors.MutedForeground
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Spacing.s3),
                modifier = Modifier
                    .fillMaxWidth()
                    .selectable(selected = isSelected, role = Role.RadioButton) { model.choose(issue) }
                    .testTag(SupportTags.reportIssue(issue))
                    .heightIn(min = 48.dp)
                    .padding(vertical = Spacing.s2),
            ) {
                Icon(painterResource(issue.icon), contentDescription = null, tint = color, modifier = Modifier.size(16.dp))
                Text(stringResource(issue.label), style = TextFieldStyle, color = color, modifier = Modifier.weight(1f))
                if (isSelected) Icon(painterResource(R.drawable.ic_check), contentDescription = null, tint = color, modifier = Modifier.size(20.dp))
            }
        }
    }
}

/** The step's buttons, side by side, or one under the other in large text. */
@Composable
private fun Footer(model: ReportModel, open: (address: String) -> Unit) {
    val form = model.form
    val buttons: @Composable (Modifier) -> Unit = { modifier ->
        when (model.step) {
            ReportModel.Step.ISSUE -> {
                PubkyButton(
                    stringResource(R.string.support_cancel),
                    onClick = model::cancel,
                    variant = PubkyButtonVariant.Outline,
                    modifier = modifier.testTag(SupportTags.REPORT_CANCEL),
                )
                PubkyButton(
                    stringResource(R.string.report_continue),
                    onClick = { model.goOn(open) },
                    variant = PubkyButtonVariant.Action,
                    enabled = model.issue != null,
                    modifier = modifier.testTag(SupportTags.REPORT_CONTINUE),
                )
            }
            ReportModel.Step.REASON -> {
                val cancel = stringResource(R.string.report_a11y_cancel)
                val submit = stringResource(if (form.isSubmitting) R.string.report_a11y_submitting else R.string.report_a11y_submit)
                PubkyButton(
                    stringResource(R.string.support_cancel),
                    onClick = model::cancel,
                    variant = PubkyButtonVariant.Secondary,
                    enabled = !form.isSubmitting,
                    modifier = modifier.testTag(SupportTags.REPORT_CANCEL).semantics { contentDescription = cancel },
                )
                PubkyButton(
                    stringResource(R.string.report_title),
                    onClick = model::submit,
                    variant = PubkyButtonVariant.Outline,
                    enabled = form.canSubmit,
                    busy = form.isSubmitting,
                    modifier = modifier.testTag(SupportTags.REPORT_SUBMIT).semantics { contentDescription = submit },
                )
            }
            ReportModel.Step.SENT -> PubkyButton(
                stringResource(R.string.support_done),
                onClick = model::cancel,
                variant = PubkyButtonVariant.Outline,
                icon = R.drawable.ic_check,
                modifier = modifier.testTag(SupportTags.REPORT_DONE),
            )
        }
    }
    val space = Arrangement.spacedBy(Spacing.s3)
    if (LocalDensity.current.fontScale >= REFLOW_FONT_SCALE) {
        Column(verticalArrangement = space, modifier = Modifier.fillMaxWidth().padding(Spacing.s4)) { buttons(Modifier) }
    } else {
        Row(horizontalArrangement = space, verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(Spacing.s4)) {
            buttons(Modifier.weight(1f))
        }
    }
}
