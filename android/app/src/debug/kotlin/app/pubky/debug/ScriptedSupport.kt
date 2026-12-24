package app.pubky.debug

import app.pubky.signup.HomegateRequest
import app.pubky.signup.HomegateResponse
import app.pubky.signup.HomegateTransport
import app.pubky.support.SupportService
import kotlinx.coroutines.delay
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pubky's support desk for every made-up account, iOS's `SupportFixtures`: it takes what is sent to it in this process and passes nothing on. The first
 * [toRefuse] messages are refused with the route's own words. Its [service] names a host that never resolves, too, so that no mistake here can
 * reach the real desk.
 */
class ScriptedSupport(private val latencyMillis: Long = 600) : HomegateTransport {
    val toRefuse = AtomicInteger(0)

    /** Each message, in order, whatever came of it. */
    val received: MutableList<Message> = Collections.synchronizedList(mutableListOf())

    val service = SupportService(this, webUrl = "https://synthetic-web.invalid")

    override suspend fun execute(request: HomegateRequest): HomegateResponse {
        received += Message(request.url, request.body?.decodeToString().orEmpty())
        delay(latencyMillis)
        val refuses = toRefuse.getAndUpdate { maxOf(it - 1, 0) } > 0
        return if (refuses) HomegateResponse(500, REFUSAL.encodeToByteArray()) else HomegateResponse(200, """{"message":"Success"}""".encodeToByteArray())
    }

    /** Prints nothing of who wrote what, as a failing test puts it in the log. */
    data class Message(val url: String, val body: String) {
        override fun toString(): String = "Message(<redacted>)"
    }

    private companion object {
        const val REFUSAL = """{"error":"The synthetic desk refuses this message."}"""
    }
}
