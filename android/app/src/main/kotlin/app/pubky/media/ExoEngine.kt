package app.pubky.media

import android.content.Context
import android.view.TextureView
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.Log
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.FileDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.upstream.BandwidthMeter
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import okhttp3.Call

/**
 * The real player: Media3's ExoPlayer for the one file at [url], a `file:` address or one [source] is asked for. It reads that file and nothing it may name (no playlists), keeps
 * nothing on disk, and logs nothing: Media3's messages can hold the address. Audio focus is [PlaybackCoordinator]'s, because
 * ExoPlayer keeps it while paused.
 */
@OptIn(UnstableApi::class)
internal class ExoEngine(context: Context, url: String, source: Call.Factory, startAt: Long) : PlaybackEngine {
    override var events: PlaybackEngine.Events? = null
    private val player: ExoPlayer

    init {
        Log.setLogLevel(Log.LOG_LEVEL_OFF)
        val lengths = Lengths(if (url.startsWith("file:")) FileDataSource.Factory() else OkHttpDataSource.Factory(source))
        val files = ProgressiveMediaSource.Factory(lengths).setLoadErrorHandlingPolicy(Retries(lengths))
        player = ExoPlayer.Builder(context, DefaultRenderersFactory(context), files)
            // There is one quality. The default meter also watches the kind of network, which takes a permission.
            .setBandwidthMeter(NoMeter)
            .setUsePlatformDiagnostics(false)
            .setHandleAudioBecomingNoisy(true)
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(),
                /* handleAudioFocus = */ false,
            )
            .build()
        player.addListener(Listener())
        player.setMediaItem(MediaItem.fromUri(url), startAt)
    }

    override val position: Long get() = player.currentPosition
    override val duration: Long? get() = player.duration.takeIf { it != C.TIME_UNSET && it > 0 }

    override fun play() {
        // The first request is made here.
        if (player.playbackState == Player.STATE_IDLE) player.prepare()
        player.play()
    }

    override fun pause() = player.pause()

    override fun rewind() {
        player.pause()
        // Media3 has dropped what it played, and would fetch the beginning again at once. Stopped, it keeps its place and the file's
        // length, and requests nothing, for a jump either, until [play] prepares it again.
        player.stop()
        player.seekTo(0)
    }

    override fun seekTo(position: Long) = player.seekTo(position)

    override fun release() = player.release()

    fun showOn(view: TextureView) = player.setVideoTextureView(view)

    fun hideFrom(view: TextureView) = player.clearVideoTextureView(view)

    private inner class Listener : Player.Listener {
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            events?.playingChanged(playWhenReady)
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            events?.waitingChanged(playbackState == Player.STATE_BUFFERING)
            if (playbackState == Player.STATE_ENDED) events?.ended()
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            val shape = videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height
            if (videoSize.width > 0 && videoSize.height > 0 && shape > 0) events?.shapeChanged(shape)
        }

        override fun onPlayerError(error: PlaybackException) {
            events?.failed()
        }
    }

    /** The builder refuses `NO_OP` itself. */
    private object NoMeter : BandwidthMeter by BandwidthMeter.NO_OP

    /**
     * Whether any answer has told the length of the file, which Media3 remembers for as long as it reads with one data source, whatever
     * later answers say. It makes a new one whenever the player is prepared, and then knows nothing again.
     */
    private class Lengths(private val source: DataSource.Factory) : DataSource.Factory {
        @Volatile private var newest: Noting? = null

        val isKnown: Boolean get() = newest?.isLengthKnown == true

        override fun createDataSource(): DataSource = Noting(source.createDataSource()).also { newest = it }

        private class Noting(private val source: DataSource) : DataSource by source {
            @Volatile var isLengthKnown = false
                private set

            override fun open(dataSpec: DataSpec): Long =
                source.open(dataSpec).also { if (it != C.LENGTH_UNSET.toLong()) isLengthKnown = true }

            // Has a default of its own in Java, which Kotlin does not delegate.
            override fun getResponseHeaders(): Map<String, List<String>> = source.responseHeaders
        }
    }

    /**
     * Media3's few retries in a row for a network that fails, and none for an answer that says no. None either for a file that breaks
     * off when neither its length ([Lengths]) nor its duration is known: Media3 takes it for a live stream, whose retry starts over from the first
     * byte with a new count, so one that breaks every time would repeat its beginning for ever. Once it plays, what has arrived is still played.
     */
    private class Retries(private val lengths: Lengths) : DefaultLoadErrorHandlingPolicy() {
        override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
            val isRefused = loadErrorInfo.exception is HttpDataSource.InvalidResponseCodeException
            return if (isRefused || loadErrorInfo.wouldStartOver) C.TIME_UNSET else super.getRetryDelayMsFor(loadErrorInfo)
        }

        private val LoadErrorHandlingPolicy.LoadErrorInfo.wouldStartOver: Boolean
            get() {
                // No answer came, which says nothing about the file; the bytes counted are then those of the tries before. That there are
                // no headers does not mean this: an answer can come without any.
                if ((exception as? HttpDataSource.HttpDataSourceException)?.type == HttpDataSource.HttpDataSourceException.TYPE_OPEN) return false
                // The end is 0 until the start of the file has been read, and then `TIME_UNSET`, which is below 0.
                val isDurationKnown = mediaLoadData.mediaEndTimeMs > 0
                return loadEventInfo.bytesLoaded > 0 && !lengths.isKnown && !isDurationKnown
            }
    }
}
