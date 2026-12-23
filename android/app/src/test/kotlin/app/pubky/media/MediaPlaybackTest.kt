package app.pubky.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** iOS's `MediaPlaybackTests`, and what Android adds: the sound taken away, headphones unplugged, the activity stopped, a failure. */
class MediaPlaybackTest {
    private class FakeEngine(override var position: Long) : PlaybackEngine {
        override var events: PlaybackEngine.Events? = null
        override var duration: Long? = 4_000
        var plays = 0
        var pauses = 0
        var rewinds = 0
        var releases = 0

        override fun play() {
            plays++
        }

        override fun pause() {
            pauses++
        }

        override fun rewind() {
            rewinds++
            position = 0
        }

        override fun seekTo(position: Long) {
            this.position = position
        }

        override fun release() {
            releases++
        }
    }

    private class FakeSession : AudioSession {
        var begins = 0
        var ends = 0
        var isRefused = false
        var interrupted: (() -> Unit)? = null
        val isHeld get() = begins > ends

        override fun begin(interrupted: () -> Unit): Boolean {
            if (isRefused) return false
            begins++
            this.interrupted = interrupted
            return true
        }

        override fun end() {
            ends++
        }
    }

    private val session = FakeSession()
    private val coordinator = PlaybackCoordinator(session)
    private val made = mutableListOf<FakeEngine>()

    private fun playback() = MediaPlayback(coordinator) { startAt -> FakeEngine(startAt).also { made += it } }

    @Test
    fun noPlayerIsMadeUntilTheUserPlays() {
        val media = playback()
        assertEquals("showing it makes no player", 0, made.size)
        assertNull(media.engine)
        assertFalse(media.isPlaying)
        assertEquals("and does not touch the sound", 0, session.begins)

        media.play()
        assertSame(made.single(), media.engine)
        assertEquals(1, made.single().plays)
        assertTrue(media.isPlaying)

        media.pause()
        media.play()
        assertEquals("the same player plays again", 1, made.size)
        assertEquals(2, made.single().plays)
    }

    @Test
    fun leavingTheScreenStopsAndReleasesThePlayer() {
        val media = playback()
        media.play()
        made.single().position = 3_000
        media.release()
        assertEquals(1, made.single().releases)
        assertNull(media.engine)
        assertFalse(media.isPlaying)
        assertFalse(session.isHeld)
        media.play()
        assertEquals("playing again makes a new one, from the start", listOf(3_000L, 0L), made.map { it.position })
    }

    @Test
    fun releasingWhatNeverPlayedDoesNothing() {
        playback().release()
        assertEquals(0, made.size)
        assertEquals(0 to 0, session.begins to session.ends)
    }

    @Test
    fun atTheEndItIsBackAtTheStartAndPlaysAgainFromThere() {
        val media = playback()
        media.toggle()
        val engine = made.single()
        engine.position = 4_000
        engine.events?.ended()
        assertFalse("the button shows Play again, not Pause", media.isPlaying)
        assertEquals(1, engine.rewinds)
        assertEquals(0L, media.position)
        assertFalse(session.isHeld)

        media.toggle()
        assertTrue(media.isPlaying)
        assertEquals("the next tap plays, instead of pausing something that is over", 2 to 0, engine.plays to engine.pauses)
    }

    @Test
    fun theSoundIsHeldOnlyWhileSomethingPlays() {
        val media = playback()
        media.play()
        assertTrue(session.isHeld)
        media.pause()
        assertEquals(1 to 1, session.begins to session.ends)
    }

    @Test
    fun startingOnePausesTheOtherAndKeepsTheSound() {
        val first = playback()
        val second = playback()
        first.play()
        second.play()
        assertFalse("only one thing plays at a time", first.isPlaying)
        assertEquals(1, made[0].pauses)
        assertTrue(second.isPlaying)
        assertEquals("the switch did not give the sound away in between", 1 to 0, session.begins to session.ends)

        first.pause()
        assertTrue("the first has no say in the sound of the second", session.isHeld && coordinator.isPlaying)
        second.pause()
        assertFalse(session.isHeld)
    }

    /** Headphones unplugged, for one: the player pauses by itself. */
    @Test
    fun whatThePlayerDoesByItselfShows() {
        val media = playback()
        media.play()
        val engine = made.single()
        engine.events?.playingChanged(false)
        assertFalse(media.isPlaying)
        assertFalse(session.isHeld)
        engine.events?.playingChanged(true)
        assertTrue(media.isPlaying)
        assertTrue(session.isHeld)
    }

    @Test
    fun aCallOrAnotherAppTakingTheSoundPausesAndOnlyTheUserResumes() {
        val media = playback()
        media.play()
        session.interrupted?.invoke()
        assertFalse(media.isPlaying)
        assertEquals(1, made.single().pauses)
        assertFalse(session.isHeld)
        assertEquals(1, made.single().plays)

        media.play()
        assertTrue("asked for again", media.isPlaying && session.isHeld)
    }

    @Test
    fun withoutTheSoundNothingPlaysAndNothingIsRequested() {
        session.isRefused = true
        val media = playback()
        media.play()
        assertFalse(media.isPlaying)
        assertEquals(0, made.size)
        assertFalse(coordinator.isPlaying)
    }

    @Test
    fun whenTheActivityStopsItPausesAndDoesNotGoOnByItself() {
        val media = playback()
        media.play()
        made.single().position = 2_000
        assertEquals(2_000L, media.activityStopped())
        assertFalse(media.isPlaying)
        assertEquals(1 to 1, made.single().plays to made.single().pauses)
        assertFalse(session.isHeld)

        // The activity built anew: another one, which plays only when asked to, from there.
        val rebuilt = playback()
        rebuilt.resumeAt(2_000)
        assertEquals("stopped a second time before it played", 2_000L, rebuilt.activityStopped())
        assertEquals(1, made.size)
        rebuilt.play()
        assertEquals(2_000L, made.last().position)
    }

    @Test
    fun aFailureLetsThePlayerGoAndTheNextPlayTriesAgainFromThere() {
        val media = playback()
        media.play()
        made.single().position = 1_500
        made.single().events?.failed()
        assertTrue(media.hasFailed)
        assertFalse(media.isPlaying)
        assertNull(media.engine)
        assertEquals(1, made.single().releases)
        assertFalse(session.isHeld)
        assertEquals("nothing tries by itself", 1, made.size)

        media.play()
        assertFalse(media.hasFailed)
        assertEquals(listOf(1_500L, 1_500L), made.map { it.position })
    }

    @Test
    fun aPlayThatFailsWhereItStartedIsFollowedByOneFromTheStart() {
        val media = playback()
        media.play()
        made.last().position = 2_000
        made.last().events?.failed()
        media.play()
        // The same place again, but for what was decoded before it.
        made.last().position = 2_100
        made.last().events?.failed()
        assertTrue(media.hasFailed)
        media.play()
        assertEquals(0L, made.last().position)

        // One that got further is tried from there, also after a pause and a jump back.
        made.last().position = 3_000
        media.pause()
        media.play()
        media.seekTo(1_000)
        made.last().position = 1_900
        made.last().events?.failed()
        media.play()
        assertEquals(1_900L, made.last().position)
    }

    /** The system can take a paused video's decoder: nobody waits for it, so nothing is said. */
    @Test
    fun aFailureWhilePausedOnlyGoesBackToPlay() {
        val media = playback()
        media.play()
        media.pause()
        made.single().events?.failed()
        assertFalse(media.hasFailed)
        assertNull(media.engine)
    }

    @Test
    fun aLateAnswerOfAPlayerThatWasLetGoChangesNothing() {
        val media = playback()
        media.play()
        val old = checkNotNull(made.single().events)
        media.release()
        media.play()
        old.failed()
        old.ended()
        old.playingChanged(false)
        old.waitingChanged(true)
        assertTrue(media.isPlaying && session.isHeld)
        assertFalse(media.hasFailed || media.isWaiting)
        assertSame(made.last(), media.engine)
        assertEquals(0 to 0, made.last().rewinds to made.last().releases)
    }

    @Test
    fun aJumpStaysWithinTheFile() {
        val media = playback()
        media.seekBy(1_000)
        assertEquals("nothing to jump in yet", 0L, media.position)
        media.play()
        media.seekBy(10_000)
        assertEquals(4_000L, media.position)
        media.seekBy(-10_000)
        assertEquals(0L, media.position)
        made.single().duration = null
        media.seekTo(1_000)
        assertEquals("its length is not known", 0L, media.position)
    }
}
