package app.pubky.signup

import android.content.Intent
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.MainActivity
import app.pubky.R
import app.pubky.account.AccountState
import app.pubky.auth.AuthSigner
import app.pubky.auth.WalletOpener
import app.pubky.debug.AccountScript
import app.pubky.debug.DebugPubkyApplication
import app.pubky.debug.ScriptedAccount
import app.pubky.debug.ScriptedHomegateTransport
import app.pubky.ui.TestTags
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.time.Duration.Companion.seconds

/**
 * Signing up through the app itself over a scripted account: the real steps, engine, records and Keystore, with made-up
 * answers in place of Homegate, the relay, the homeserver and the wallets. Nothing here can text anybody.
 */
@RunWith(AndroidJUnit4::class)
class SignupJourneyTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val application =
        InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as DebugPubkyApplication
    private var scenario: ActivityScenario<MainActivity>? = null
    private val account: ScriptedAccount get() = application.scriptedAccount!!

    @After
    fun leave() {
        scenario?.close()
        InstrumentationRegistry.getInstrumentation().runOnMainSync { application.dropScriptedAccount() }
    }

    @Test
    fun aNewUserSignsUpWithRingAfterOneWrongCode() {
        launch(AccountScript.SIGN_UP)
        reachTheCode()
        compose.onNodeWithTag(TestTags.SIGN_UP_RESEND).assertIsNotEnabled()
        type(TestTags.SIGN_UP_CODE, "000000")
        press(TestTags.SIGN_UP_VERIFY)
        waitFor(TestTags.SIGN_UP_MESSAGE)
        assertText(TestTags.SIGN_UP_MESSAGE, text(R.string.sign_up_invalid_code))
        enterTheRightCode()
        press(TestTags.JOIN_RING)
        // The account has no profile yet, and onboarding is not built.
        waitFor(TestTags.SCREEN_PROFILE_MISSING)
        compose.runOnIdle { assertEquals(ScriptedAccount.NEW_PUBKY, (account.engine.state.value as? AccountState.ProfileMissing)?.login?.owner) }
        assertCalls("info", "send_code", "validate_code", "validate_code")
        compose.runOnIdle { assertEquals(listOf(AuthSigner.RING.packages.first()), account.opened) }
    }

    @Test
    fun aNewUserSignsUpWithBitkitAndIsToldToComeBack() {
        launch(AccountScript.SIGN_UP)
        reachTheLastStep()
        compose.runOnIdle { account.pace = 1.seconds }
        press(TestTags.JOIN_BITKIT)
        waitFor(TestTags.SCREEN_WAITING)
        assertText(TestTags.STATUS_BODY, text(R.string.waiting_body_sign_up_bitkit, text(R.string.wallet_bitkit)))
        waitFor(TestTags.SCREEN_PROFILE_MISSING)
        compose.runOnIdle { assertEquals(listOf(AuthSigner.BITKIT.packages.first()), account.opened) }
    }

    /** It approves with the pubky it has, and makes none. The code counts as spent all the same. */
    @Test
    fun aBitkitThatAlreadyHasAPubkySignsInWithIt() {
        launch(AccountScript.SIGN_IN)
        reachTheLastStep()
        press(TestTags.JOIN_BITKIT)
        waitFor(TestTags.SCREEN_HOME)
        assertSignedInAs(ScriptedAccount.EXISTING_PUBKY)
        compose.runOnIdle { account.engine.signOut() }
        waitFor(TestTags.SCREEN_SIGN_IN)
        press(TestTags.SIGN_IN_NEW_HERE)
        waitFor(TestTags.SCREEN_SIGN_UP)
        assertAbsent(TestTags.SCREEN_JOIN)
    }

    @Test
    fun aCountryOrServiceThatSendsNoCodeSaysSo() {
        val reasons = mapOf(
            AccountScript.SIGN_UP_GEOBLOCKED to R.string.sign_up_geoblocked,
            AccountScript.SIGN_UP_UNAVAILABLE to R.string.sign_up_unavailable,
        )
        for ((script, reason) in reasons) {
            launch(script)
            press(TestTags.SIGN_IN_NEW_HERE)
            waitFor(TestTags.SIGN_UP_UNAVAILABLE)
            assertText(TestTags.SIGN_UP_UNAVAILABLE, text(reason))
            press(TestTags.SIGN_UP_BACK)
            waitFor(TestTags.SCREEN_SIGN_IN)
        }
    }

    @Test
    fun aRefusedNumberIsSaidAndSentAgainOnlyWhenAsked() {
        val messages = mapOf(
            AccountScript.SIGN_UP_NUMBER_REFUSED to R.string.sign_up_blocked,
            AccountScript.SIGN_UP_TOO_MANY to R.string.sign_up_rate_limited,
            AccountScript.SIGN_UP_SEND_FAILS to R.string.sign_up_send_failed,
            AccountScript.SIGN_UP_OFFLINE to R.string.sign_up_send_unreachable,
        )
        for ((script, message) in messages) {
            launch(script)
            reachThePhone()
            type(TestTags.SIGN_UP_PHONE, NUMBER)
            press(TestTags.SIGN_UP_SEND_CODE)
            waitFor(TestTags.SIGN_UP_MESSAGE)
            assertText(TestTags.SIGN_UP_MESSAGE, text(message))
            assertCalls("info", "send_code")
            press(TestTags.SIGN_UP_SEND_CODE)
            waitFor(TestTags.SCREEN_SIGN_UP_CODE)
            assertCalls("info", "send_code", "send_code")
        }
    }

    @Test
    fun aMissingWalletKeepsTheCodeAndOffersItsPlayPage() {
        launch(AccountScript.NO_WALLET)
        reachTheLastStep()
        press(TestTags.JOIN_BITKIT)
        waitFor(TestTags.SIGN_IN_NOTICE)
        waitFor(TestTags.SCREEN_JOIN)
        press(TestTags.SIGN_IN_GET_WALLET)
        press(TestTags.JOIN_GET_RING)
        compose.runOnIdle {
            assertEquals(listOf(AuthSigner.BITKIT, AuthSigner.RING).map(WalletOpener::playPageUrl), account.opened)
        }
    }

    @Test
    fun aBitkitThatCannotSignUpSuggestsRingWhichThenDoes() {
        launch(AccountScript.BITKIT_CANNOT_SIGN_IN)
        reachTheLastStep()
        press(TestTags.JOIN_BITKIT)
        waitFor(TestTags.SIGN_IN_NOTICE)
        assertText(TestTags.SIGN_IN_NOTICE_DETAIL, text(R.string.notice_bitkit_cannot_sign_up_detail))
        press(TestTags.JOIN_RING)
        waitFor(TestTags.SCREEN_HOME)
        assertSignedInAs(ScriptedAccount.NEW_PUBKY)
        assertCalls("info", "send_code", "validate_code")
    }

    /** Also while a request is under way, which is neither lost nor sent again. */
    @Test
    fun aRotationKeepsEveryStepAndSendsNothingAgain() {
        launch(AccountScript.WAITING)
        press(TestTags.SIGN_IN_NEW_HERE)
        waitFor(TestTags.SIGN_UP_RECEIVE_CODE)
        rotate()
        waitFor(TestTags.SCREEN_SIGN_UP)
        press(TestTags.SIGN_UP_RECEIVE_CODE)
        type(TestTags.SIGN_UP_PHONE, NUMBER)
        rotate()
        waitFor(TestTags.SIGN_UP_PHONE)
        assertText(TestTags.SIGN_UP_PHONE, NUMBER)

        compose.runOnIdle { account.pace = 2.seconds }
        press(TestTags.SIGN_UP_SEND_CODE)
        rotate()
        waitFor(TestTags.SCREEN_SIGN_UP_CODE)
        type(TestTags.SIGN_UP_CODE, ScriptedHomegateTransport.CODE)
        rotate()
        waitFor(TestTags.SIGN_UP_CODE)
        press(TestTags.SIGN_UP_VERIFY)
        rotate()
        waitFor(TestTags.SCREEN_JOIN)
        rotate()
        waitFor(TestTags.SCREEN_JOIN)
        press(TestTags.JOIN_RING)
        waitFor(TestTags.SCREEN_WAITING)
        rotate()
        waitFor(TestTags.SCREEN_WAITING)
        assertCalls("info", "send_code", "validate_code")
        compose.runOnIdle { account.approve() }
        waitFor(TestTags.SCREEN_HOME)
    }

    /** The number and the text message's code are nowhere on the device; the invite code is, until a session starts. */
    @Test
    fun aKilledProcessKeepsOnlyTheInviteCode() {
        launch(AccountScript.WAITING)
        press(TestTags.SIGN_IN_NEW_HERE)
        waitFor(TestTags.SIGN_UP_RECEIVE_CODE)
        dieAndReturn()
        waitFor(TestTags.SCREEN_SIGN_IN)
        reachThePhone()
        type(TestTags.SIGN_UP_PHONE, NUMBER)
        dieAndReturn()
        waitFor(TestTags.SCREEN_SIGN_IN)
        reachTheCode()
        dieAndReturn()
        waitFor(TestTags.SCREEN_SIGN_IN)
        reachTheLastStep()
        dieAndReturn()
        waitFor(TestTags.SCREEN_SIGN_IN)
        press(TestTags.SIGN_IN_NEW_HERE)
        waitFor(TestTags.SCREEN_JOIN)
        press(TestTags.JOIN_RING)
        waitFor(TestTags.SCREEN_WAITING)
        dieAndReturn()
        waitFor(TestTags.SCREEN_WAITING)

        // Given up, the code is offered again; approved, it is gone.
        press(TestTags.statusButton("CANCEL_SIGN_IN"))
        waitFor(TestTags.SCREEN_JOIN)
        press(TestTags.JOIN_RING)
        waitFor(TestTags.SCREEN_WAITING)
        compose.runOnIdle { account.approve() }
        waitFor(TestTags.SCREEN_HOME)
        compose.runOnIdle { account.engine.signOut() }
        waitFor(TestTags.SCREEN_SIGN_IN)
        press(TestTags.SIGN_IN_NEW_HERE)
        waitFor(TestTags.SCREEN_SIGN_UP)
    }

    private fun reachThePhone() {
        press(TestTags.SIGN_IN_NEW_HERE)
        press(TestTags.SIGN_UP_RECEIVE_CODE)
        waitFor(TestTags.SCREEN_SIGN_UP_PHONE)
    }

    private fun reachTheCode() {
        reachThePhone()
        type(TestTags.SIGN_UP_PHONE, NUMBER)
        press(TestTags.SIGN_UP_SEND_CODE)
        waitFor(TestTags.SCREEN_SIGN_UP_CODE)
    }

    private fun enterTheRightCode() {
        type(TestTags.SIGN_UP_CODE, ScriptedHomegateTransport.CODE)
        press(TestTags.SIGN_UP_VERIFY)
        waitFor(TestTags.SCREEN_JOIN)
    }

    private fun reachTheLastStep() {
        reachTheCode()
        enterTheRightCode()
    }

    private fun launch(script: AccountScript) {
        scenario?.close()
        scenario = ActivityScenario.launch(Intent(application, MainActivity::class.java).putExtra(AccountScript.EXTRA, script.value))
        waitFor(TestTags.SCREEN_SIGN_IN)
    }

    private fun rotate() {
        scenario!!.recreate()
    }

    /** The account built anew over what the last one saved, under an activity restored from its saved state. */
    private fun dieAndReturn() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync { application.dropScriptedAccount() }
        scenario!!.recreate()
    }

    private fun assertSignedInAs(pubky: String) =
        compose.runOnIdle { assertEquals(pubky, (account.engine.state.value as AccountState.SignedIn).login.owner) }

    private fun assertAbsent(tag: String) = compose.onNodeWithTag(tag).assertDoesNotExist()

    private fun assertCalls(vararg routes: String) = compose.runOnIdle { assertEquals(routes.toList(), account.homegate.calls) }

    private fun text(id: Int, vararg arguments: Any): String = application.getString(id, *arguments)

    private fun waitFor(tag: String) =
        compose.waitUntil(TIMEOUT) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty() }

    private fun assertText(tag: String, text: String) {
        compose.onNodeWithTag(tag).assertTextEquals(text)
    }

    private fun type(tag: String, text: String) {
        waitFor(tag)
        compose.onNodeWithTag(tag).performTextReplacement(text)
    }

    private fun press(tag: String) {
        waitFor(tag)
        compose.onNodeWithTag(tag).performScrollTo().performClick()
    }

    private companion object {
        const val TIMEOUT = 20_000L

        /** In the North American 555-01xx range, which is nobody's. */
        const val NUMBER = "+12015550123"
    }
}
