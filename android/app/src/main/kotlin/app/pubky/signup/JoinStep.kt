package app.pubky.signup

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import app.pubky.R
import app.pubky.account.FooterLink
import app.pubky.account.NoticeCard
import app.pubky.account.SignInNotice
import app.pubky.account.copyOf
import app.pubky.auth.AuthSigner
import app.pubky.ui.PubkyButton
import app.pubky.ui.PubkyButtonSize
import app.pubky.ui.PubkyButtonVariant
import app.pubky.ui.TestTags
import app.pubky.ui.theme.CaptionStyle
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.Spacing

/**
 * The sign-up at its step: iOS `FairAccessScreen`. [notice] and [isStarting] are the attempt's with the wallet, and only the
 * last step shows them.
 */
@Composable
internal fun SignupScreen(
    state: SignupState,
    actions: SignupActions,
    notice: SignInNotice?,
    isStarting: Boolean,
    getWallet: (AuthSigner) -> Unit,
    openLink: (String) -> Unit,
) = when (state.step) {
    SignupStep.SELECTION -> SelectionStep(state, actions, openLink)
    SignupStep.PHONE -> PhoneStep(state, actions)
    SignupStep.CODE -> CodeStep(state, actions)
    SignupStep.JOIN -> JoinStep(actions, notice, isStarting, getWallet, openLink)
}

/**
 * iOS `JoinView`, with Bitkit as a second wallet. A cancel says nothing, as on iOS: "No changes were made" would be wrong once the
 * wallet has made the pubky. System back is not taken: Back gives up the code, so only its button does.
 */
@Composable
private fun JoinStep(
    actions: SignupActions,
    notice: SignInNotice?,
    isStarting: Boolean,
    getWallet: (AuthSigner) -> Unit,
    openLink: (String) -> Unit,
) = StepScaffold(
    TestTags.SCREEN_JOIN,
    R.string.join_title_lead,
    R.string.join_title_highlight,
    stringResource(R.string.join_subtitle),
    lineBreak = true,
) {
    if (notice != null && notice != SignInNotice.Cancelled) NoticeCard(copyOf(notice, isSignUp = true), getWallet)
    StepCard {
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.s3)) {
            Image(painterResource(R.drawable.pubky_ring_logo), contentDescription = stringResource(R.string.wallet_ring))
            Text(stringResource(R.string.join_install), style = CardTextStyle, color = CardTextColor)
        }
        PubkyButton(
            text = stringResource(R.string.notice_get_ring),
            onClick = { getWallet(AuthSigner.RING) },
            variant = PubkyButtonVariant.Secondary,
            icon = R.drawable.ic_download,
            fullWidth = false,
            modifier = Modifier.testTag(TestTags.JOIN_GET_RING),
        )
    }
    LinkedText(
        R.string.join_keychains,
        listOf(
            stringResource(R.string.wallet_ring) to { openLink(RING_PAGE) },
            stringResource(R.string.sign_in_legal_core) to { openLink(FooterLink.PUBKY_CORE.url) },
        ),
        Modifier.testTag(TestTags.JOIN_KEYCHAINS),
    )
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.s3)) {
        ContinueButton(R.string.join_continue_ring, isStarting, TestTags.JOIN_RING) { actions.continueWith(AuthSigner.RING) }
        // Before Bitkit covers the app, and before its button is read out: nothing over there brings the user back.
        Text(
            stringResource(R.string.waiting_body_sign_up_bitkit, stringResource(R.string.wallet_bitkit)),
            style = CaptionStyle,
            color = PubkyColors.MutedForeground,
            modifier = Modifier.testTag(TestTags.JOIN_BITKIT_RETURN),
        )
        ContinueButton(R.string.join_continue_bitkit, isStarting, TestTags.JOIN_BITKIT) { actions.continueWith(AuthSigner.BITKIT) }
        PubkyButton(
            text = stringResource(R.string.sign_up_back),
            onClick = actions::startOver,
            variant = PubkyButtonVariant.Outline,
            size = PubkyButtonSize.Large,
            enabled = !isStarting,
            modifier = Modifier.testTag(TestTags.JOIN_BACK),
        )
    }
}

@Composable
private fun ContinueButton(label: Int, isStarting: Boolean, tag: String, onClick: () -> Unit) = PubkyButton(
    text = stringResource(if (isStarting) R.string.sign_in_preparing else label),
    onClick = onClick,
    variant = PubkyButtonVariant.Action,
    size = PubkyButtonSize.Large,
    enabled = !isStarting,
    busy = isStarting,
    modifier = Modifier.testTag(tag),
)

private const val RING_PAGE = "https://pubkyring.app/"
