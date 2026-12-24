package app.pubky.pictures

import android.content.Context
import android.util.LruCache
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import app.pubky.linkpreview.LinkPreviewSource
import app.pubky.linkpreview.LinkPreviews
import app.pubky.media.MediaHttp
import app.pubky.media.MediaPlayers
import coil3.Image
import coil3.ImageLoader
import coil3.annotation.ExperimentalCoilApi
import coil3.disk.DiskCache
import coil3.disk.directory
import coil3.memory.MemoryCache
import coil3.network.ConnectivityChecker
import coil3.network.DeDupeConcurrentRequestStrategy
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.size.Precision
import coil3.size.Scale
import coil3.serviceLoaderEnabled
import coil3.toBitmap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.io.File
import java.io.IOException

/**
 * Where a build's pictures come from: [client] ([PictureHttp.client]) and the directory of their disk cache, which nothing else uses;
 * [media], which fetches the videos and audio files of the same CDN; and [links], what the previews of web links are made of. Without it nothing
 * is looked up, and a link's preview is its host alone.
 */
class PictureSource(
    val client: OkHttpClient,
    val directory: File,
    val media: OkHttpClient = MediaHttp.client(),
    val links: LinkPreviewSource? = null,
)

/** What an account leaves of pictures on the device and in memory. */
interface PictureStore {
    /** Removes all of it, ends the loads that run, and loads nothing more until [open]. It must not fail. */
    suspend fun removeAll()

    fun open()
}

/**
 * The app's pictures (iOS `ImageLoader`), over Coil: decoded no larger than they are drawn ([PictureRequest]), kept
 * decoded in up to [MEMORY_BYTES] and as downloaded in up to [DISK_BYTES]. Requests for the same picture at the same time
 * share one load, and requests for two sizes of it share one download. Only what [PictureRequest.isAllowed] is ever asked for, and
 * a file of the app itself is read where it is. A failure is not
 * remembered. Built once per process and directory: the disk cache's directory has one owner.
 */
class Pictures(context: Context, val urls: PictureUrls, source: PictureSource) : PictureStore {
    private val context = context.applicationContext
    private val loads = SharedLoads<PictureRequest, ImageBitmap?>(CoroutineScope(SupervisorJob() + Dispatchers.Default))

    /** What plays the videos and audio files the pictures stand among. */
    val players = MediaPlayers(this.context, urls, source.media)

    /** What is known of the web links in posts, beside whose pictures it is kept and removed; null looks nothing up. */
    val linkPreviews: LinkPreviews? = source.links?.let { LinkPreviews(it.proxy) }

    /** The shapes of pictures seen, by [PictureRequest.key], for as long as the process lives. */
    private val shapes = LruCache<String, Float>(SHAPES)

    private val memory by lazy { MemoryCache.Builder().maxSizeBytes(MEMORY_BYTES).build() }
    private val disk by lazy { DiskCache.Builder().directory(source.directory).maxSizeBytes(DISK_BYTES).build() }

    private val loader = loader(source.client)

    /** For the pictures of links alone, into the same caches. */
    private val linkLoader = source.links?.let { loader(it.pictures) }

    @OptIn(ExperimentalCoilApi::class)
    private fun loader(client: OkHttpClient): ImageLoader = ImageLoader.Builder(context)
        // Only what is added here: no fetcher another library brings.
        .serviceLoaderEnabled(false)
        .memoryCache { memory }
        .diskCache { disk }
        .components {
            add(
                OkHttpNetworkFetcherFactory(
                    callFactory = { client },
                    // The app holds no permission to ask whether it is online; a request without a network fails by itself.
                    connectivityChecker = { ConnectivityChecker.ONLINE },
                    concurrentRequestStrategy = { DeDupeConcurrentRequestStrategy() },
                ),
            )
        }
        .build()

    /** The decoded picture if it is in memory: looked up while composing, so that a row that scrolls back has it at once. */
    fun cached(request: PictureRequest): ImageBitmap? {
        if (!isAllowed(request)) return null
        return memory.get(MemoryCache.Key(request.memoryKey))?.image?.toImageBitmap()
    }

    /** The picture, from memory, disk or the network; null when it cannot be had now. Asking again tries again. */
    suspend fun load(request: PictureRequest): ImageBitmap? {
        if (!isAllowed(request)) return null
        return cached(request) ?: loads.load(request) { fetch(request) }
    }

    private fun isAllowed(request: PictureRequest) = request.isAllowed(urls)

    override suspend fun removeAll() {
        loads.stop()
        // After the loads, which tell it what they could not get.
        linkPreviews?.removeAll()
        memory.clear()
        shapes.evictAll()
        withContext(Dispatchers.IO) {
            try {
                disk.clear()
            } catch (_: IOException) {
                // What is left was public, is found by its address alone, and gives way to newer pictures.
            }
        }
    }

    override fun open() {
        linkPreviews?.open()
        loads.resume()
    }

    /** The width over the height of a picture loaded before, so that its place can be held at its own shape. */
    fun shape(url: String, isOfLink: Boolean = false): Float? = shapes.get(PictureRequest.keyOf(url, isOfLink))

    private suspend fun fetch(request: PictureRequest): ImageBitmap? {
        val asked = if (request.isOfLink) linkLoader ?: return null else loader
        val result = asked.execute(
            ImageRequest.Builder(context)
                .data(request.file ?: request.url)
                .memoryCacheKey(request.memoryKey)
                .diskCacheKey(request.key)
                .size(request.maxPixelSize, request.maxPixelSize)
                .scale(Scale.FIT)
                // Never larger than it is.
                .precision(Precision.INEXACT)
                .build(),
        )
        if (result !is SuccessResult) {
            // What cannot be decoded is on disk already, and would fail from there for ever.
            if (request.file == null) disk.remove(request.key)
            if (request.isOfLink) linkPreviews?.lostPicture(request.url)
            return null
        }
        val image = result.image.toImageBitmap()
        shapes.put(request.key, image.width.toFloat() / image.height)
        return image
    }

    private fun Image.toImageBitmap(): ImageBitmap = toBitmap().asImageBitmap()

    companion object {
        /** iOS: 64 MB of decoded pictures, 256 MB on disk. */
        const val MEMORY_BYTES = 64L * 1024 * 1024
        const val DISK_BYTES = 256L * 1024 * 1024
        private const val SHAPES = 1000
    }
}

/** The pictures of the screens below; null shows none (a build without a feed, a component on its own). */
val LocalPictures = staticCompositionLocalOf<Pictures?> { null }
