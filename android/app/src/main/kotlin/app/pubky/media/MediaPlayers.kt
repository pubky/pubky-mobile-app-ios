package app.pubky.media

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import app.pubky.nexus.NexusFileDetails
import app.pubky.pictures.PictureUrls
import okhttp3.Call
import okhttp3.CookieJar
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import java.io.File
import java.util.concurrent.TimeUnit

/** Makes the players of attachments, whose files are requested with [source] ([MediaHttp.client]). */
class MediaPlayers(
    context: Context,
    private val urls: PictureUrls,
    private val source: Call.Factory,
    val coordinator: PlaybackCoordinator = sharedCoordinator(context),
) {
    private val context = context.applicationContext

    /**
     * How [file] is played; null when its `main` address is not one of the CDN's. The one place that decides where a file plays
     * from: one the viewer has just published from [local], the device's copy (iOS `MediaAttachmentsView.playbackURL`).
     */
    fun playback(file: NexusFileDetails, local: File? = null): MediaPlayback? {
        val url = local?.let { Uri.fromFile(it).toString() } ?: urls.full(file).takeIf(urls::allows) ?: return null
        return MediaPlayback(coordinator) { startAt -> ExoEngine(context, url, source, startAt) }
    }

    companion object {
        private var shared: PlaybackCoordinator? = null

        /** The process's one, whichever feed is shown. */
        @Synchronized
        private fun sharedCoordinator(context: Context): PlaybackCoordinator =
            shared ?: PlaybackCoordinator(SystemAudioSession(context.applicationContext)).also { shared = it }
    }
}

/** How videos and audio are fetched: as pictures are ([app.pubky.pictures.PictureHttp]), but in parts, and kept nowhere. */
object MediaHttp {
    private const val TIMEOUT_SECONDS = 30L

    /** No cookies, credentials or `Referer`, no cache, and no redirect, which could lead off the one host files come from. */
    fun client(): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .writeTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .cookieJar(CookieJar.NO_COOKIES)
        .cache(null)
        .addInterceptor(PlainRequests)
        .build()

    private object PlainRequests : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request().newBuilder()
            for (name in listOf("Cookie", "Authorization", "Referer")) request.removeHeader(name)
            return chain.proceed(request.build())
        }
    }
}

/**
 * Android's audio focus, held while something plays. Transient, so that the app it was taken from goes on when it is given back, as
 * iOS's `notifyOthersOnDeactivation` has it. Losing it for good or for a while (a call, another app) interrupts and never resumes by itself; for
 * a short sound over it the system turns the volume down.
 */
private class SystemAudioSession(context: Context) : AudioSession {
    private val manager = context.getSystemService(AudioManager::class.java)
    private var held: AudioFocusRequest? = null

    override fun begin(interrupted: () -> Unit): Boolean {
        lateinit var request: AudioFocusRequest
        request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build(),
            )
            .setOnAudioFocusChangeListener { change ->
                // Not the late loss of a request given back already.
                val isLost = change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
                if (isLost && held === request) interrupted()
            }
            .build()
        if (manager.requestAudioFocus(request) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return false
        held = request
        return true
    }

    override fun end() {
        held?.let(manager::abandonAudioFocusRequest)
        held = null
    }
}
