package app.pubky.account

import android.content.Intent
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.MainActivity
import app.pubky.R
import app.pubky.auth.AuthSigner
import app.pubky.auth.WalletOpener
import app.pubky.debug.AccountScript
import app.pubky.debug.DebugPubkyApplication
import app.pubky.debug.ScriptedAccount
import app.pubky.ui.TestTags
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.time.Duration.Companion.seconds

/**
 * Sign-in, restore and sign-out through the app itself, opened with the launch extra that shows a scripted account: the real
 * engine, records, Keystore and screens, with made-up answers in place of the relay, the homeserver and the wallets.
 * Debug-only (`src/androidTestDebug/`): no other build has the scripts.
 */
@RunWith(AndroidJUnit4::class)
class AccountJourneyTest {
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
    fun aSignInWaitsForItsWalletThenShowsTheAppUntilTheUserSignsOut() {
        launch(AccountScript.WAITING)
        waitFor(TestTags.SCREEN_SIGN_IN)
        press(TestTags.SIGN_IN_RING)
        waitFor(TestTags.SCREEN_WAITING)
        compose.waitUntil(TIMEOUT) { account.opened.isNotEmpty() }
        assertEquals(listOf(AuthSigner.RING.packages.first()), account.opened)

        // An activity built anew, as by a rotation, neither ends the sign-in nor counts as a return from the wallet.
        val waiting = account
        scenario!!.recreate()
        waitFor(TestTags.SCREEN_WAITING)
        assertSame(waiting, account)
        assertText(TestTags.STATUS_TITLE, text(R.string.waiting_title, text(R.string.wallet_ring)))

        // Back from Ring by hand, before its approval is in.
        scenario!!.moveToState(Lifecycle.State.CREATED)
        scenario!!.moveToState(Lifecycle.State.RESUMED)
        waitForText(TestTags.STATUS_TITLE, text(R.string.finishing_title))

        // Slow enough to be seen restoring.
        compose.runOnIdle {
            account.pace = 2.seconds
            account.approve()
        }
        waitFor(TestTags.SCREEN_RESTORING)
        waitFor(TestTags.SCREEN_HOME)
        assertEquals("an account cannot write yet", 0, compose.onAllNodesWithTag(TestTags.HOME_COMPOSE).fetchSemanticsNodes().size)
        compose.runOnIdle { account.engine.signOut() }
        waitFor(TestTags.SCREEN_SIGN_IN)
        assertEquals(0, compose.onAllNodesWithTag(TestTags.SIGN_IN_NOTICE).fetchSemanticsNodes().size)
    }

    @Test
    fun aMissingWalletIsSaidAndItsPlayPageOffered() {
        launch(AccountScript.NO_WALLET)
        waitFor(TestTags.SCREEN_SIGN_IN)
        press(TestTags.SIGN_IN_BITKIT)
        waitFor(TestTags.SIGN_IN_NOTICE)
        assertText(TestTags.SIGN_IN_NOTICE_TITLE, text(R.string.notice_bitkit_unavailable_title))
        press(TestTags.SIGN_IN_GET_WALLET)
        compose.runOnIdle { assertEquals(listOf(WalletOpener.playPageUrl(AuthSigner.BITKIT)), account.opened) }
    }

    @Test
    fun aFailedRestoreWorksWhenRetried() {
        launch(AccountScript.OFFLINE)
        waitFor(TestTags.SCREEN_RESTORE_FAILED)
        assertText(TestTags.STATUS_BODY, text(R.string.restore_failed_unreachable))
        press(TestTags.statusButton(StatusAction.RETRY.name))
        waitFor(TestTags.SCREEN_HOME)
    }

    @Test
    fun aMissingProfileIsFoundWhenCheckedAgain() {
        launch(AccountScript.NO_PROFILE)
        waitFor(TestTags.SCREEN_ONBOARDING_PROFILE)
        // Another client creates it.
        runBlocking { account.homeserver.write("pubky://${ScriptedAccount.NEW_PUBKY}/pub/social/v1/profile.json", "{}") }
        compose.runOnIdle { account.engine.retryRestore() }
        waitFor(TestTags.SCREEN_HOME)
    }

    @Test
    fun aPlainLaunchShowsTheFeedAndNoAccount() {
        // One remembered from other use of the device would be shown.
        InstrumentationRegistry.getInstrumentation().runOnMainSync { application.dropRealAccount() }
        scenario = ActivityScenario.launch(MainActivity::class.java)
        waitFor(TestTags.SCREEN_HOME)
        assertEquals(null, application.scriptedAccount)
    }

    /** Any app can start the activity with any extra. */
    @Test
    fun aScriptThatDoesNotExistShowsTheFeed() {
        launch("other")
        waitFor(TestTags.SCREEN_HOME)
        assertEquals(null, application.scriptedAccount)
    }

    private fun launch(script: AccountScript) = launch(script.value)

    private fun launch(script: String) {
        val intent = Intent(application, MainActivity::class.java).putExtra(AccountScript.EXTRA, script)
        scenario = ActivityScenario.launch(intent)
    }

    private fun text(id: Int, vararg arguments: Any): String = application.getString(id, *arguments)

    private fun waitFor(tag: String) =
        compose.waitUntil(TIMEOUT) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty() }

    private fun waitForText(tag: String, text: String) = compose.waitUntil(TIMEOUT) {
        runCatching { assertText(tag, text) }.isSuccess
    }

    private fun assertText(tag: String, text: String) {
        compose.onNodeWithTag(tag).assertTextEquals(text)
    }

    private fun press(tag: String) {
        compose.onNodeWithTag(tag).performScrollTo().performClick()
    }

    private companion object {
        const val TIMEOUT = 20_000L
    }
}
