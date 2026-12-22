package app.pubky.account

import android.content.Intent
import android.net.Uri
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.MainActivity
import app.pubky.R
import app.pubky.auth.AuthCallbackKind
import app.pubky.auth.AuthCallbackLinks
import app.pubky.debug.AccountScript
import app.pubky.debug.DebugPubkyApplication
import app.pubky.session.EncryptedPendingFlowStore
import app.pubky.session.EncryptedSessionStore
import app.pubky.session.SessionRead
import app.pubky.session.StoredSession
import app.pubky.ui.TestTags
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/**
 * The real account as the debug build opens it: the real graph, on the device, up to the sign-in screen. Nothing is saved
 * when it starts and no wallet button is pressed, which are its only reasons to make a request.
 */
@RunWith(AndroidJUnit4::class)
class RealAccountTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val application = instrumentation.targetContext.applicationContext as DebugPubkyApplication
    private val sessions = EncryptedSessionStore(application)
    private var scenario: ActivityScenario<MainActivity>? = null

    @Before
    fun startWithNothingSaved() = clear()

    @After
    fun leave() {
        scenario?.close()
        clear()
    }

    private fun clear() {
        instrumentation.runOnMainSync {
            application.dropScriptedAccount()
            application.dropRealAccount()
        }
        runBlocking {
            sessions.delete()
            EncryptedPendingFlowStore(application).delete()
        }
    }

    @Test
    fun theRealAccountStartsSignedOutAndIsRememberedUntilTheFeedIsAskedFor() {
        launch("real")
        waitFor(TestTags.SCREEN_SIGN_IN)
        assertEquals(AccountState.SignedOut(), application.realAccount!!.engine.state.value)
        assertNull(application.scriptedAccount)

        launch(null)
        waitFor(TestTags.SCREEN_SIGN_IN)
        launch("feed")
        waitFor(TestTags.SCREEN_HOME)
        launch(null)
        waitFor(TestTags.SCREEN_HOME)
    }

    /** As after a process death: the real account was in use, its engine is gone, and Ring's intent has no extra. */
    @Test
    fun aCallbackWithoutTheExtraReachesTheRealEngine() {
        launch("real")
        waitFor(TestTags.SCREEN_SIGN_IN)
        scenario!!.close()
        instrumentation.runOnMainSync { application.dropRealAccount(forgets = false) }

        scenario = ActivityScenario.launch(callback().setClass(application, MainActivity::class.java))
        waitFor(TestTags.SCREEN_SIGN_IN)
        assertNotNull(application.realAccount)
        // The inbox is the process's, so here the engine before may have had it drop the first one. The next one reaches the
        // new engine, which alone can say that nothing waited for it.
        application.startActivity(callback().addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        waitFor(TestTags.SIGN_IN_NOTICE)
        compose.onNodeWithTag(TestTags.SIGN_IN_NOTICE_TITLE).assertTextEquals(application.getString(R.string.notice_expired_title))
    }

    @Test
    fun aScriptLeavesTheRealSessionAlone() {
        val real = StoredSession("synthetic-pubky", "synthetic-secret")
        runBlocking { sessions.write(real) }
        launch(AccountScript.SIGNED_IN.value)
        waitFor(TestTags.SCREEN_HOME)
        compose.runOnIdle { application.scriptedAccount!!.engine.signOut() }
        waitFor(TestTags.SCREEN_SIGN_IN)
        assertNotNull(application.scriptedAccount)
        assertNull("no real engine, which would restore it", application.realAccount)
        assertEquals(SessionRead.Supported(real), runBlocking { sessions.read() })
    }

    private fun launch(account: String?) {
        scenario?.close()
        val intent = Intent(application, MainActivity::class.java)
        if (account != null) intent.putExtra(AccountScript.EXTRA, account)
        scenario = ActivityScenario.launch(intent)
    }

    /** What Ring opens. */
    private fun callback(): Intent =
        Intent(Intent.ACTION_VIEW, Uri.parse(AuthCallbackLinks.link(AuthCallbackKind.SUCCESS, UUID.randomUUID())))

    private fun waitFor(tag: String) =
        compose.waitUntil(TIMEOUT) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty() }

    private companion object {
        const val TIMEOUT = 20_000L
    }
}
