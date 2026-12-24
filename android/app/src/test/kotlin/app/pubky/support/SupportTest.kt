package app.pubky.support

import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import app.pubky.compose.OwnPostsRig
import app.pubky.compose.VIEWER
import app.pubky.profile.SavedProfile
import app.pubky.rustadapter.ProfileValue
import app.pubky.signup.HomegateRequest
import app.pubky.signup.HomegateResponse
import app.pubky.signup.HomegateTransport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Which form is open, for whom, and what is left of it after the login. */
@OptIn(ExperimentalCoroutinesApi::class)
class SupportTest {
    @get:Rule
    val disk = TemporaryFolder()

    /** Answers once [gate] is completed. */
    private class Desk : HomegateTransport {
        val bodies = mutableListOf<String>()
        val gate = CompletableDeferred<HomegateResponse>()

        override suspend fun execute(request: HomegateRequest): HomegateResponse {
            bodies += checkNotNull(request.body).decodeToString()
            return gate.await()
        }
    }

    private suspend fun TestScope.login(desk: Desk, name: String): Pair<OwnPostsRig, Support> {
        val rig = OwnPostsRig(disk.newFolder(), StandardTestDispatcher(testScheduler))
        rig.posts.profile.record(ProfileValue(name = name, bio = null, image = null, links = null, status = null), SavedProfile.Picture.Unchanged)
        return rig to Support(SupportService(desk), rig.reader, rig.posts.profile, backgroundScope)
    }

    private fun FeedbackModel.write(text: String) = form.text.field.setTextAndPlaceCursorAtEnd(text)

    @Test
    fun eachFormIsANewOneAndASecondTapOpensNoOther() = runTest {
        val (_, support) = login(Desk(), "Satoshi")
        support.openFeedback()
        val first = checkNotNull(support.feedback)
        support.openFeedback()
        assertSame(first, support.feedback)
        first.write("Half a thought")
        first.discard()
        assertNull(support.feedback)
        support.openFeedback()
        assertNotSame(first, support.feedback)
        assertTrue(checkNotNull(support.feedback).form.text.field.text.isEmpty())
    }

    @Test
    fun aReportIsOfThePostItWasOpenedForAndGoesWithTheLogin() = runTest {
        val desk = Desk()
        val (_, support) = login(desk, "Satoshi")
        support.openReport("https://pubky.app/post/a/1")
        val report = checkNotNull(support.report)
        support.openReport("https://pubky.app/post/b/2")
        support.openFeedback()
        assertSame("one form at a time", report, support.report)
        assertNull(support.feedback)
        report.choose(ReportIssue.VIOLENCE)
        report.goOn {}
        report.form.text.field.setTextAndPlaceCursorAtEnd("Hello")
        report.submit()
        runCurrent()
        assertEquals(
            listOf("""{"pubky":"$VIEWER","postUrl":"https://pubky.app/post/a/1","issueType":"violence","reason":"Hello","name":"Satoshi"}"""),
            desk.bodies,
        )
        support.end()
        assertNull(support.report)
        support.openReport("https://pubky.app/post/a/1")
        assertNull("nor does it open again", support.report)
    }

    @Test
    fun aMessageOnItsWayWhenTheLoginEndsIsToldToNobody() = runTest {
        for (answer in listOf(HomegateResponse(200, byteArrayOf()), HomegateResponse(500, byteArrayOf()))) {
            val desk = Desk()
            val (rig, before) = login(desk, "Satoshi")
            before.openFeedback()
            checkNotNull(before.feedback).run {
                write("Hello")
                form.submit()
            }
            runCurrent()
            assertEquals("the name just saved, which Nexus does not know", listOf("""{"pubky":"$VIEWER","comment":"Hello","name":"Satoshi"}"""), desk.bodies)
            before.end()
            rig.reader.close()
            assertNull("the form goes with the login", before.feedback)

            val (_, next) = login(desk, "Hal")
            next.openFeedback()
            val form = checkNotNull(next.feedback).form
            desk.gate.complete(answer)
            runCurrent()
            assertTrue(!form.isSent && form.failure == null && !form.isSubmitting && !form.hasContent)
            assertEquals("Hal", form.viewer.name)
            before.openFeedback()
            assertNull("nor does it open again", before.feedback)
            assertEquals(1, desk.bodies.size)
        }
    }
}
