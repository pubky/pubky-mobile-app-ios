package app.pubky.linkpreview

import app.pubky.pictures.SharedLoads
import app.pubky.posttext.WebUrl
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import okhttp3.OkHttpClient

/**
 * What is known of the web links in posts (iOS `LinkPreviewService`), asked of the web app's proxy alone ([LinkPreviewHttp]). Answers are kept in
 * memory, the [capacity] used last, an hour each, and a failure a minute. However many cards ask for one link at a time, one request is made; it
 * runs on when they leave, for the next to come. Kept and removed with the pictures ([app.pubky.pictures.Pictures]).
 */
class LinkPreviews(
    private val proxy: OkHttpClient,
    private val capacity: Int = CAPACITY,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val loads = SharedLoads<String, LinkPreviewOutcome>(scope)
    private val outcomes = Remembered<LinkPreviewOutcome>()
    private val lostPictures = Remembered<Unit>()

    /** What is remembered of [url]: read while composing, so that a card that scrolls back is as it was from its first frame. */
    fun cached(url: WebUrl): LinkPreviewOutcome? = outcomes[url.address]

    suspend fun load(url: WebUrl): LinkPreviewOutcome =
        cached(url) ?: loads.load(url.address) { cached(url) ?: fetch(url) } ?: LinkPreviewOutcome.Unavailable

    private suspend fun fetch(url: WebUrl): LinkPreviewOutcome {
        val found = LinkPreviewHttp.ask(proxy, url)?.let(LinkPreview::decode)
        val outcome = LinkPreviewOutcome.withVideoCover(found, url)
        outcomes.put(url.address, outcome, if (outcome is LinkPreviewOutcome.Found) FOUND_MILLIS else FAILED_MILLIS)
        return outcome
    }

    /** The picture at [address] could not be had. */
    internal fun lostPicture(address: String) = lostPictures.put(address, Unit, FAILED_MILLIS)

    /** Whether that was within the last minute: a card that comes back then does not hold a place for it once more. */
    fun isPictureLost(address: String): Boolean = lostPictures[address] != null

    /** Ends the requests that run, forgets everything, and asks for nothing more until [open]. */
    internal suspend fun removeAll() {
        loads.stop()
        outcomes.clear()
        lostPictures.clear()
    }

    internal fun open() = loads.resume()

    /** Up to [capacity] values, each until its time is over. Safe from any thread. */
    private inner class Remembered<V : Any> {
        private inner class Entry(val value: V, val until: Long)

        /** The one used longest ago first. */
        private val entries = LinkedHashMap<String, Entry>(16, 0.75f, true)

        @Synchronized
        operator fun get(key: String): V? {
            val entry = entries[key] ?: return null
            if (entry.until > now()) return entry.value
            entries.remove(key)
            return null
        }

        @Synchronized
        fun put(key: String, value: V, lifetime: Long) {
            entries[key] = Entry(value, now() + lifetime)
            if (entries.size > capacity) entries.remove(entries.keys.first())
        }

        @Synchronized
        fun clear() = entries.clear()
    }

    companion object {
        /** iOS's numbers. */
        const val CAPACITY = 200
        const val FOUND_MILLIS = 60 * 60 * 1000L
        const val FAILED_MILLIS = 60 * 1000L
    }
}
