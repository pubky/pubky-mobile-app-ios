package app.pubky.debug

import app.pubky.linkpreview.LinkPreviewHttp
import app.pubky.linkpreview.LinkPreviewSource
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.IOException
import java.util.Collections

/**
 * Stands in for the web app's proxy and for the hosts of the pictures it names, behind the app's own clients ([LinkPreviewHttp]), so no connection is
 * ever opened: [PAGE] has a title and a picture, [PICTURE] is a picture, and nothing is known of any other link.
 */
class SyntheticLinks(private val latencyMillis: Long, private val isOffline: () -> Boolean) {
    /** The links the proxy was asked about, in order. Read it under its own lock. */
    val requests: MutableList<String> = Collections.synchronizedList(mutableListOf())

    /** The addresses of the pictures asked for, likewise. */
    val pictureRequests: MutableList<String> = Collections.synchronizedList(mutableListOf())

    val source = LinkPreviewSource(proxy = LinkPreviewHttp.proxy().answeredBy(::describe), pictures = LinkPreviewHttp.pictures().answeredBy(::picture))

    private fun describe(chain: Interceptor.Chain): Response {
        val url = chain.request().url
        check(url.host == "pubky.app" && url.encodedPath == "/api/og-metadata") { "not the proxy" }
        val link = checkNotNull(url.queryParameter("url"))
        requests += link
        return chain.answer(DESCRIPTIONS[link]?.encodeToByteArray(), "application/json")
    }

    private fun picture(chain: Interceptor.Chain): Response {
        val address = chain.request().url.toString()
        pictureRequests += address
        return chain.answer(PICTURES[address]?.let { SyntheticPictures.png(it, address.hashCode()) }, "image/png")
    }

    /** [body], or 404 without one. */
    private fun Interceptor.Chain.answer(body: ByteArray?, type: String): Response {
        if (isOffline()) throw IOException("synthetic: offline")
        if (latencyMillis > 0) Thread.sleep(latencyMillis)
        return Response.Builder()
            .request(request())
            .protocol(Protocol.HTTP_1_1)
            .code(if (body != null) 200 else 404)
            .message("synthetic")
            .body((body ?: ByteArray(0)).toResponseBody(type.toMediaType()))
            .build()
    }

    private fun OkHttpClient.answeredBy(answer: Interceptor): OkHttpClient = newBuilder().addInterceptor(answer).build()

    companion object {
        const val PAGE = "https://news.example.com/invented"
        const val PAGE_TITLE = "News & notes"
        const val PAGE_PICTURE = "https://pictures.example.com/page.png?s=1&v=2"
        const val PICTURE = "https://pictures.example.com/drawing.png"
        const val UNKNOWN = "https://unknown.example.com/page"

        /** The proxy's answers, with entities as it leaves them. */
        private val DESCRIPTIONS = mapOf(
            PAGE to """{"url":"$PAGE","title":"${PAGE_TITLE.replace("&", "&amp;")}","image":"${PAGE_PICTURE.replace("&", "&amp;")}","type":"website"}""",
            PICTURE to """{"url":"$PICTURE","type":"image"}""",
        )
        private val PICTURES = mapOf(PAGE_PICTURE to SyntheticPicture.PLAIN, PICTURE to SyntheticPicture.WIDE)
    }
}
