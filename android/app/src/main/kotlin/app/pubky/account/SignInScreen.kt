package app.pubky.account

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.pubky.R
import app.pubky.auth.AuthSigner
import app.pubky.auth.WalletOpenOutcome
import app.pubky.ui.Panel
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

/**
 * The sign-in screen: iOS `SignInView`. The footer sits at the bottom where everything fits, and the whole scrolls where it
 * does not. System back is not taken: it leaves the app.
 *
 * One call for signed out and [isStarting], so that its buttons stay the same ones, and keep TalkBack's focus, while a
 * notice comes or goes and while a sign-in starts.
 */
@Composable
fun SignInScreen(
    notice: SignInNotice?,
    isStarting: Boolean,
    signIn: (AuthSigner) -> Unit,
    newHere: () -> Unit,
    getWallet: (AuthSigner) -> Unit,
    openLink: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val name = stringResource(R.string.sign_in_pane)
    Box(
        modifier
            .fillMaxSize()
            .background(PubkyColors.Background)
            .clipToBounds()
            .semantics { paneTitle = name }
            .testTag(TestTags.SCREEN_SIGN_IN),
    ) {
        Swirl(Modifier.align(AbsoluteAlignment.BottomRight))
        BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding()) {
            Column(
                Modifier
                    .verticalScroll(rememberScrollState())
                    .heightIn(min = maxHeight)
                    .fillMaxWidth()
                    .padding(horizontal = Spacing.s4)
                    .padding(top = Spacing.s6, bottom = Spacing.s6),
            ) {
                Image(painterResource(R.drawable.pubky_logo), contentDescription = stringResource(R.string.app_name))
                Title(Modifier.padding(top = TITLE_TOP))
                Text(
                    text = stringResource(R.string.sign_in_lead),
                    style = LeadStyle,
                    color = PubkyColors.MutedForeground,
                    modifier = Modifier.padding(top = Spacing.s6),
                )
                if (notice != null) NoticeCard(copyOf(notice), getWallet, Modifier.padding(top = Spacing.s6))
                Column(
                    verticalArrangement = Arrangement.spacedBy(Spacing.s3),
                    modifier = Modifier.padding(top = Spacing.s6),
                ) {
                    SignerButton(R.string.sign_in_ring, R.drawable.ic_log_in, isStarting, TestTags.SIGN_IN_RING) {
                        signIn(AuthSigner.RING)
                    }
                    SignerButton(R.string.sign_in_bitkit, R.drawable.ic_bitkit, isStarting, TestTags.SIGN_IN_BITKIT) {
                        signIn(AuthSigner.BITKIT)
                    }
                    PubkyButton(
                        text = stringResource(R.string.sign_up_new_here),
                        onClick = newHere,
                        variant = PubkyButtonVariant.Secondary,
                        size = PubkyButtonSize.Large,
                        enabled = !isStarting,
                        icon = R.drawable.ic_user_round_plus,
                        modifier = Modifier.testTag(TestTags.SIGN_IN_NEW_HERE),
                    )
                }
                // Two spacers: where the column scrolls a weight is given no height, whatever its minimum.
                Spacer(Modifier.height(Spacing.s8))
                Spacer(Modifier.weight(1f))
                SignInFooter(openLink)
            }
        }
    }
}

@Composable
private fun Title(modifier: Modifier) {
    val first = stringResource(R.string.sign_in_title_brand)
    val rest = stringResource(R.string.sign_in_title_rest)
    Text(
        text = buildAnnotatedString {
            withStyle(SpanStyle(color = PubkyColors.Brand)) { append(first) }
            append("\n")
            append(rest)
        },
        style = TitleStyle,
        color = PubkyColors.Foreground,
        modifier = modifier.testTag(TestTags.SIGN_IN_TITLE).semantics { heading() },
    )
}

@Composable
private fun SignerButton(label: Int, icon: Int, isStarting: Boolean, tag: String, onClick: () -> Unit) {
    PubkyButton(
        text = stringResource(if (isStarting) R.string.sign_in_preparing else label),
        onClick = onClick,
        variant = PubkyButtonVariant.Action,
        size = PubkyButtonSize.Large,
        enabled = !isStarting,
        busy = isStarting,
        icon = icon,
        modifier = Modifier.testTag(tag),
    )
}

/** Both texts are live regions, so TalkBack says a notice that appears or changes without moving its focus. */
@Composable
internal fun NoticeCard(copy: SignInNoticeCopy, getWallet: (AuthSigner) -> Unit, modifier: Modifier = Modifier) {
    Panel(Spacing.s2, modifier.testTag(TestTags.SIGN_IN_NOTICE)) {
        Text(
            text = stringResource(copy.title),
            style = CaptionStyle,
            color = PubkyColors.Foreground,
            modifier = Modifier.testTag(TestTags.SIGN_IN_NOTICE_TITLE).semantics { liveRegion = LiveRegionMode.Polite },
        )
        Text(
            text = stringResource(copy.detail),
            style = CaptionStyle,
            color = PubkyColors.MutedForeground,
            modifier = Modifier.testTag(TestTags.SIGN_IN_NOTICE_DETAIL).semantics { liveRegion = LiveRegionMode.Polite },
        )
        copy.missingWallet?.let { wallet ->
            TextButton(
                onClick = { getWallet(wallet) },
                // The button's padding is wider than its text: moved so that the text lines up with the notice's.
                modifier = Modifier.offset(x = -TEXT_BUTTON_PADDING).testTag(TestTags.SIGN_IN_GET_WALLET),
                contentPadding = PaddingValues(horizontal = TEXT_BUTTON_PADDING, vertical = Spacing.s2),
            ) {
                Text(
                    text = stringResource(
                        when (wallet) {
                            AuthSigner.RING -> R.string.notice_get_ring
                            AuthSigner.BITKIT -> R.string.notice_get_bitkit
                        },
                    ),
                    style = CaptionStyle,
                )
            }
        }
    }
}

/**
 * The design's first swirl: flipped, turned 7°, its centre on the right edge of the screen and 12 dp below its bottom, cut
 * by both, behind whatever scrolls over it. Under the system bars too.
 */
@Composable
private fun Swirl(modifier: Modifier) {
    Image(
        painter = painterResource(R.drawable.sign_in_swirl),
        contentDescription = null,
        modifier = modifier
            .size(SWIRL_WIDTH, SWIRL_HEIGHT)
            .absoluteOffset(x = SWIRL_WIDTH / 2, y = SWIRL_HEIGHT / 2 + 12.dp)
            .graphicsLayer(scaleY = -1f, rotationZ = 7f),
    )
}

private val SWIRL_WIDTH = 299.5.dp
private val SWIRL_HEIGHT = 304.5.dp

/** Material's own for a text button. */
private val TEXT_BUTTON_PADDING = 12.dp

/** Figma: 96 + 32 from the top, less the logo's own 24 + 36 above it. */
private val TITLE_TOP = 68.dp

/** `PubkyFont.title`: `text-7xl/bold` at the size's own line height. */
private val TitleStyle =
    TextStyle(fontFamily = InterTight, fontWeight = FontWeight.Bold, fontSize = 72.sp, lineHeight = 72.sp)

@Preview(widthDp = 375, heightDp = 812)
@Preview(widthDp = 320, heightDp = 480, fontScale = 2f)
@Composable
private fun SignedOutPreview() {
    PubkyTheme { SignInScreen(notice = null, isStarting = false, signIn = {}, newHere = {}, getWallet = {}, openLink = {}) }
}

@Preview(widthDp = 375, heightDp = 812)
@Composable
private fun MissingWalletPreview() {
    PubkyTheme {
        SignInScreen(
            notice = SignInNotice.WalletNotOpened(AuthSigner.RING, WalletOpenOutcome.NOT_INSTALLED),
            isStarting = false,
            signIn = {},
            newHere = {},
            getWallet = {},
            openLink = {},
        )
    }
}
