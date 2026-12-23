package app.pubky.signup

import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.then
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.pubky.R
import app.pubky.account.FooterLink
import app.pubky.account.SignInNotice
import app.pubky.auth.AuthSigner
import app.pubky.auth.WalletOpenOutcome
import app.pubky.ui.TestTags
import app.pubky.ui.theme.PubkyTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The sign-up's steps alone, over each state they can be given. */
@RunWith(AndroidJUnit4::class)
class SignupScreenTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private var state by mutableStateOf(SignupState(SignupStep.SELECTION))
    private var notice by mutableStateOf<SignInNotice?>(null)
    private var isStarting by mutableStateOf(false)
    private val done = mutableListOf<String>()
    private val actions = RecordingSignup(done)

    private fun show(override: DeviceConfigurationOverride? = null) = compose.setContent {
        val screen = @Composable {
            PubkyTheme { SignupScreen(state, actions, notice, isStarting, getWallet = { done += "get $it" }, openLink = { done += it }) }
        }
        if (override == null) screen() else DeviceConfigurationOverride(override, screen)
    }

    private fun go(to: SignupState) {
        compose.runOnIdle { state = to }
        compose.waitForIdle()
    }

    private fun text(id: Int, vararg arguments: Any): String = compose.activity.getString(id, *arguments)

    private fun press(tag: String) {
        compose.onNodeWithTag(tag).performScrollTo().performClick()
        compose.waitForIdle()
    }

    private fun assertAbsent(vararg tags: String) = tags.forEach { compose.onNodeWithTag(it).assertDoesNotExist() }

    @Test
    fun aCodeCanBeAskedForOnlyWhereOneCanBeSent() {
        show()
        compose.onNodeWithTag(TestTags.SIGN_UP_CHECKING).assertIsDisplayed()
        assertAbsent(TestTags.SIGN_UP_RECEIVE_CODE, TestTags.SIGN_UP_UNAVAILABLE)

        val refusals = mapOf(
            SmsAvailability.GEOBLOCKED to R.string.sign_up_geoblocked,
            SmsAvailability.UNAVAILABLE to R.string.sign_up_unavailable,
        )
        for ((availability, reason) in refusals) {
            go(SignupState(SignupStep.SELECTION, availability))
            compose.onNodeWithTag(TestTags.SIGN_UP_UNAVAILABLE).assertTextEquals(text(reason))
            compose.onNodeWithTag(TestTags.SIGN_UP_RECEIVE_CODE).assertIsNotEnabled()
        }

        go(SignupState(SignupStep.SELECTION, SmsAvailability.AVAILABLE))
        assertAbsent(TestTags.SIGN_UP_CHECKING, TestTags.SIGN_UP_UNAVAILABLE)
        press(TestTags.SIGN_UP_RECEIVE_CODE)
        press(TestTags.SIGN_UP_BACK)
        assertEquals(listOf("receive", "leave"), done)
    }

    @Test
    fun theLegalTextsOpenTheirPages() {
        show()
        go(SignupState(SignupStep.SELECTION, SmsAvailability.AVAILABLE))
        followLinks(TestTags.SIGN_UP_LEGAL_TERMS)
        followLinks(TestTags.SIGN_UP_LEGAL_POWERED_BY)
        go(SignupState(SignupStep.JOIN))
        followLinks(TestTags.JOIN_KEYCHAINS)
        val pages = listOf(FooterLink.TERMS.url, FooterLink.PRIVACY.url, FooterLink.PUBKY_CORE.url, "https://pubkyring.app/", FooterLink.PUBKY_CORE.url)
        assertEquals(pages, done)
    }

    private fun followLinks(tag: String) {
        val copy = compose.onNodeWithTag(tag).performScrollTo().fetchSemanticsNode().config[SemanticsProperties.Text].single()
        for (range in copy.getLinkAnnotations(0, copy.length)) {
            val link = range.item as LinkAnnotation.Clickable
            compose.runOnUiThread { link.linkInteractionListener?.onClick(link) }
        }
        compose.waitForIdle()
    }

    @Test
    fun theNumberIsTypedCheckedAndSent() {
        show()
        go(SignupState(SignupStep.PHONE))
        compose.onNodeWithTag(TestTags.SIGN_UP_PHONE).assertIsFocused().performTextInput("+1201")
        assertAbsent(TestTags.SIGN_UP_PHONE_VALID, TestTags.SIGN_UP_MESSAGE)
        go(state.copy(phoneInput = NUMBER, isPhoneValid = true))
        compose.onNodeWithTag(TestTags.SIGN_UP_PHONE_VALID, useUnmergedTree = true).assertExists()
        press(TestTags.SIGN_UP_SEND_CODE)
        press(TestTags.SIGN_UP_BACK)
        assertEquals(listOf("phone +1201", "send", "back"), done)

        go(state.copy(isSending = true))
        for (tag in listOf(TestTags.SIGN_UP_SEND_CODE, TestTags.SIGN_UP_BACK)) compose.onNodeWithTag(tag).assertIsNotEnabled()
    }

    /** As when a rotation comes right after the last key: the field is gone before its change was told. */
    @Test
    fun whatWasTypedLastIsToldEvenIfTheFieldGoesAwayAtOnce() {
        show()
        go(SignupState(SignupStep.PHONE))
        compose.onNodeWithTag(TestTags.SIGN_UP_PHONE).assertIsFocused()
        compose.mainClock.autoAdvance = false
        compose.onNodeWithTag(TestTags.SIGN_UP_PHONE).performTextInput("+1201")
        compose.runOnUiThread { state = SignupState(SignupStep.SELECTION) }
        compose.mainClock.autoAdvance = true
        compose.runOnIdle { assertEquals(listOf("phone +1201"), done) }
    }

    @Test
    fun everyMessageIsSaidUnderTheFieldAndToAListener() {
        show()
        for (message in SignupMessage.entries) {
            val isCheck = message == SignupMessage.INVALID_CODE || message == SignupMessage.VERIFY_FAILED
            go(SignupState(if (isCheck) SignupStep.CODE else SignupStep.PHONE, message = message))
            compose.onNodeWithTag(TestTags.SIGN_UP_MESSAGE).assertTextEquals(text(message.text))
            compose.onNodeWithTag(if (isCheck) TestTags.SIGN_UP_CODE else TestTags.SIGN_UP_PHONE)
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.Error, text(message.text)))
        }
    }

    @Test
    fun theCodeCanBeTypedPastedOrFilledInByTheSystem() {
        show()
        go(SignupState(SignupStep.CODE, phoneNumber = NUMBER, resendSeconds = 42))
        compose.onNodeWithTag(TestTags.SIGN_UP_SUBTITLE).assertTextEquals(text(R.string.sign_up_code_subtitle, NUMBER))
        val field = compose.onNodeWithTag(TestTags.SIGN_UP_CODE).assertIsFocused()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.ContentType, ContentType.SmsOtpCode))
        field.performTextInput("12")
        field.performTextReplacement("123-456 7")
        compose.runOnIdle { assertEquals(listOf("code 12", "code 123456"), done) }

        compose.onNodeWithTag(TestTags.SIGN_UP_RESEND).assertIsNotEnabled().assertTextEquals(text(R.string.sign_up_resend_in, 42))
        compose.onNodeWithTag(TestTags.SIGN_UP_VERIFY).assertIsNotEnabled()
        go(state.copy(code = "123456", resendSeconds = 0))
        compose.onNodeWithTag(TestTags.SIGN_UP_RESEND).assertIsEnabled().assertTextEquals(text(R.string.sign_up_resend))
        done.clear()
        press(TestTags.SIGN_UP_VERIFY)
        press(TestTags.SIGN_UP_RESEND)
        assertEquals(listOf("verify", "resend"), done)
        go(state.copy(isVerifying = true))
        for (tag in listOf(TestTags.SIGN_UP_VERIFY, TestTags.SIGN_UP_RESEND)) compose.onNodeWithTag(tag).assertIsNotEnabled()
    }

    @Test
    fun theLastStepOffersBothWalletsAndSaysWhatWentWrong() {
        show()
        go(SignupState(SignupStep.JOIN))
        assertAbsent(TestTags.SIGN_IN_NOTICE)
        // Said before Bitkit covers the app.
        compose.onNodeWithTag(TestTags.JOIN_BITKIT_RETURN).performScrollTo().assertIsDisplayed()
            .assertTextEquals(text(R.string.waiting_body_sign_up_bitkit, text(R.string.wallet_bitkit)))
        listOf(TestTags.JOIN_GET_RING, TestTags.JOIN_RING, TestTags.JOIN_BITKIT, TestTags.JOIN_BACK).forEach(::press)
        assertEquals(listOf("get RING", "continue RING", "continue BITKIT", "start over"), done)

        compose.runOnIdle { isStarting = true }
        for (tag in listOf(TestTags.JOIN_RING, TestTags.JOIN_BITKIT, TestTags.JOIN_BACK)) compose.onNodeWithTag(tag).assertIsNotEnabled()

        compose.runOnIdle {
            isStarting = false
            notice = SignInNotice.WalletNotOpened(AuthSigner.BITKIT, WalletOpenOutcome.CANNOT_SIGN_IN)
        }
        compose.onNodeWithTag(TestTags.SIGN_IN_NOTICE_DETAIL).assertTextEquals(text(R.string.notice_bitkit_cannot_sign_up_detail))
        // "No changes were made" would be wrong once a wallet has made the pubky.
        compose.runOnIdle { notice = SignInNotice.Cancelled }
        assertAbsent(TestTags.SIGN_IN_NOTICE)
    }

    @Test
    fun systemBackGoesBackWhereTheStepDoesAndElseLeavesTheApp() {
        show()
        val dispatcher = compose.activity.onBackPressedDispatcher
        for (step in listOf(SignupStep.SELECTION, SignupStep.PHONE)) {
            go(SignupState(step, SmsAvailability.AVAILABLE))
            compose.runOnUiThread { dispatcher.onBackPressed() }
        }
        assertEquals(listOf("leave", "back"), done)
        for (step in listOf(SignupStep.CODE, SignupStep.JOIN)) {
            go(SignupState(step))
            compose.runOnIdle { assertFalse("$step", dispatcher.hasEnabledCallbacks()) }
        }
    }

    /** The narrowest screen at twice the text size: everything is reached by scrolling, and no text is cut off. */
    @Test
    fun everyStepFitsANarrowScreenAtTwiceTheTextSize() {
        show(DeviceConfigurationOverride.ForcedSize(DpSize(320.dp, 568.dp)) then DeviceConfigurationOverride.FontScale(2f))
        val steps = mapOf(
            SignupState(SignupStep.SELECTION, SmsAvailability.AVAILABLE) to listOf(TestTags.SIGN_UP_RECEIVE_CODE, TestTags.SIGN_UP_BACK),
            SignupState(SignupStep.SELECTION, SmsAvailability.GEOBLOCKED) to listOf(TestTags.SIGN_UP_UNAVAILABLE, TestTags.SIGN_UP_BACK),
            SignupState(SignupStep.PHONE, phoneInput = NUMBER, isPhoneValid = true, message = SignupMessage.INVALID_PHONE) to
                listOf(TestTags.SIGN_UP_PHONE, TestTags.SIGN_UP_MESSAGE, TestTags.SIGN_UP_SEND_CODE, TestTags.SIGN_UP_BACK),
            SignupState(SignupStep.CODE, phoneNumber = NUMBER, code = "123456", message = SignupMessage.INVALID_CODE, resendSeconds = 42) to
                listOf(TestTags.SIGN_UP_CODE, TestTags.SIGN_UP_MESSAGE, TestTags.SIGN_UP_VERIFY, TestTags.SIGN_UP_RESEND),
            SignupState(SignupStep.JOIN) to listOf(TestTags.JOIN_GET_RING, TestTags.JOIN_RING, TestTags.JOIN_BITKIT_RETURN, TestTags.JOIN_BITKIT, TestTags.JOIN_BACK),
        )
        for ((at, controls) in steps) {
            go(at)
            for (tag in listOf(TestTags.SIGN_UP_TITLE, TestTags.SIGN_UP_SUBTITLE)) {
                compose.onNodeWithTag(tag).performScrollTo().assertIsDisplayed()
                assertNotCutOff(tag)
            }
            if (at.step == SignupStep.JOIN) assertNotCutOff(TestTags.JOIN_BITKIT_RETURN)
            for (tag in controls) {
                val bounds = compose.onNodeWithTag(tag).performScrollTo().assertIsDisplayed().getUnclippedBoundsInRoot()
                val text = compose.onNodeWithTag(TestTags.SIGN_UP_TITLE).getUnclippedBoundsInRoot()
                assertTrue("${at.step} $tag is $bounds", bounds.left >= text.left && (bounds.right - text.left).value <= WIDTH)
            }
        }
    }

    private fun assertNotCutOff(tag: String) {
        val layouts = mutableListOf<TextLayoutResult>()
        val node = compose.onNodeWithTag(tag).fetchSemanticsNode()
        compose.runOnUiThread { node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts) }
        val layout = layouts.single()
        assertFalse("$tag overflows", layout.hasVisualOverflow)
        assertTrue("$tag is ${node.size.height} px high", node.size.height >= layout.multiParagraph.height)
    }

    private companion object {
        /** Of 320 dp, less the margins, give or take a pixel. */
        const val WIDTH = 288.5f

        /** In the North American 555-01xx range, which is nobody's. */
        const val NUMBER = "+12015550123"
    }
}
