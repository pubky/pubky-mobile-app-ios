package app.pubky.testnet

import android.app.Activity
import android.content.Intent
import android.net.Uri
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.MainActivity
import app.pubky.PubkyApplication
import app.pubky.account.AccountGraph
import app.pubky.account.AccountState
import app.pubky.account.SignInNotice
import app.pubky.auth.AuthCallbackKind
import app.pubky.auth.AuthCallbackLinks
import app.pubky.ui.TestTags
import kotlinx.coroutines.CoroutineScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/** [PubkyApplication] as release has it, which overrides none of it; this only notes each account it starts. */
class CountingApplication : PubkyApplication() {
    val started = mutableListOf<AccountGraph>()

    override fun startRealAccount(scope: CoroutineScope): AccountGraph = super.startRealAccount(scope).also { started += it }
}

/**
 * The release build's own application, which the debug build's replaces. It runs as a step of `scripts/ci-android-emulator.sh testnet`, for
 * what that gives: a process with this application ([ReleaseApplicationRunner]), nothing saved and a device without a network. Under
 * the other runners it is skipped.
 */
@RunWith(AndroidJUnit4::class)
class PubkyApplicationTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Before
    fun onlyWithTheReleaseApplication() = assumeTrue("needs its own runner", instrumentation is ReleaseApplicationRunner)

    @Test
    fun theAccountOutlivesItsActivity() {
        val application = instrumentation.targetContext.applicationContext as CountingApplication
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitFor(TestTags.SCREEN_SIGN_IN)
            val account = application.started.single()
            // Something only this account's engine knows: that a callback came for no sign-in.
            val callback = AuthCallbackLinks.link(AuthCallbackKind.SUCCESS, UUID.randomUUID())
            var first: Activity? = null
            scenario.onActivity {
                first = it
                application.container.authCallbacks.onNewIntent(Intent(Intent.ACTION_VIEW, Uri.parse(callback)))
            }
            waitFor(TestTags.SIGN_IN_NOTICE)

            scenario.recreate()
            waitFor(TestTags.SIGN_IN_NOTICE)
            scenario.onActivity { assertNotSame("another activity", first, it) }
            assertSame("the one account", account, application.started.single())
            assertEquals(AccountState.SignedOut(SignInNotice.StaleCallback), account.engine.state.value)
        }
    }

    private fun waitFor(tag: String) =
        compose.waitUntil(20_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty() }
}
