package app.pubky.support

import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import app.pubky.compose.VIEWER
import app.pubky.posttext.WebUrl
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** iOS's `ReportPostModelTests`, but for what `SupportFormTest` checks of the text and the name both forms share. */
@OptIn(ExperimentalCoroutinesApi::class)
class ReportModelTest {
    private class Rig(test: TestScope, savedName: String? = "Satoshi") {
        val sent = mutableListOf<Triple<ReportIssue, String, String>>()
        val opened = mutableListOf<String>()
        var answer: suspend () -> SupportOutcome = { SupportOutcome.Sent }
        var isClosed = false
        val model = ReportModel(
            form = { send -> SupportForm(SupportViewer(VIEWER, test.backgroundScope, { savedName }, { null }), test.backgroundScope, { true }, send) },
            send = { issue, reason, name ->
                sent += Triple(issue, reason, name)
                answer()
            },
            close = { isClosed = true },
        )

        fun goOn(issue: ReportIssue) {
            model.choose(issue)
            model.goOn(opened::add)
        }

        fun type(text: String) = model.form.text.field.setTextAndPlaceCursorAtEnd(text)
    }

    @Test
    fun theIssuesAreWebsInItsOrder() = assertEquals(
        listOf("personal-info", "hate-speech", "harassment", "child-abuse", "terrorism", "violence", "illegal-sales", "sexual-content", "copyright"),
        ReportIssue.entries.map { it.id },
    )

    @Test
    fun goingOnNeedsAnIssueAndThenAsksForTheReason() = runTest {
        val rig = Rig(this)
        rig.model.goOn(rig.opened::add)
        assertEquals(ReportModel.Step.ISSUE, rig.model.step)
        for (issue in ReportIssue.entries - ReportIssue.COPYRIGHT) {
            Rig(this).run {
                goOn(issue)
                assertEquals(ReportModel.Step.REASON, model.step)
                assertTrue(opened.isEmpty() && !isClosed)
            }
        }
    }

    @Test
    fun copyrightClosesTheFormOpensWebsOwnAndSendsNothing() = runTest {
        val rig = Rig(this)
        rig.type("Mine")
        rig.goOn(ReportIssue.COPYRIGHT)
        rig.model.submit()
        runCurrent()
        assertEquals(listOf("https://pubky.app/copyright"), rig.opened)
        assertEquals(rig.opened.single(), WebUrl.parse(rig.opened.single())?.address)
        assertTrue(rig.isClosed && rig.sent.isEmpty())
    }

    @Test
    fun theReportCarriesTheIssueTheTrimmedReasonAndTheNameOnce() = runTest {
        val gate = CompletableDeferred<SupportOutcome>()
        val rig = Rig(this).apply { answer = gate::await }
        rig.goOn(ReportIssue.HARASSMENT)
        rig.type("  ")
        rig.model.submit()
        rig.type("  Spam and threats \n")
        // Two taps in one frame, and one while it is on its way.
        rig.model.submit()
        rig.model.submit()
        runCurrent()
        rig.model.submit()
        rig.model.cancel()
        assertFalse("nothing closes it meanwhile", rig.isClosed)
        gate.complete(SupportOutcome.Sent)
        runCurrent()
        assertEquals(ReportModel.Step.SENT, rig.model.step)
        rig.model.submit()
        runCurrent()
        assertEquals(listOf(Triple(ReportIssue.HARASSMENT, "Spam and threats", "Satoshi")), rig.sent)
        rig.model.cancel()
        assertTrue(rig.isClosed)
    }

    @Test
    fun aRefusalKeepsTheReasonAndASecondTrySends() = runTest {
        val rig = Rig(this)
        val refusal = SupportOutcome.Refused("No.")
        rig.answer = { refusal }
        rig.goOn(ReportIssue.VIOLENCE)
        rig.type("Spam")
        rig.model.submit()
        runCurrent()
        assertSame(refusal, rig.model.form.failure)
        assertEquals("Spam", rig.model.form.text.field.text.toString())
        assertEquals(ReportModel.Step.REASON, rig.model.step)
        rig.answer = { SupportOutcome.Sent }
        rig.model.submit()
        runCurrent()
        assertNull(rig.model.form.failure)
        assertEquals(ReportModel.Step.SENT, rig.model.step)
        assertEquals(2, rig.sent.size)
    }

    @Test
    fun withoutANameNothingIsSent() = runTest {
        val rig = Rig(this, savedName = null)
        rig.goOn(ReportIssue.TERRORISM)
        rig.type("Spam")
        rig.model.submit()
        runCurrent()
        assertTrue(rig.model.form.failure is SupportOutcome.NoName)
        assertTrue(rig.sent.isEmpty())
        assertEquals(ReportModel.Step.REASON, rig.model.step)
    }

    @Test
    fun cancelThrowsTheReasonAwayWithoutAsking() = runTest {
        val rig = Rig(this)
        rig.goOn(ReportIssue.HATE_SPEECH)
        rig.type("Spam")
        rig.model.cancel()
        assertTrue(rig.isClosed && rig.sent.isEmpty())
    }
}
