package app.pubky.support

import app.pubky.signup.HomegateRequest
import app.pubky.signup.HomegateResponse
import app.pubky.signup.HomegateTransport
import app.pubky.signup.OkHttpHomegateTransport
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.SocketEffect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.TimeUnit

/** iOS's `SupportServiceTests`, and what really leaves the device, against a server on this machine. Nothing here knows the real desk but by name. */
class SupportServiceTest {
    private class Desk(private val answer: () -> HomegateResponse) : HomegateTransport {
        val requests = mutableListOf<HomegateRequest>()

        override suspend fun execute(request: HomegateRequest): HomegateResponse {
            requests += request
            return answer()
        }
    }

    private fun outcome(status: Int, body: String) = runBlocking { feedback(SupportService(Desk { HomegateResponse(status, body.encodeToByteArray()) })) }

    private suspend fun feedback(service: SupportService) = service.sendFeedback("viewerpubky", COMMENT, "Satoshi")

    @Test
    fun feedbackGoesToTheWebAppsRoute() {
        val desk = Desk { HomegateResponse(200, byteArrayOf()) }
        assertEquals(SupportOutcome.Sent, runBlocking { feedback(SupportService(desk)) })
        assertEquals("https://pubky.app/api/feedback", desk.requests.single().url)
    }

    @Test
    fun itIsOnePostOfWebsFieldsAndNothingElse() {
        MockWebServer().use { server ->
            server.start()
            val service = SupportService(OkHttpHomegateTransport(timeoutSeconds = 2), server.url("").toString().trimEnd('/'))
            repeat(2) { server.enqueue(MockResponse.Builder().addHeader("Set-Cookie", "a=b").body("""{"message":"Success"}""").build()) }
            repeat(2) { assertEquals(SupportOutcome.Sent, runBlocking { feedback(service) }) }
            repeat(2) {
                val request = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS))
                assertEquals("POST", request.method)
                assertEquals("/api/feedback", request.target)
                assertEquals("application/json", request.headers["Content-Type"])
                // OkHttp's own beside it: no cookie of the answer before, no credential, nothing about the app.
                assertEquals(setOf("accept-encoding", "connection", "content-length", "content-type", "host", "user-agent"), request.headers.names().map { it.lowercase() }.toSet())
                assertTrue(request.headers["User-Agent"].orEmpty().startsWith("okhttp/"))
                assertEquals("""{"pubky":"viewerpubky","comment":"\"Love\" it 👍\nü","name":"Satoshi"}""", request.body?.utf8())
            }
        }
    }

    @Test
    fun aReportGoesToARouteOfItsOwnWithWebsFields() {
        val desk = Desk { HomegateResponse(200, byteArrayOf()) }
        assertEquals(SupportOutcome.Sent, runBlocking { SupportService(desk).sendReport("viewerpubky", POST_URL, ReportIssue.HATE_SPEECH, COMMENT, "Satoshi") })
        val request = desk.requests.single()
        assertEquals("POST" to "https://pubky.app/api/report", request.method to request.url)
        assertEquals(
            """{"pubky":"viewerpubky","postUrl":"$POST_URL","issueType":"hate-speech","reason":"\"Love\" it 👍\nü","name":"Satoshi"}""",
            request.body?.decodeToString(),
        )
    }

    @Test
    fun aMessageThatGoesWrongReachesTheServerOnce() {
        val troubles = mapOf(
            "503" to MockResponse.Builder().code(503).addHeader("Retry-After", "0"),
            "308" to MockResponse.Builder().code(308).addHeader("Location", "/api/feedback"),
            "302" to MockResponse.Builder().code(302).addHeader("Location", "/elsewhere"),
            "lost" to MockResponse.Builder().onResponseStart(SocketEffect.ShutdownConnection),
            "too late" to MockResponse.Builder().onResponseStart(SocketEffect.Stall),
        )
        for ((name, trouble) in troubles) {
            MockWebServer().use { server ->
                server.start()
                server.enqueue(trouble.build())
                // What a second request would be answered.
                server.enqueue(MockResponse.Builder().build())
                val service = SupportService(OkHttpHomegateTransport(timeoutSeconds = 1), server.url("").toString().trimEnd('/'))
                val outcome = runBlocking { feedback(service) }
                assertEquals(name, 1, server.requestCount)
                val status = name.toIntOrNull()
                if (status == null) assertTrue(name, outcome is SupportOutcome.NoAnswer) else assertEquals(status, (outcome as SupportOutcome.RefusedWithout).status)
            }
        }
    }

    @Test
    fun any2xxIsSent() {
        for ((status, body) in listOf(200 to """{"message":"Success"}""", 204 to "", 299 to """{"error":"not one"}""")) {
            assertEquals("$status", SupportOutcome.Sent, outcome(status, body))
        }
    }

    @Test
    fun aRefusalSaysWhatTheRouteSaid() {
        val refusal = """{"error":"Missing required Chatwoot environment variables"}"""
        assertEquals("Missing required Chatwoot environment variables", (outcome(500, refusal) as SupportOutcome.Refused).message)
    }

    @Test
    fun aRefusalWithoutAMessageSaysTheStatus() {
        for ((status, body) in listOf(502 to "<html><body>Bad Gateway</body></html>", 500 to """{"error":""}""", 400 to """{"error":5}""", 422 to """["error"]""", 404 to "")) {
            assertEquals(body, status, (outcome(status, body) as SupportOutcome.RefusedWithout).status)
        }
    }

    @Test
    fun noAnswerIsToldApart() {
        assertTrue(runBlocking { feedback(SupportService(Desk { throw IOException("no route to host") })) } is SupportOutcome.NoAnswer)
    }

    private companion object {
        const val POST_URL = "https://pubky.app/post/authorpubky/0035QM0D00001"
        const val COMMENT = "\"Love\" it 👍\nü"
    }
}
