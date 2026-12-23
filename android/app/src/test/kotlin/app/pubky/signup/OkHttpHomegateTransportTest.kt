package app.pubky.signup

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.SocketEffect
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * What really leaves the device, against a local server: never a second send or check, whatever the first one met. OkHttp
 * repeats a request by itself for several of these.
 */
class OkHttpHomegateTransportTest {
    private val server = MockWebServer()
    private val service by lazy { HomegateService(OkHttpHomegateTransport(timeoutSeconds = 2), server.url("").toString().trimEnd('/')) }

    @Before
    fun start() = server.start()

    @After
    fun stop() = server.close()

    @Test
    fun aSendCarriesTheNumberAndNoCookieOfAnEarlierAnswer() {
        repeat(2) { server.enqueue(MockResponse.Builder().addHeader("Set-Cookie", "a=b").build()) }
        repeat(2) { assertEquals(SendCodeOutcome.SENT, runBlocking { service.sendCode(NUMBER) }) }
        repeat(2) {
            val request = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS))
            assertEquals("POST", request.method)
            assertEquals("/sms_verification/send_code", request.target)
            assertEquals("application/json", request.headers["Content-Type"])
            assertNull(request.headers["Cookie"])
            assertEquals("""{"phoneNumber":"$NUMBER"}""", request.body?.utf8())
        }
    }

    @Test
    fun aValidCodeIsReadFromTheAnswer() {
        server.enqueue(MockResponse.Builder().body(FakeHomegate.valid()).build())
        assertEquals(ValidateCodeOutcome.Valid(SIGNUP_CODE), runBlocking { service.validateCode(SMS_CODE, NUMBER) })
    }

    @Test
    fun aSendOrACheckThatGoesWrongReachesTheServerOnce() {
        val troubles = mapOf(
            "503, try again at once" to MockResponse.Builder().code(503).addHeader("Retry-After", "0"),
            "408" to MockResponse.Builder().code(408),
            "307 to itself" to MockResponse.Builder().code(307).addHeader("Location", "/sms_verification/send_code"),
            "302" to MockResponse.Builder().code(302).addHeader("Location", "/elsewhere"),
            "401" to MockResponse.Builder().code(401).addHeader("WWW-Authenticate", "Basic"),
            "421" to MockResponse.Builder().code(421),
            "a connection lost after the request" to MockResponse.Builder().onResponseStart(SocketEffect.ShutdownConnection),
            "no answer in time" to MockResponse.Builder().onResponseStart(SocketEffect.Stall),
        )
        for ((name, trouble) in troubles) {
            for (call in listOf<suspend () -> Any>({ service.sendCode(NUMBER) }, { service.validateCode(SMS_CODE, NUMBER) })) {
                val before = server.requestCount
                server.enqueue(MockResponse.Builder().build())
                server.enqueue(trouble.build())
                // A good call first: what follows might go over a connection that was kept.
                runBlocking { service.smsAvailability() }
                val outcome = runBlocking { call() }
                assertEquals("$name: requests", 2, server.requestCount - before)
                val expected = if (outcome is SendCodeOutcome) {
                    if (name.startsWith("a connection") || name.startsWith("no answer")) SendCodeOutcome.UNREACHABLE else SendCodeOutcome.FAILED
                } else {
                    ValidateCodeOutcome.Failed
                }
                assertEquals(name, expected, outcome)
            }
        }
    }

    @Test
    fun aCancelledCallEndsAtOnce() = runBlocking {
        server.enqueue(MockResponse.Builder().onResponseStart(SocketEffect.Stall).build())
        val call = async(start = CoroutineStart.UNDISPATCHED) { service.sendCode(NUMBER) }
        assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
        call.cancelAndJoin()
        assertEquals(true, call.isCancelled)
    }
}
