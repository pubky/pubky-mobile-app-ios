package app.pubky.linkpreview

import app.pubky.pictures.PictureHttp
import app.pubky.posttext.WebUrl
import app.pubky.support.SupportService
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/** What link previews are fetched with: [proxy] asks the web app's proxy, [pictures] fetches the pictures it names from where they are. */
class LinkPreviewSource(val proxy: OkHttpClient, val pictures: OkHttpClient)

/**
 * The two requests a link preview makes. The first is `GET https://pubky.app/api/og-metadata?url=…`, the web app's own proxy, which fetches the
 * linked page in the reader's place: the device never asks the linked site for the page, also not when the proxy fails. The second is for
 * the page's picture, straight from its host, as on web and iOS, which therefore sees the reader's IP address and nothing else of them.
 */
object LinkPreviewHttp {
    /** iOS: 10 seconds without data. */
    const val TIMEOUT_SECONDS = 10L

    /** The proxy's answers are a title and two addresses. */
    const val MAX_ANSWER_BYTES = 64L * 1024

    /** As many as OkHttp follows by itself. */
    const val MAX_REDIRECTS = 20

    private const val ENDPOINT = "${SupportService.WEB_URL}/api/og-metadata"
    private const val UNRESERVED = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_.!~*'()"

    /** The real ones. */
    fun source() = LinkPreviewSource(proxy(), pictures())

    /** Sends and keeps no cookies, and follows no redirect, which could lead the device to the linked site itself. */
    fun proxy(): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .writeTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .cookieJar(CookieJar.NO_COOKIES)
        .cache(null)
        .build()

    /** [PictureHttp.client], without identity as that is, which goes only where [allows] lets it, redirects included. */
    fun pictures(): OkHttpClient = PictureHttp.client().newBuilder().addInterceptor(OnlyWhereAllowed).build()

    /**
     * Whether the picture of a link's preview may be asked for at [address]: any host, but only over `https` and without a user name or password. It is the
     * allowance of these pictures alone; avatars, covers and attachments keep to [app.pubky.pictures.PictureUrls.allows].
     */
    fun allows(address: String): Boolean = address.toHttpUrlOrNull()?.let(::allows) == true

    private fun allows(url: HttpUrl) = url.isHttps && url.encodedUsername.isEmpty() && url.encodedPassword.isEmpty()

    internal fun request(url: WebUrl): Request =
        Request.Builder().url("$ENDPOINT?url=${encodeUriComponent(url.address)}".toHttpUrl()).header("Accept", "application/json").build()

    /** JavaScript's function of that name, so that the whole link is one parameter. */
    internal fun encodeUriComponent(text: String): String = buildString {
        for (byte in text.encodeToByteArray()) {
            val char = (byte.toInt() and 0xFF).toChar()
            if (char in UNRESERVED) append(char) else append('%').append(HEX[char.code shr 4]).append(HEX[char.code and 0xF])
        }
    }

    private const val HEX = "0123456789ABCDEF"

    /** What the proxy answers about [url]; null for no answer, any status but 200, and an answer that is too large. */
    internal suspend fun ask(client: OkHttpClient, url: WebUrl): ByteArray? = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(request(url))
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(
            object : Callback {
                override fun onFailure(call: Call, e: IOException) = continuation.resume(null)

                override fun onResponse(call: Call, response: Response) {
                    val answer = try {
                        response.use {
                            val source = it.body.source()
                            if (it.code != 200 || source.request(MAX_ANSWER_BYTES + 1)) null else source.readByteArray()
                        }
                    } catch (_: IOException) {
                        null
                    }
                    continuation.resume(answer)
                }
            },
        )
    }

    /** Follows redirects itself, so that each address is looked at before anything connects to it. */
    private object OnlyWhereAllowed : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            var request = chain.request()
            repeat(MAX_REDIRECTS + 1) {
                if (!allows(request.url)) throw IOException("a link's picture may not come from there")
                val response = chain.proceed(request)
                if (!response.isRedirect) return response
                val next = response.header("Location")?.let(request.url::resolve)
                response.close()
                request = request.newBuilder().url(next ?: throw IOException("a redirect that leads nowhere")).build()
            }
            throw IOException("too many redirects")
        }
    }
}
