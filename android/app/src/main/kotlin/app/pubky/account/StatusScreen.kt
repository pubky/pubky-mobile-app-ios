package app.pubky.account

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import app.pubky.R
import app.pubky.auth.AuthSigner
import app.pubky.ui.PubkyButton
import app.pubky.ui.PubkyButtonSize
import app.pubky.ui.PubkyButtonVariant
import app.pubky.ui.TestTags
import app.pubky.ui.theme.CaptionStyle
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.PubkyTheme
import app.pubky.ui.theme.Spacing

/** What a [StatusScreen]'s button does. */
enum class StatusAction { CANCEL_SIGN_IN, RETRY, SIGN_OUT }

data class StatusButton(@StringRes val label: Int, val action: StatusAction)

/**
 * What a screen between signing in and signed in says. [wallet] is the name both texts take. Without an [icon] it shows
 * that something is under way.
 */
data class StatusCopy(
    /** The screen's test tag. */
    val tag: String,
    @StringRes val title: Int,
    @StringRes val body: Int? = null,
    @StringRes val note: Int? = null,
    @StringRes val wallet: Int? = null,
    @DrawableRes val icon: Int? = null,
    val buttons: List<StatusButton> = emptyList(),
)

private val SignOut = StatusButton(R.string.account_sign_out, StatusAction.SIGN_OUT)

/** iOS `RestoringView`. */
internal val restoringCopy = StatusCopy(TestTags.SCREEN_RESTORING, R.string.restoring_title)

/** iOS `WaitingForRingView`. A sign-in picked up after the app was killed does not know its wallet, and is finishing. */
internal fun copyOf(waiting: AccountState.WaitingForWallet): StatusCopy {
    val signer = waiting.signer
    val cancel = listOf(StatusButton(R.string.waiting_cancel, StatusAction.CANCEL_SIGN_IN))
    return if (waiting.finishing || signer == null) {
        StatusCopy(TestTags.SCREEN_WAITING, R.string.finishing_title, R.string.finishing_body, buttons = cancel)
    } else {
        StatusCopy(
            TestTags.SCREEN_WAITING,
            R.string.waiting_title,
            // Bitkit never comes back by itself, which somebody new cannot know.
            if (waiting.isSignUp && signer == AuthSigner.BITKIT) R.string.waiting_body_sign_up_bitkit else R.string.waiting_body,
            wallet = when (signer) {
                AuthSigner.RING -> R.string.wallet_ring
                AuthSigner.BITKIT -> R.string.wallet_bitkit
            },
            buttons = cancel,
        )
    }
}

/** iOS `RestoreFailedView`, and one case it does not have: a sign-in, not a session, that could not be picked up. */
internal fun copyOf(failure: RestoreFailure): StatusCopy {
    val message = when (failure) {
        RestoreFailure.SESSION_STORE_UNAVAILABLE -> R.string.restore_failed_store
        RestoreFailure.HOMESERVER_UNREACHABLE -> R.string.restore_failed_unreachable
        RestoreFailure.SESSION_NOT_CHECKED -> R.string.restore_failed_not_checked
        RestoreFailure.MIGRATION_NOT_CHECKED -> R.string.restore_failed_migration
        RestoreFailure.PROFILE_NOT_CHECKED -> R.string.restore_failed_profile
        RestoreFailure.PROFILE_CHECK_TIMED_OUT -> R.string.restore_failed_profile_timeout
        RestoreFailure.PENDING_SIGN_IN_UNAVAILABLE -> return StatusCopy(
            TestTags.SCREEN_RESTORE_FAILED,
            R.string.pending_failed_title,
            R.string.pending_failed_body,
            R.string.pending_failed_note,
            icon = R.drawable.ic_triangle_alert,
            buttons = listOf(
                StatusButton(R.string.restore_failed_retry, StatusAction.RETRY),
                StatusButton(R.string.pending_failed_start_over, StatusAction.SIGN_OUT),
            ),
        )
    }
    return StatusCopy(
        TestTags.SCREEN_RESTORE_FAILED,
        R.string.restore_failed_title,
        message,
        R.string.restore_failed_note,
        icon = R.drawable.ic_triangle_alert,
        buttons = listOf(StatusButton(R.string.restore_failed_retry, StatusAction.RETRY), SignOut),
    )
}

/** iOS `UnsupportedSessionView`, whose text is only true for a record of another version. */
internal fun copyOf(unusable: UnusableReason): StatusCopy = StatusCopy(
    TestTags.SCREEN_UNUSABLE_SESSION,
    R.string.unusable_title,
    when (unusable) {
        UnusableReason.UNSUPPORTED -> R.string.unusable_unsupported
        UnusableReason.KEY_LOST, UnusableReason.DAMAGED -> R.string.unusable_unreadable
    },
    icon = R.drawable.ic_key_round,
    buttons = listOf(SignOut),
)

/** Android's own, until it can create a profile. */
internal val profileMissingCopy = StatusCopy(
    TestTags.SCREEN_PROFILE_MISSING,
    R.string.profile_missing_title,
    R.string.profile_missing_body,
    R.string.profile_missing_note,
    icon = R.drawable.ic_circle_user_round,
    buttons = listOf(StatusButton(R.string.profile_missing_retry, StatusAction.RETRY), SignOut),
)

/** Android's own: signed in, but whom the viewer muted or whether they blur is not known. iOS goes on with its defaults. */
internal val preferencesUnavailableCopy = StatusCopy(
    TestTags.SCREEN_PREFERENCES_UNAVAILABLE,
    R.string.preferences_unavailable_title,
    R.string.preferences_unavailable_body,
    R.string.preferences_unavailable_note,
    icon = R.drawable.ic_triangle_alert,
    buttons = listOf(StatusButton(R.string.restore_failed_retry, StatusAction.RETRY), SignOut),
)

/**
 * One screen for every [StatusCopy], so that one following another changes its texts in place: TalkBack is told the new
 * title, as the pane's, and the new body, a live region. System back is not taken: it leaves the app, and whatever is under
 * way goes on.
 */
@Composable
fun StatusScreen(copy: StatusCopy, act: (StatusAction) -> Unit, modifier: Modifier = Modifier) {
    val arguments = copy.wallet?.let { arrayOf<Any>(stringResource(it)) } ?: emptyArray()
    val title = stringResource(copy.title, *arguments)
    BoxWithConstraints(
        modifier
            .fillMaxSize()
            .background(PubkyColors.Background)
            .safeDrawingPadding()
            .semantics { paneTitle = title }
            .testTag(copy.tag),
    ) {
        // Every screen starts at its top.
        val scroll = key(copy.tag) { rememberScrollState() }
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier
                .verticalScroll(scroll)
                .heightIn(min = maxHeight)
                .fillMaxWidth()
                .padding(horizontal = Spacing.s4, vertical = Spacing.s6),
        ) {
            // In a column that scrolls, weights share what is left of its minimum height, which may be nothing. So only the
            // spacers around the texts have one: the texts themselves always get the height they need.
            Spacer(Modifier.weight(1f))
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(Spacing.s2),
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (copy.icon == null) {
                    CircularProgressIndicator(
                        color = PubkyColors.Brand,
                        modifier = Modifier.padding(bottom = Spacing.s4).clearAndSetSemantics {},
                    )
                } else {
                    Icon(
                        painterResource(copy.icon),
                        contentDescription = null,
                        tint = PubkyColors.MutedForeground,
                        modifier = Modifier.padding(bottom = Spacing.s4).size(44.dp),
                    )
                }
                Text(
                    text = title,
                    style = MaterialTheme.typography.headlineSmall,
                    color = PubkyColors.Foreground,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.testTag(TestTags.STATUS_TITLE).semantics { heading() },
                )
                if (copy.body != null) {
                    Text(
                        text = stringResource(copy.body, *arguments),
                        style = MaterialTheme.typography.bodyLarge,
                        color = PubkyColors.MutedForeground,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.testTag(TestTags.STATUS_BODY).semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
                if (copy.note != null) {
                    Text(
                        text = stringResource(copy.note),
                        style = CaptionStyle,
                        color = PubkyColors.MutedForeground,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.testTag(TestTags.STATUS_NOTE),
                    )
                }
            }
            Spacer(Modifier.weight(1f))
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.s3), modifier = Modifier.padding(top = Spacing.s6)) {
                for (button in copy.buttons) {
                    key(button.action) {
                        PubkyButton(
                            text = stringResource(button.label),
                            onClick = { act(button.action) },
                            variant = when (button.action) {
                                StatusAction.RETRY -> PubkyButtonVariant.Action
                                StatusAction.CANCEL_SIGN_IN, StatusAction.SIGN_OUT -> PubkyButtonVariant.Secondary
                            },
                            size = PubkyButtonSize.Large,
                            modifier = Modifier.testTag(TestTags.statusButton(button.action.name)),
                        )
                    }
                }
            }
        }
    }
}

@Preview(widthDp = 360, heightDp = 720)
@Preview(widthDp = 320, heightDp = 480, fontScale = 2f)
@Composable
private fun RestoreFailedPreview() {
    PubkyTheme { StatusScreen(copyOf(RestoreFailure.HOMESERVER_UNREACHABLE), {}) }
}

@Preview(widthDp = 360, heightDp = 720)
@Composable
private fun ProfileMissingPreview() {
    PubkyTheme { StatusScreen(profileMissingCopy, {}) }
}
