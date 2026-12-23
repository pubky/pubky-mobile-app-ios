package app.pubky.media

import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

class MediaHttpTest {
    private val server = MockWebServer()
    private val client = MediaHttp.client()

    @Before
    fun start() = server.start()

    @After
    fun stop() = server.close()

    private fun get(vararg headers: Pair<String, String>): Int {
        val request = Request.Builder().url(server.url("/a"))
        for ((name, value) in headers) request.header(name, value)
        return client.newCall(request.build()).execute().use { it.code }
    }

    @Test
    fun aRequestForAPartCarriesNoCookieCredentialOrReferer() {
        repeat(2) { server.enqueue(MockResponse.Builder().code(206).addHeader("Set-Cookie", "id=1; Path=/").body("part").build()) }
        assertEquals(206, get())
        assertEquals(206, get("Range" to "bytes=5-", "Cookie" to "id=2", "Authorization" to "Bearer x", "Referer" to "https://pubky.example/post"))
        server.takeRequest()
        val sent = server.takeRequest().headers
        for (name in listOf("Cookie", "Authorization", "Referer")) assertNull(name, sent[name])
        assertEquals("bytes=5-", sent["Range"])
    }

    /** The player takes any answer but a success for a failure. */
    @Test
    fun aRedirectIsNotFollowed() {
        server.enqueue(MockResponse.Builder().code(302).addHeader("Location", server.url("/elsewhere").toString()).build())
        assertEquals(302, get())
        assertEquals(1, server.requestCount)
    }
}
