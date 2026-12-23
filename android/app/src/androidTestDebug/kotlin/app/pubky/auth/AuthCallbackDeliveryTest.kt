package app.pubky.auth

import android.app.Activity
import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.MainActivity
import app.pubky.debug.DebugPubkyApplication
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/**
 * Callback links sent to the app as Pubky Ring sends them: an implicit `VIEW` with `FLAG_ACTIVITY_NEW_TASK`. The test runs
 * in the app's process, so a "cold start" here is the first activity, not a new process, and a return from process death
 * is a recreation from saved state.
 */
@RunWith(AndroidJUnit4::class)
class AuthCallbackDeliveryTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val application = instrumentation.targetContext.applicationContext as DebugPubkyApplication
    private val inbox get() = application.container.authCallbacks
    private val attempt = UUID.randomUUID()

    /** Every [MainActivity] this test saw, and which one is on screen. Touched on the main thread only. */
    private val activities = object : Application.ActivityLifecycleCallbacks {
        val created = mutableListOf<Activity>()
        val alive = mutableListOf<Activity>()
        var resumed: Activity? = null

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
            if (activity !is MainActivity) return
            created += activity
            alive += activity
        }

        override fun onActivityResumed(activity: Activity) {
            if (activity is MainActivity) resumed = activity
        }

        override fun onActivityPaused(activity: Activity) {
            if (resumed === activity) resumed = null
        }

        override fun onActivityDestroyed(activity: Activity) {
            alive -= activity
        }

        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    }

    @Before
    fun watchActivities() {
        // These launches have no extra, as Ring's have none: a real account remembered from other use of the device would be opened.
        onMain { application.dropRealAccount() }
        application.registerActivityLifecycleCallbacks(activities)
        // As the sign-in engine does, which runs only for an account: until it is told, the inbox delivers nothing.
        inbox.setPending(attempt)
        while (nextCallback(timeoutMillis = 100) != null) continue
    }

    @After
    fun finishActivities() {
        try {
            onMain { activities.alive.toList().forEach(Activity::finish) }
            waitUntil("the activities are gone") { activities.alive.isEmpty() }
        } finally {
            application.unregisterActivityLifecycleCallbacks(activities)
        }
    }

    @Test
    fun aCallbackReachesTheRunningActivityAndIsNotRepeatedWhenItIsRecreated() {
        val running = launch()

        send(AuthCallbackLinks.link(AuthCallbackKind.CANCEL, attempt))
        assertEquals(AuthCallback.Cancel(attempt), nextCallback())
        assertSame(running, resumedActivity())
        assertEquals(1, onMain { activities.created.size })

        recreate(running)
        assertNull(nextCallback(timeoutMillis = 500))
    }

    /** A sender may leave out `FLAG_ACTIVITY_NEW_TASK` and start the link from its own task, as an activity of ours would. */
    @Test
    fun aCallbackStartedFromAnActivityDoesNotStackASecondOne() {
        val running = launch()

        onMain { running.startActivity(view(AuthCallbackLinks.link(AuthCallbackKind.SUCCESS, attempt))) }
        assertEquals(AuthCallback.Success(attempt), nextCallback())
        assertSame(running, resumedActivity())
        assertEquals(1, onMain { activities.created.size })
    }

    @Test
    fun aCallbackThatStartsTheAppIsDeliveredOnceAcrossARecreation() {
        send(AuthCallbackLinks.link(AuthCallbackKind.ERROR, attempt) + "&errorCode=AUTH_FAILED&errorMessage=text")
        val started = resumedActivity()
        assertEquals(AuthCallback.Error(attempt, RingErrorCode.AUTH_FAILED), nextCallback())

        recreate(started)
        assertNull(nextCallback(timeoutMillis = 500))
    }

    @Test
    fun aMalformedCallbackIsDropped() {
        val running = launch()
        send("${AuthCallbackLinks.SCHEME}://${AuthCallbackLinks.HOST}/success?attempt=$attempt&pubky=someone")
        // The next good one is the first to arrive. Another kind, as a repeated success would be dropped by the inbox.
        send(AuthCallbackLinks.link(AuthCallbackKind.CANCEL, attempt))
        assertEquals(AuthCallback.Cancel(attempt), nextCallback())
        assertNull(nextCallback(timeoutMillis = 500))
        assertSame(running, resumedActivity())
    }

    /** The system sets the flag and the saved state itself, so these intents go to an inbox directly. */
    @Test
    fun aRelaunchFromRecentsOrWithSavedStateIsNotANewCallback() {
        val intent = view(AuthCallbackLinks.link(AuthCallbackKind.SUCCESS, attempt))
        val inbox = AuthCallbackInbox().apply { setPending(attempt) }
        inbox.onCreate(Intent(intent).addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY), savedInstanceState = null)
        inbox.onCreate(intent, savedInstanceState = Bundle())
        assertNull(nextCallback(inbox, timeoutMillis = 100))

        inbox.onCreate(intent, savedInstanceState = null)
        assertEquals(AuthCallback.Success(attempt), nextCallback(inbox))
    }

    /** Launches as the launcher does. */
    private fun launch(): Activity {
        application.startActivity(
            Intent.makeMainActivity(ComponentName(application, MainActivity::class.java))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        return resumedActivity()
    }

    private fun view(link: String) = Intent(Intent.ACTION_VIEW, Uri.parse(link))

    private fun send(link: String) = application.startActivity(view(link).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))

    private fun recreate(activity: Activity) {
        onMain { activity.recreate() }
        waitUntil("the activity is recreated") { activities.resumed.let { it != null && it !== activity } }
    }

    private fun resumedActivity(): Activity {
        // Taken by the read that finds it: by the next one, a link being delivered may have paused it.
        var activity: Activity? = null
        waitUntil("the activity is on screen") {
            activity = activities.resumed
            activity != null
        }
        return activity!!
    }

    private fun nextCallback(from: AuthCallbackInbox = inbox, timeoutMillis: Long = TIMEOUT_MILLIS): AuthCallback? =
        runBlocking { withTimeoutOrNull(timeoutMillis) { from.callbacks.first() } }

    private fun <T> onMain(block: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(block) }
        return result!!.getOrThrow()
    }

    private fun waitUntil(what: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + TIMEOUT_MILLIS
        while (!onMain(condition)) {
            assertTrue("timed out waiting until $what", SystemClock.uptimeMillis() < deadline)
            SystemClock.sleep(20)
        }
    }

    private companion object {
        const val TIMEOUT_MILLIS = 10_000L
    }
}
