package app.pubky.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import app.pubky.R
import app.pubky.ui.LocalAnnouncer
import app.pubky.ui.TestTags
import app.pubky.ui.theme.PubkyColors
import kotlinx.coroutines.delay

/** An accepted deletion is felt and said, as the post itself went before: iOS's `DeletedPostEffects`. Once, also for a rebuilt activity. */
@Composable
internal fun DeletionConfirmation(composers: Composers) {
    val haptics = LocalHapticFeedback.current
    val announcer = LocalAnnouncer.current
    val deletion = composers.deletion
    LaunchedEffect(deletion) {
        if (deletion == null) return@LaunchedEffect
        haptics.performHapticFeedback(HapticFeedbackType.Confirm)
        announcer.say(R.string.post_a11y_deleted)
        composers.dismissDeletion(deletion)
    }
}

/** Why a deletion or a follow failed and that it was taken back, for five seconds or as long as an accessibility service asks for: iOS's `WriteErrorBanner`. */
@Composable
internal fun WriteErrorBanner(error: WriteException, dismiss: () -> Unit, modifier: Modifier = Modifier) {
    val accessibility = LocalAccessibilityManager.current
    LaunchedEffect(error) {
        delay(accessibility?.calculateRecommendedTimeoutMillis(LIFETIME_MILLIS, containsText = true, containsControls = true) ?: LIFETIME_MILLIS)
        dismiss()
    }
    val message = if (error is WriteException.NotSignedIn) R.string.write_failed_session else R.string.write_failed
    Banner(R.drawable.ic_triangle_alert, PubkyColors.Destructive, stringResource(message), dismiss, modifier.testTag(TestTags.WRITE_ERROR))
}

private const val LIFETIME_MILLIS = 5_000L
