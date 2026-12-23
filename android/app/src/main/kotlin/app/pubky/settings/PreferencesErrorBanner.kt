package app.pubky.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import app.pubky.R
import app.pubky.compose.Banner
import app.pubky.compose.WriteErrorBanner
import app.pubky.compose.WriteException
import app.pubky.preferences.PreferencesFailure
import app.pubky.ui.TestTags
import app.pubky.ui.theme.PubkyColors
import kotlinx.coroutines.delay

/**
 * Why a setting or a mute is not on the homeserver, for as long as every failed write says so (iOS `WriteErrorBanner`), and whether the
 * change was taken back. iOS says of a failed mute that it was kept, which it was not.
 */
@Composable
internal fun PreferencesErrorBanner(failure: PreferencesFailure, dismiss: () -> Unit, modifier: Modifier = Modifier) {
    if (failure.isUndone || failure.error is WriteException.NotSignedIn) {
        WriteErrorBanner(failure.error, dismiss, modifier)
        return
    }
    val accessibility = LocalAccessibilityManager.current
    LaunchedEffect(failure) {
        delay(accessibility?.calculateRecommendedTimeoutMillis(LIFETIME_MILLIS, containsText = true, containsControls = true) ?: LIFETIME_MILLIS)
        dismiss()
    }
    Banner(R.drawable.ic_triangle_alert, PubkyColors.Destructive, stringResource(R.string.settings_change_kept), dismiss, modifier.testTag(TestTags.WRITE_ERROR))
}

private const val LIFETIME_MILLIS = 5_000L
