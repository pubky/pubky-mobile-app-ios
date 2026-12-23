package app.pubky.media

/** Something that plays, in no card and without a file, and never ends by itself: what stops it is what a test is about. */
internal fun endlessPlayback(coordinator: PlaybackCoordinator) = MediaPlayback(coordinator) {
    object : PlaybackEngine {
        override var events: PlaybackEngine.Events? = null
        override val position = 0L
        override val duration: Long? = null
        override fun play() = Unit
        override fun pause() = Unit
        override fun rewind() = Unit
        override fun seekTo(position: Long) = Unit
        override fun release() = Unit
    }
}
