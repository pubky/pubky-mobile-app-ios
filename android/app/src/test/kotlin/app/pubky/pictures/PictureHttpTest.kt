package app.pubky.pictures

import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

class PictureHttpTest {
    private val server = MockWebServer()
    private val client = PictureHttp.client()

    @Before
    fun start() = server.start()

    @After
    fun stop() = server.close()

    private fun get(path: String, vararg headers: Pair<String, String>): String {
        val request = Request.Builder().url(server.url(path))
        for ((name, value) in headers) request.header(name, value)
        return client.newCall(request.build()).execute().use { it.body.string() }
    }

    @Test
    fun aRequestCarriesNoCookieCredentialOrRefererEvenAfterACookieWasOffered() {
        server.enqueue(MockResponse.Builder().addHeader("Set-Cookie", "id=1; Path=/").body("one").build())
        server.enqueue(MockResponse.Builder().body("two").build())
        assertEquals("one", get("/a"))
        assertEquals("two", get("/b", "Cookie" to "id=2", "Authorization" to "Bearer x", "Referer" to "https://pubky.example/post"))
        repeat(2) {
            val sent = server.takeRequest().headers
            for (name in listOf("Cookie", "Authorization", "Referer")) assertNull(name, sent[name])
            assertEquals("image/*", sent["Accept"])
        }
    }

    @Test
    fun aRedirectIsNotFollowed() {
        server.enqueue(MockResponse.Builder().code(302).addHeader("Location", server.url("/elsewhere").toString()).build())
        server.enqueue(MockResponse.Builder().body("elsewhere").build())
        assertTrue(runCatching { get("/a") }.exceptionOrNull() is IOException)
        assertEquals(1, server.requestCount)
    }

    /** Coil would keep a 404 on disk and answer with it from then on: it must never see one. */
    @Test
    fun anyAnswerButTwoHundredIsAFailure() {
        for (code in listOf(204, 304, 404, 410, 503)) {
            server.enqueue(MockResponse.Builder().code(code).build())
            assertTrue("$code", runCatching { get("/a") }.exceptionOrNull() is IOException)
        }
    }
}
