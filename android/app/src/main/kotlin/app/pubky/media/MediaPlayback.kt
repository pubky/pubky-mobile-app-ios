package app.pubky.media

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** What actually plays, so that the rules of playback are tested without a player (iOS `PlaybackEngine`). Main thread only. */
interface PlaybackEngine {
    /** Told what the player does; null once nobody listens. */
    var events: Events?

    /** Where it is, in milliseconds, and how long the file is; null while that is not known. */
    val position: Long
    val duration: Long?

    /** Plays, and requests the file if that has not been done yet. */
    fun play()
    fun pause()

    /** Stops, at the start, and requests nothing more until it plays again. */
    fun rewind()
    fun seekTo(position: Long)

    /** Ends the player and its requests. Nothing is asked of it afterwards. */
    fun release()

    interface Events {
        fun ended()

        /** Playing started or stopped, also for a reason of the player's own: headphones unplugged. */
        fun playingChanged(isPlaying: Boolean)

        /** Whether it waits for data. */
        fun waitingChanged(isWaiting: Boolean)

        /** The width over the height of a video's picture. */
        fun shapeChanged(shape: Float)

        /** The file could not be fetched or played. The player is of no more use. */
        fun failed()
    }
}

/** The device's sound as the playback rules use it (iOS `AudioSessionControlling`): held only while something plays. */
interface AudioSession {
    /** False when the sound cannot be had now, as during a call. [interrupted] is run when it is taken away after that. */
    fun begin(interrupted: () -> Unit): Boolean
    fun end()
}

/** One thing plays at a time in the whole app: starting one pauses the one before (iOS `PlaybackCoordinator`). Main thread only. */
class PlaybackCoordinator(private val session: AudioSession) {
    private var current: MediaPlayback? = null

    val isPlaying: Boolean get() = current != null

    /** False when [owner] may not play now. */
    internal fun begin(owner: MediaPlayback): Boolean {
        val previous = current
        if (previous === owner) return true
        if (previous == null && !session.begin(::pause)) return false
        current = owner
        // Told after the switch, so that its own [end] finds it is no longer the current one.
        previous?.pause()
        return true
    }

    internal fun end(owner: MediaPlayback) {
        if (current !== owner) return
        current = null
        session.end()
    }

    /** Pauses whatever plays. */
    fun pause() {
        current?.pause()
    }
}

/**
 * One video or audio file where it is shown (iOS `MediaPlayback`). No player exists, and so nothing is requested, until the
 * user plays it: a video that scrolls past costs no data. At its end it is back at the start, not playing. The player is let go by
 * [release], when what shows it leaves the screen. Its properties are Compose state. Main thread only.
 */
class MediaPlayback(
    private val coordinator: PlaybackCoordinator,
    /** Makes a player that will start at this many milliseconds. It requests nothing before it plays. */
    private val makeEngine: (startAt: Long) -> PlaybackEngine,
) {
    /** Null until the first play, and again after [release] and a failure. */
    var engine: PlaybackEngine? by mutableStateOf(null)
        private set
    var isPlaying: Boolean by mutableStateOf(false)
        private set
    var isWaiting: Boolean by mutableStateOf(false)
        private set
    var shape: Float? by mutableStateOf(null)
        private set

    /** The last play ended in a failure. The next one tries again, from where that was, or from the start when it had got no further. */
    var hasFailed: Boolean by mutableStateOf(false)
        private set

    /** Goes up with every jump, which moves [position] though nothing plays. */
    var jumps: Int by mutableIntStateOf(0)
        private set

    /** Where the last play started, and where the next player does. */
    private var startAt = 0L

    val position: Long get() = engine?.position ?: startAt

    fun play() {
        if (!coordinator.begin(this)) return
        hasFailed = false
        startAt = position
        val engine = engine ?: makePlayer()
        isPlaying = true
        engine.play()
    }

    fun pause() {
        engine?.pause()
        stopped()
    }

    fun toggle() = if (isPlaying) pause() else play()

    fun seekTo(position: Long) {
        val engine = engine ?: return
        val end = engine.duration ?: return
        val target = position.coerceIn(0, end)
        startAt = minOf(startAt, target)
        engine.seekTo(target)
        jumps++
    }

    fun seekBy(millis: Long) = seekTo(position + millis)

    /** What shows it left the screen: stop, and let the player go. */
    fun release() {
        letGo()
        startAt = 0
        hasFailed = false
        stopped()
    }

    /** The activity is no longer seen: nothing plays in the background, and nothing goes on by itself. Answers where it was. */
    fun activityStopped(): Long {
        pause()
        return position
    }

    /** The first play after the screen was built anew goes on at [position]. */
    fun resumeAt(position: Long) {
        if (engine == null) startAt = position
    }

    private fun makePlayer(): PlaybackEngine {
        val made = makeEngine(startAt)
        made.events = EventsOf(made)
        engine = made
        return made
    }

    private fun letGo() {
        val old = engine ?: return
        engine = null
        isWaiting = false
        shape = null
        old.events = null
        old.release()
    }

    private fun stopped() {
        isPlaying = false
        coordinator.end(this)
    }

    /** What [source] reports counts only while it is the player: a late answer of one that was let go changes nothing. */
    private inner class EventsOf(private val source: PlaybackEngine) : PlaybackEngine.Events {
        private inline fun ifCurrent(change: () -> Unit) {
            if (engine === source) change()
        }

        override fun ended() = ifCurrent {
            source.rewind()
            stopped()
        }

        override fun playingChanged(isPlaying: Boolean) = ifCurrent {
            if (isPlaying && !this@MediaPlayback.isPlaying) {
                if (coordinator.begin(this@MediaPlayback)) this@MediaPlayback.isPlaying = true else source.pause()
            } else if (!isPlaying && this@MediaPlayback.isPlaying) {
                stopped()
            }
        }

        override fun waitingChanged(isWaiting: Boolean) = ifCurrent { this@MediaPlayback.isWaiting = isWaiting }

        override fun shapeChanged(shape: Float) = ifCurrent { this@MediaPlayback.shape = shape }

        override fun failed() = ifCurrent {
            // Said only of what the user is waiting for: one that breaks while paused is back at Play, and tried again by it.
            hasFailed = isPlaying
            // A file that cannot be decoded at one place would fail there on every play, with no slider left to get past it.
            startAt = if (isPlaying && source.position <= startAt + NO_FURTHER_MILLIS) 0 else source.position
            letGo()
            stopped()
        }
    }

    private companion object {
        /** A play that breaks can still have run on by what was decoded before that. */
        const val NO_FURTHER_MILLIS = 500L
    }
}
