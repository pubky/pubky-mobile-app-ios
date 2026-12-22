package app.pubky.pictures

import android.content.Context
import android.util.LruCache
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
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
import okhttp3.OkHttpClient
import java.io.File

/** Where a build's pictures come from: [client] ([PictureHttp.client]) and the directory of their disk cache, which nothing else uses. */
class PictureSource(val client: OkHttpClient, val directory: File)

/**
 * The app's pictures (iOS `ImageLoader`), over Coil: decoded no larger than they are drawn ([PictureRequest]), kept
 * decoded in up to [MEMORY_BYTES] and as downloaded in up to [DISK_BYTES]. Requests for the same picture at the same time
 * share one load, and requests for two sizes of it share one download. Only what [PictureUrls.allows] is ever asked for. A failure is not
 * remembered. Built once per process ([app.pubky.AppContainer.pictures]): the disk cache's directory has one owner.
 */
class Pictures(context: Context, val urls: PictureUrls, source: PictureSource) {
    private val context = context.applicationContext
    private val loads = SharedLoads<PictureRequest, ImageBitmap?>(CoroutineScope(SupervisorJob() + Dispatchers.Default))

    /** The shapes of pictures seen, by address, for as long as the process lives. */
    private val shapes = LruCache<String, Float>(SHAPES)

    @OptIn(ExperimentalCoilApi::class)
    private val loader: ImageLoader = ImageLoader.Builder(this.context)
        // Only what is added here: no fetcher another library brings.
        .serviceLoaderEnabled(false)
        .memoryCache { MemoryCache.Builder().maxSizeBytes(MEMORY_BYTES).build() }
        .diskCache { DiskCache.Builder().directory(source.directory).maxSizeBytes(DISK_BYTES).build() }
        .components {
            add(
                OkHttpNetworkFetcherFactory(
                    callFactory = { source.client },
                    // The app holds no permission to ask whether it is online; a request without a network fails by itself.
                    connectivityChecker = { ConnectivityChecker.ONLINE },
                    concurrentRequestStrategy = { DeDupeConcurrentRequestStrategy() },
                ),
            )
        }
        .build()

    /** The decoded picture if it is in memory: looked up while composing, so that a row that scrolls back has it at once. */
    fun cached(request: PictureRequest): ImageBitmap? {
        if (!urls.allows(request.url)) return null
        return loader.memoryCache?.get(MemoryCache.Key(request.memoryKey))?.image?.toImageBitmap()
    }

    /** The picture, from memory, disk or the network; null when it cannot be had now. Asking again tries again. */
    suspend fun load(request: PictureRequest): ImageBitmap? {
        if (!urls.allows(request.url)) return null
        return cached(request) ?: loads.load(request) { fetch(request) }
    }

    /** The width over the height of a picture loaded before, so that its place can be held at its own shape. */
    fun shape(url: String): Float? = shapes.get(url)

    private suspend fun fetch(request: PictureRequest): ImageBitmap? {
        val result = loader.execute(
            ImageRequest.Builder(context)
                .data(request.url)
                .memoryCacheKey(request.memoryKey)
                .diskCacheKey(request.url)
                .size(request.maxPixelSize, request.maxPixelSize)
                .scale(Scale.FIT)
                // Never larger than it is.
                .precision(Precision.INEXACT)
                .build(),
        )
        if (result !is SuccessResult) {
            // What cannot be decoded is on disk already, and would fail from there for ever.
            loader.diskCache?.remove(request.url)
            return null
        }
        val image = result.image.toImageBitmap()
        shapes.put(request.url, image.width.toFloat() / image.height)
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
