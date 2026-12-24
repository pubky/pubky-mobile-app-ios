package app.pubky.linkpreview

import app.pubky.posttext.WebUrl
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The lookups behind the cards, ported from iOS's `LinkPreviewServiceTests` and `YouTubeCoverTests`. */
@OptIn(ExperimentalCoroutinesApi::class)
class LinkPreviewsTest {
    private val asked: MutableList<Request> = Collections.synchronizedList(mutableListOf())
    private var clock = 1_800_000_000_000L

    /** The app's own client, answered with a body, or without an answer when [body] is null. */
    private fun proxy(status: Int = 200, body: (Request) -> String?): OkHttpClient = LinkPreviewHttp.proxy().newBuilder().addInterceptor { chain ->
        asked += chain.request()
        val text = body(chain.request()) ?: throw IOException("offline")
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(status).message("test")
            .body(text.toResponseBody("application/json".toMediaType())).build()
    }.build()

    private fun CoroutineScope.previews(proxy: OkHttpClient, capacity: Int = LinkPreviews.CAPACITY) = LinkPreviews(proxy, capacity, this) { clock }

    private fun url(address: String) = checkNotNull(WebUrl.parse(address))

    private fun title(outcome: LinkPreviewOutcome?) = (outcome as? LinkPreviewOutcome.Found)?.preview?.title

    // The request

    @Test
    fun theProxyIsAskedWithTheWholeLinkAsOneParameter() {
        val request = LinkPreviewHttp.request(url("https://github.com/pubky"))
        assertEquals("https://pubky.app/api/og-metadata?url=https%3A%2F%2Fgithub.com%2Fpubky", request.url.toString())
        assertEquals("GET", request.method)
        assertEquals("application/json", request.header("Accept"))
        val tricky = "https://example.com/a%20b?x=1&y=2+3'é#frag"
        val encoded = LinkPreviewHttp.request(url(tricky)).url
        assertEquals(1, encoded.querySize)
        assertEquals(tricky, encoded.queryParameter("url"))
        assertEquals("AZaz09-_.!~*'()", LinkPreviewHttp.encodeUriComponent("AZaz09-_.!~*'()"))
        assertEquals("a%20b%26c%3Dd%2F%C3%A9", LinkPreviewHttp.encodeUriComponent("a b&c=d/é"))
    }

    /** Over a real connection, to a server that stands at the proxy's address and at the linked site's. */
    @Test
    fun whateverTheProxyDoesTheLinkedPageIsNeverFetchedAndNoCookieIsSent() = runTest {
        MockWebServer().use { server ->
            server.start()
            val hosts = Collections.synchronizedList(mutableListOf<String>())
            val client = LinkPreviewHttp.proxy().newBuilder().addInterceptor { chain ->
                hosts += chain.request().url.host
                val there = server.url("/").newBuilder().encodedPath(chain.request().url.encodedPath).encodedQuery(chain.request().url.encodedQuery).build()
                chain.proceed(chain.request().newBuilder().url(there).build())
            }.build()
            val previews = backgroundScope.previews(client)
            val linkedPage = server.url("/linked").toString()
            val answers = listOf(
                MockResponse.Builder().code(302).addHeader("Location", linkedPage).addHeader("Set-Cookie", "id=1; Path=/").build(),
                MockResponse.Builder().code(404).build(),
                MockResponse.Builder().code(400).body("""{"error":"Invalid URL"}""").build(),
                MockResponse.Builder().code(500).body("oops").build(),
                MockResponse.Builder().code(204).build(),
                MockResponse.Builder().body("<html>captive portal</html>").build(),
                MockResponse.Builder().body("[1,2]").build(),
                MockResponse.Builder().body("""{"title":"${"x".repeat(LinkPreviewHttp.MAX_ANSWER_BYTES.toInt())}"}""").build(),
            )
            answers.forEachIndexed { index, answer ->
                server.enqueue(answer)
                // Would be the linked page's answer, if it were asked for.
                assertEquals("$index", LinkPreviewOutcome.Unavailable, previews.load(url("https://linked.example/$index")))
                val sent = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS))
                assertEquals("/api/og-metadata", sent.url.encodedPath)
                for (name in listOf("Cookie", "Authorization", "Referer")) assertNull(name, sent.headers[name])
                assertEquals("one request each", index + 1, server.requestCount)
            }
            assertEquals(setOf("pubky.app"), hosts.toSet())
        }
    }

    // The answer

    @Test
    fun anAnswerIsReadWithItsEntitiesAndWithoutWhatIsOdd() {
        fun decode(json: String) = LinkPreview.decode(json.encodeToByteArray())
        val page = decode(
            """{"url":"https://github.com/pubky","title":" Pubky &amp; friends &#39;quoted&#39; &lt;3 &#x1F600; \n",
                "image":"https://avatars.example/u/1?s=280&amp;v=4","type":"website"}""",
        )
        assertEquals(LinkPreview("Pubky & friends 'quoted' <3 😀", "https://avatars.example/u/1?s=280&v=4", LinkPreview.Kind.WEBSITE), page)
        assertEquals(LinkPreview(null, null, LinkPreview.Kind.IMAGE), decode("""{"url":"https://example.com/a.png","type":"image"}"""))
        assertEquals(LinkPreview(null, null, LinkPreview.Kind.WEBSITE), decode("""{"title":42,"image":"javascript:alert(1)","type":"hologram"}"""))
        for (image in listOf("data:image/png;base64,AAAA", "/relative.png", "ftp://x.example/i.png", "  ")) {
            assertNull(image, decode("""{"title":"T","image":"$image"}""")?.imageUrl)
        }
        for (text in listOf("<html></html>", "[]", "\"title\"", "")) assertNull(text, decode(text))
        assertFalse("nothing of it is printed", listOf("Pubky", "avatars").any { it in LinkPreviewOutcome.Found(checkNotNull(page)).toString() })
    }

    @Test
    fun entitiesAreReadOnceAndAnythingElseIsLeftAlone() {
        assertEquals("&lt;", HtmlEntities.decode("&amp;lt;"))
        assertEquals("a \u00A0b\u2026 \u2013 \u00A9", HtmlEntities.decode("a &nbsp;b&hellip; &ndash; &copy;"))
        assertEquals("ABC", HtmlEntities.decode("&#65;&#x42;&#X43;"))
        val none = "R&D & &unknown; &#0; &#xD800; &#x110000; &#-5; &amp"
        assertEquals(none, HtmlEntities.decode(none))
    }

    @Test
    fun theCardFollowsTheKindOfTheAnswer() {
        fun content(kind: LinkPreview.Kind, title: String? = null, image: String? = null) =
            LinkPreviewContent.of(LinkPreviewOutcome.Found(LinkPreview(title, image, kind)))
        assertEquals(LinkPreviewContent.Page("T", "https://a.example/x"), content(LinkPreview.Kind.WEBSITE, "T", "https://a.example/x"))
        assertEquals(LinkPreviewContent.Page("T", null), content(LinkPreview.Kind.WEBSITE, "T"))
        assertEquals("a page that says nothing", LinkPreviewContent.Compact, content(LinkPreview.Kind.WEBSITE))
        assertEquals(LinkPreviewContent.Image, content(LinkPreview.Kind.IMAGE))
        assertEquals(LinkPreviewContent.Compact, content(LinkPreview.Kind.VIDEO, "T"))
        assertEquals(LinkPreviewContent.Compact, content(LinkPreview.Kind.AUDIO))
        assertEquals(LinkPreviewContent.Compact, LinkPreviewContent.of(LinkPreviewOutcome.Unavailable))
    }

    // YouTube

    @Test
    fun aVideoYouTubeDoesNotDescribeHasItsCoverAndNoPlaceholderTitle() = runTest {
        val cover = "https://i.ytimg.com/vi/CVvJp3d8xGQ/hqdefault.jpg"
        suspend fun found(address: String, answer: String?) = backgroundScope.previews(proxy { answer }).load(url(address))
        val watch = "https://www.youtube.com/watch?v=CVvJp3d8xGQ"
        val bare = LinkPreviewOutcome.Found(LinkPreview(null, cover, LinkPreview.Kind.WEBSITE))
        assertEquals(bare, found(watch, """{"title":"- YouTube","image":null,"type":"website"}"""))
        assertEquals("the proxy failed", bare, found("https://youtu.be/CVvJp3d8xGQ?t=10", null))
        val described = LinkPreview("ZHU - Faded", "https://i.ytimg.com/vi/CVvJp3d8xGQ/max.jpg", LinkPreview.Kind.WEBSITE)
        assertEquals(LinkPreviewOutcome.Found(described), found(watch, """{"title":"${described.title}","image":"${described.imageUrl}"}"""))
        val elsewhere = "https://example.com/watch?v=CVvJp3d8xGQ"
        assertEquals("- YouTube", title(found(elsewhere, """{"title":"- YouTube"}""")))
        assertEquals(LinkPreviewOutcome.Unavailable, found(elsewhere, null))
        for (title in listOf("", "- YouTube", "YouTube", " — YouTube ", "youtube")) assertTrue(title, LinkPreviewOutcome.isPlaceholderTitle(title))
        for (title in listOf("ZHU - Faded", "YouTube Rewind", "Best of - YouTube Music")) assertFalse(title, LinkPreviewOutcome.isPlaceholderTitle(title))
    }

    // What is remembered

    @Test
    fun anAnswerIsKeptAnHourAndAFailureAMinute() = runTest {
        var answer: String? = null
        val previews = backgroundScope.previews(proxy { answer })
        val link = url("https://example.com/a")
        assertNull("nothing is known before", previews.cached(link))
        assertEquals(LinkPreviewOutcome.Unavailable, previews.load(link))
        answer = """{"title":"Back"}"""
        clock += 59_000
        assertEquals(LinkPreviewOutcome.Unavailable, previews.load(link))
        assertEquals(1, asked.size)
        clock += 2_000
        assertEquals("Back", title(previews.load(link)))
        assertEquals(2, asked.size)
        clock += 60 * 60 * 1000L - 1_000
        assertEquals("a card reads it while it is drawn", "Back", title(previews.cached(link)))
        previews.load(link)
        assertEquals(2, asked.size)
        clock += 2_000
        assertNull(previews.cached(link))
        previews.load(link)
        assertEquals(3, asked.size)
    }

    @Test
    fun onlySoManyAreKeptAndTheOneUsedLongestAgoGoesFirst() = runTest {
        val previews = backgroundScope.previews(proxy { """{"title":"T"}""" }, capacity = 2)
        val (a, b, c) = listOf("a", "b", "c").map { url("https://example.com/$it") }
        for (link in listOf(a, b, a, c)) previews.load(link)
        assertEquals(3, asked.size)
        assertNotNull(previews.cached(a))
        assertNotNull(previews.cached(c))
        assertNull(previews.cached(b))
    }

    @Test
    fun cardsOfOneLinkShareARequestWhichOutlivesOneThatLeaves() = runTest {
        val gate = CountDownLatch(1)
        val previews = backgroundScope.previews(proxy { """{"title":"T"}""".also { gate.await(10, TimeUnit.SECONDS) } })
        val cards = List(8) { async(start = CoroutineStart.UNDISPATCHED) { previews.load(url("https://example.com/a")) } }
        testScheduler.runCurrent()
        cards.first().cancel()
        gate.countDown()
        assertEquals(List(7) { "T" }, cards.drop(1).awaitAll().map(::title))
        assertTrue(cards.first().isCancelled)
        assertEquals(1, asked.size)
    }

    @Test
    fun atASignOutEverythingIsForgottenAndWhatRunsIsNeitherShownNorKept() = runTest {
        var gate = CountDownLatch(0)
        val previews = backgroundScope.previews(proxy { """{"title":"T"}""".also { gate.await(10, TimeUnit.SECONDS) } })
        val (known, running) = listOf("a", "b").map { url("https://example.com/$it") }
        previews.load(known)
        previews.lostPicture("https://pictures.example/a.png")
        gate = CountDownLatch(1)
        val card = async(start = CoroutineStart.UNDISPATCHED) { previews.load(running) }
        testScheduler.runCurrent()
        previews.removeAll()
        gate.countDown()
        assertEquals(LinkPreviewOutcome.Unavailable, card.await())
        assertNull(previews.cached(known))
        assertNull(previews.cached(running))
        assertFalse(previews.isPictureLost("https://pictures.example/a.png"))
        val before = asked.size
        assertEquals(LinkPreviewOutcome.Unavailable, previews.load(known))
        assertEquals("nothing is asked for until the next login", before, asked.size)
        previews.open()
        assertEquals("T", title(previews.load(known)))
    }

    @Test
    fun aPictureThatCouldNotBeHadIsLeftOutForAMinute() = runTest {
        val previews = backgroundScope.previews(proxy { null })
        val address = "https://pictures.example/a.png"
        assertFalse(previews.isPictureLost(address))
        previews.lostPicture(address)
        assertTrue(previews.isPictureLost(address))
        clock += 61_000
        assertFalse(previews.isPictureLost(address))
    }
}
