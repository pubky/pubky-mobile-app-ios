package app.pubky.nexus

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.SocketEffect
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** [NexusClient] over [OkHttpNexusTransport] against a local MockWebServer: headers, error mapping, cancellation. */
class NexusClientTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(30)

    private val server = MockWebServer()
    private lateinit var okHttp: OkHttpClient
    private lateinit var client: NexusClient

    @Before
    fun setUp() {
        server.start()
        okHttp = OkHttpClient.Builder().readTimeout(10, TimeUnit.SECONDS).build()
        client = NexusClient(OkHttpNexusTransport(okHttp))
    }

    @After
    fun tearDown() {
        okHttp.dispatcher.cancelAll()
        server.close()
        okHttp.dispatcher.executorService.shutdown()
        okHttp.connectionPool.evictAll()
    }

    private fun url(path: String): String = server.url(path).toString()

    private fun <T> run(block: suspend () -> T): T = runBlocking { withTimeout(10_000) { block() } }

    private inline fun <reified E : Throwable> failure(noinline block: suspend () -> Unit): E {
        try {
            run(block)
        } catch (e: Throwable) {
            if (e is E) return e
            throw AssertionError("expected ${E::class.simpleName}, got $e", e)
        }
        fail("expected ${E::class.simpleName}, got a value")
        throw IllegalStateException()
    }

    @Test
    fun getSendsTheJsonAcceptHeaderAndTheUrlAsBuilt() {
        server.enqueue(MockResponse.Builder().body("[\"a\"]").build())
        val built = NexusEndpoints(NexusConfiguration(url("/").trimEnd('/'), url("/static")))
            .postStream(PostStreamQuery(StreamSource.ALL, viewerId = "v", tags = listOf("a b", "c+d", "e&f")))

        val answer = run { client.get(ListSerializer(String.serializer()), built) }

        val request = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals(listOf("a"), answer)
        assertEquals("GET", request.method)
        assertEquals("application/json", request.headers["Accept"])
        assertNull(request.headers["Content-Type"])
        assertEquals("/v1/stream/posts?source=all&viewer_id=v&sorting=timeline&tags=a%20b,c+d,e%26f&limit=10", request.target)
    }

    @Test
    fun postSendsJsonAndLeavesOutANullViewer() {
        server.enqueue(MockResponse.Builder().body("[]").build())

        run {
            client.postLossy(
                NexusUser.serializer(),
                url("/v1/stream/users/by_ids"),
                NexusUsersByIdsBody.serializer(),
                NexusUsersByIdsBody(listOf("a", "b"), viewerId = null, depth = 0),
            )
        }

        val request = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("POST", request.method)
        assertEquals("application/json", request.headers["Accept"])
        assertEquals("application/json", request.headers["Content-Type"])
        assertEquals("""{"user_ids":["a","b"],"depth":0}""", request.body!!.utf8())
    }

    @Test
    fun a404IsNotFound() {
        server.enqueue(MockResponse.Builder().code(404).build())
        failure<NexusException.NotFound> { client.get(NexusUser.serializer(), url("/v1/user/x")) }
    }

    @Test
    fun anyOtherStatusIsBadStatus() {
        for (status in listOf(500, 400, 301)) {
            server.enqueue(MockResponse.Builder().code(status).build())
            assertEquals(status, failure<NexusException.BadStatus> { client.get(NexusUser.serializer(), url("/v1/user/x")) }.status)
        }
    }

    @Test
    fun aBodyThatIsNotTheModelIsDecoding() {
        server.enqueue(MockResponse.Builder().body("""{"details":{}}""").build())
        failure<NexusException.Decoding> { client.get(NexusUser.serializer(), url("/v1/user/x")) }
        server.enqueue(MockResponse.Builder().body("not json").build())
        failure<NexusException.Decoding> { client.get(NexusUser.serializer(), url("/v1/user/x")) }
        server.enqueue(MockResponse.Builder().body("{}").build())
        failure<NexusException.Decoding> { client.getLossy(NexusUser.serializer(), url("/v1/stream/users")) }
    }

    /** Whoever logs the failure must not log what somebody wrote with it. */
    @Test
    fun aDecodingFailureQuotesNothingOfTheAnswer() {
        val secret = "made-up-words-of-somebody"
        val bodies = listOf("not json $secret", """{"details":"$secret"}""", """{"details":{"id":{"$secret":1}}}""", """{"$secret":1}""")
        for (body in bodies) {
            val failures = listOf<suspend () -> Unit>(
                { client.get(NexusUser.serializer(), url("/v1/user/x")) },
                { client.getLossy(NexusUser.serializer(), url("/v1/stream/users")) },
            ).map {
                server.enqueue(MockResponse.Builder().body(body).build())
                failure<NexusException.Decoding>(it)
            }
            for (failure in failures) {
                assertTrue(failure.detail, failure.detail.isNotBlank() && secret !in failure.detail)
                // With its causes and what they suppressed.
                assertFalse(body, secret in failure.stackTraceToString())
            }
        }
    }

    @Test
    fun aClosedConnectionIsNetwork() {
        server.enqueue(MockResponse.Builder().onRequestStart(SocketEffect.CloseSocket()).build())
        failure<NexusException.Network> { client.get(NexusUser.serializer(), url("/v1/user/x")) }
    }

    @Test
    fun anUnreachableHostIsNetwork() {
        val closed = url("/v1/user/x")
        server.close()
        failure<NexusException.Network> { client.get(NexusUser.serializer(), closed) }
    }

    @Test
    fun aServerThatStopsAnsweringTimesOutAsNetwork() {
        val impatient = NexusClient(OkHttpNexusTransport(okHttp.newBuilder().readTimeout(200, TimeUnit.MILLISECONDS).build()))
        server.enqueue(MockResponse.Builder().onResponseStart(SocketEffect.Stall).build())
        failure<NexusException.Network> { impatient.get(NexusUser.serializer(), url("/v1/user/x")) }
    }

    @Test
    fun theDefaultClientWaitsTwentySecondsOfSilence() {
        val defaults = OkHttpNexusTransport.defaultClient()
        assertEquals(20_000, defaults.connectTimeoutMillis)
        assertEquals(20_000, defaults.readTimeoutMillis)
        assertEquals(20_000, defaults.writeTimeoutMillis)
        assertEquals(0, defaults.callTimeoutMillis)
    }

    @Test
    fun aBodyThatCannotBeEncodedIsEncodingAndSendsNothing() {
        failure<NexusException.Encoding> {
            client.post(String.serializer(), url("/v1/stream/posts/by_ids"), Unencodable, "x")
        }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun cancellingTheCallerAbortsTheRequestAndStaysCancellation() {
        server.enqueue(MockResponse.Builder().onResponseStart(SocketEffect.Stall).build())
        val idle = CountDownLatch(1)

        runBlocking {
            withTimeout(10_000) {
                val request = async(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
                    client.get(NexusUser.serializer(), url("/v1/user/x"))
                }
                assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
                assertEquals(1, okHttp.dispatcher.runningCallsCount())
                okHttp.dispatcher.idleCallback = Runnable { idle.countDown() }
                request.cancel()
                try {
                    request.await()
                    fail("the request returned")
                } catch (_: CancellationException) {
                    // Expected. A NexusException (Network, say) is no CancellationException and would fail the test.
                }
                assertTrue(request.isCancelled)
            }
        }
        assertTrue("the OkHttp call ended", idle.await(5, TimeUnit.SECONDS))
        assertEquals(0, okHttp.dispatcher.runningCallsCount())
    }

    @Test
    fun aRequestCancelledByAnyoneElseIsCancelled() {
        server.enqueue(MockResponse.Builder().onResponseStart(SocketEffect.Stall).build())

        val error = runBlocking {
            withTimeout(10_000) {
                val request = async(Dispatchers.IO) {
                    runCatching { client.get(NexusUser.serializer(), url("/v1/user/x")) }.exceptionOrNull()
                }
                assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
                okHttp.dispatcher.cancelAll()
                request.await()
            }
        }

        assertTrue("got $error", error is NexusException.Cancelled)
    }

    @Test
    fun aMalformedElementIsSkippedNotFatal() {
        server.enqueue(MockResponse.Builder().body(Fixtures.text("users-by-ids.json")).build())

        val users = run { client.getLossy(NexusUser.serializer(), url("/v1/stream/users")) }

        assertEquals(listOf(Fixtures.AUTHOR_A, Fixtures.AUTHOR_B, Fixtures.AUTHOR_C, Fixtures.AUTHOR_A), users.map { it.details.id })
    }

    /** A body serializer that always fails, standing in for a value JSON cannot hold. */
    private object Unencodable : KSerializer<String> {
        override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor("Unencodable", PrimitiveKind.STRING)

        override fun serialize(encoder: Encoder, value: String) = throw SerializationException("cannot encode")

        override fun deserialize(decoder: Decoder): String = decoder.decodeString()
    }
}
