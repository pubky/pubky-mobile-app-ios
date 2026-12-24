package app.pubky.support

import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import app.pubky.compose.VIEWER
import app.pubky.nexus.Fixtures
import app.pubky.nexus.NexusClient
import app.pubky.nexus.NexusUser
import app.pubky.nexus.NexusUserDetails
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

/** iOS's `FeedbackModelTests` and the text rules of its `SupportRulesTests`. */
@OptIn(ExperimentalCoroutinesApi::class)
class SupportFormTest {
    private class Rig(test: TestScope, savedName: String? = "Satoshi", load: suspend () -> NexusUserDetails? = { null }) {
        val sent = mutableListOf<Pair<String, String>>()
        var answer: suspend () -> SupportOutcome = { SupportOutcome.Sent }
        var isOpen = true
        var isClosed = false
        val form = SupportForm(SupportViewer(VIEWER, test.backgroundScope, { savedName }, load), test.backgroundScope, { isOpen }) { text, name ->
            sent += text to name
            answer()
        }
        val feedback = FeedbackModel(form) { isClosed = true }
        val text get() = form.text.field.text.toString()

        fun type(text: String) {
            form.text.field.setTextAndPlaceCursorAtEnd(text)
            form.text.changed()
        }

        fun insert(at: Int, text: String) {
            form.text.field.edit { replace(at, at, text) }
            form.text.changed()
        }
    }

    private fun named(name: String): NexusUserDetails =
        NexusClient.json.decodeFromString(NexusUser.serializer(), Fixtures.userJson(VIEWER, name)).details

    @Test
    fun theMessageCarriesTheTrimmedTextAndTheName() = runTest {
        val rig = Rig(this)
        rig.type("  Love the app \n\u200B")
        rig.form.submit()
        runCurrent()
        assertEquals(listOf("Love the app" to "Satoshi"), rig.sent)
        assertTrue(rig.form.isSent)
        assertNull(rig.form.failure)
    }

    @Test
    fun blankTextSendsNothing() = runTest {
        val rig = Rig(this)
        for (blank in listOf("", "  \n ")) {
            rig.type(blank)
            assertFalse(rig.form.hasContent || rig.form.canSubmit)
            rig.form.submit()
            runCurrent()
        }
        assertTrue(rig.sent.isEmpty())
        assertFalse(rig.form.isSent)
    }

    @Test
    fun aSecondTapWhileSendingOrAfterItSendsNothing() = runTest {
        val gate = CompletableDeferred<SupportOutcome>()
        val rig = Rig(this).apply { answer = gate::await }
        rig.type("Hello")
        // Both before anything else can run, as two taps in one frame are.
        rig.form.submit()
        rig.form.submit()
        runCurrent()
        assertTrue(rig.form.isSubmitting)
        assertFalse(rig.form.canSubmit)
        rig.form.submit()
        runCurrent()
        assertEquals(1, rig.sent.size)

        gate.complete(SupportOutcome.Sent)
        runCurrent()
        assertTrue(rig.form.isSent)
        rig.form.submit()
        runCurrent()
        assertEquals(1, rig.sent.size)
    }

    @Test
    fun aFailureKeepsTheTextAndASecondTrySends() = runTest {
        val rig = Rig(this)
        val refusals = listOf(SupportOutcome.Refused("No."), SupportOutcome.NoAnswer())
        rig.type("Hello")
        for (refusal in refusals) {
            rig.answer = { refusal }
            rig.form.submit()
            runCurrent()
            assertSame(refusal, rig.form.failure)
            assertEquals("Hello", rig.text)
            assertFalse(rig.form.isSent || rig.form.isSubmitting)
        }
        rig.answer = { SupportOutcome.Sent }
        rig.form.submit()
        assertNull("the last failure goes with the next try", rig.form.failure)
        runCurrent()
        assertTrue(rig.form.isSent)
        assertEquals(3, rig.sent.size)
    }

    @Test
    fun withoutANameNothingIsSentUntilOneIsFound() = runTest {
        var found: NexusUserDetails? = null
        val rig = Rig(this, savedName = "  ") { found }
        rig.type("Hello")
        for (none in listOf(null, named("  "))) {
            found = none
            rig.form.submit()
            runCurrent()
            assertTrue(rig.form.failure is SupportOutcome.NoName)
        }
        assertTrue(rig.sent.isEmpty())

        found = named("Satoshi")
        rig.form.submit()
        runCurrent()
        assertEquals(listOf("Hello" to "Satoshi"), rig.sent)
        assertTrue(rig.form.isSent)
    }

    @Test
    fun anUnknownNameIsAskedForOnceAlsoByATapBeforeTheAnswer() = runTest {
        val gate = CompletableDeferred<NexusUserDetails?>()
        var asked = 0
        val rig = Rig(this, savedName = null) { asked++; gate.await() }
        runCurrent()
        rig.type("Hello")
        rig.form.submit()
        runCurrent()
        assertTrue(rig.form.isSubmitting && rig.sent.isEmpty())
        gate.complete(named("Satoshi"))
        runCurrent()
        assertEquals("the form shows it", "Satoshi", rig.form.viewer.name)
        assertEquals("Satoshi", rig.sent.single().second)
        assertEquals(1, asked)
    }

    @Test
    fun aLoginThatEndsWhileTheNameIsLookedUpSendsNothing() = runTest {
        val gate = CompletableDeferred<NexusUserDetails?>()
        val rig = Rig(this, savedName = null) { gate.await() }
        rig.type("Hello")
        rig.form.submit()
        runCurrent()
        rig.isOpen = false
        gate.complete(named("Satoshi"))
        runCurrent()
        assertTrue(rig.sent.isEmpty())
    }

    @Test
    fun theCounterCountsCodePointsAndSpacesToo() = runTest {
        val rig = Rig(this)
        for ((text, count) in listOf("" to 0, " " to 1, "é" to 1, "e\u0301" to 2, "👍🏽" to 2)) {
            rig.type(text)
            assertEquals(text, count, rig.form.characterCount)
        }
    }

    @Test
    fun theFieldStopsAtAThousandUnitsWithoutSplittingACharacter() = runTest {
        val rig = Rig(this)
        val cases = listOf(
            "a".repeat(1_001) to "a".repeat(1_000),
            "a".repeat(999) + "👍" to "a".repeat(999),
            "a".repeat(998) + "👍" to "a".repeat(998) + "👍",
            "👍".repeat(501) to "👍".repeat(500),
        )
        for ((typed, kept) in cases) {
            rig.type("")
            rig.type(typed)
            assertEquals(kept, rig.text)
        }
        assertEquals("the counter is of code points", 500, rig.form.characterCount)
    }

    @Test
    fun whatIsTypedIntoAFullFieldIsRefusedAndAPasteIsCutToFit() = runTest {
        val rig = Rig(this)
        val full = "a".repeat(999) + "\u0915"
        rig.type(full)
        rig.insert(10, "b")
        assertEquals("the end of the text is not dropped", full, rig.text)
        rig.insert(1_000, "\u093F")
        assertEquals("nor the character a mark would join", full, rig.text)

        val dots = ".".repeat(990)
        rig.type("")
        rig.type("start${dots}end")
        rig.insert(5, "XYZ👍")
        assertEquals("startXY${dots}end", rig.text)
    }

    @Test
    fun closingAsksOnlyWhileUnsentTextIsThere() = runTest {
        val rig = Rig(this)
        rig.type("  ")
        rig.feedback.cancel()
        assertTrue("spaces alone are nothing to lose", rig.isClosed && !rig.feedback.asksToDiscard)

        rig.isClosed = false
        rig.type("Hello")
        rig.feedback.cancel()
        assertTrue(rig.feedback.asksToDiscard && !rig.isClosed)
        rig.feedback.keep()
        assertFalse(rig.feedback.asksToDiscard || rig.isClosed)

        rig.form.submit()
        rig.feedback.cancel()
        assertFalse("on its way", rig.feedback.asksToDiscard || rig.isClosed)
        runCurrent()
        rig.feedback.cancel()
        assertTrue("sent", rig.isClosed && !rig.feedback.asksToDiscard)
    }

    @Test
    fun discardingCloses() = runTest {
        val rig = Rig(this)
        rig.type("Hello")
        rig.feedback.cancel()
        rig.feedback.discard()
        assertTrue(rig.isClosed && !rig.feedback.asksToDiscard)
    }
}
