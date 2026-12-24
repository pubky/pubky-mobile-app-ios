package app.pubky.deletion

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.pubky.R
import app.pubky.compose.Banner
import app.pubky.home.BodyStyle
import app.pubky.profile.ProfileSheet
import app.pubky.ui.PubkyButton
import app.pubky.ui.PubkyButtonVariant
import app.pubky.ui.theme.InterTight
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.Spacing
import kotlinx.coroutines.delay

/**
 * iOS `DeleteAccountSheet`, over the app while [deletion] is open. It belongs to the shell and not to Settings, so a deletion that runs is in
 * front of everything also in a rebuilt activity, and nothing closes it until it is over.
 */
@Composable
internal fun DeleteAccountSheet(deletion: AccountDeletion) =
    ProfileSheet(stringResource(R.string.delete_account), isOpen = deletion.isOpen, close = deletion::close, stays = deletion.isRunning) { DeleteAccountContent(deletion) }

/** What the sheet holds. Split from it so a test can size it: a sheet is a window of its own and ignores a test's size. */
@Composable
internal fun DeleteAccountContent(deletion: AccountDeletion) {
    val progress = deletion.progress
    Column(
        verticalArrangement = Arrangement.spacedBy(Spacing.s6),
        modifier = Modifier
            .testTag(DeletionTags.SHEET)
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(bottom = Spacing.s6),
    ) {
        deletion.failure?.let { FailureBanner(it, deletion::dismissFailure) }
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.s2), modifier = Modifier.padding(horizontal = Spacing.s6)) {
            Text(
                text = stringResource(R.string.delete_account),
                style = TextStyle(fontFamily = InterTight, fontWeight = FontWeight.Bold, fontSize = 24.sp, lineHeight = 32.sp),
                color = PubkyColors.Foreground,
                modifier = Modifier.semantics { heading() },
            )
            Text(stringResource(R.string.delete_account_question), style = BodyStyle, color = PubkyColors.Foreground.copy(alpha = 0.8f))
        }
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.s3), modifier = Modifier.padding(horizontal = Spacing.s6)) {
            PubkyButton(
                text = if (progress == null) stringResource(R.string.delete_account) else stringResource(R.string.delete_account_running, progress),
                onClick = deletion::delete,
                variant = PubkyButtonVariant.Destructive,
                enabled = progress == null,
                icon = R.drawable.ic_trash_2,
                modifier = Modifier.testTag(DeletionTags.CONFIRM),
            )
            PubkyButton(
                text = stringResource(R.string.delete_account_cancel),
                onClick = deletion::close,
                variant = PubkyButtonVariant.Outline,
                enabled = progress == null,
                modifier = Modifier.testTag(DeletionTags.CANCEL),
            )
            SpokenProgress(progress)
        }
    }
}

/** Reads out the start and every quarter: a percent at a time would never be heard to its end. There all the time, as only a change is read out. */
@Composable
private fun SpokenProgress(progress: Int?) {
    val words = progress?.let { stringResource(R.string.delete_account_running, it / QUARTER * QUARTER) }
    Box(
        Modifier.size(1.dp).testTag(DeletionTags.PROGRESS).semantics {
            liveRegion = LiveRegionMode.Polite
            if (words != null) contentDescription = words
        },
    )
}

/** For iOS's five seconds, or as long as an accessibility service asks for. In the sheet, which would hide the shell's. */
@Composable
private fun FailureBanner(failure: AccountDeletion.Failure, dismiss: () -> Unit) {
    val accessibility = LocalAccessibilityManager.current
    LaunchedEffect(failure) {
        delay(accessibility?.calculateRecommendedTimeoutMillis(FAILURE_MILLIS, containsText = true, containsControls = true) ?: FAILURE_MILLIS)
        dismiss()
    }
    Banner(R.drawable.ic_triangle_alert, PubkyColors.Destructive, stringResource(R.string.delete_account_failed), dismiss, Modifier.testTag(DeletionTags.FAILURE))
}

private const val QUARTER = 25
private const val FAILURE_MILLIS = 5_000L
