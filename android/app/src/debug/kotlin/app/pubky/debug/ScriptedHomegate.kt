package app.pubky.debug

import app.pubky.signup.HomegateRequest
import app.pubky.signup.HomegateResponse
import app.pubky.signup.HomegateTransport
import kotlinx.coroutines.delay
import java.io.IOException
import kotlin.time.Duration

/** What Homegate does with the scripted account's sign-up. A refused or failed send works when repeated. */
enum class ScriptedHomegate { WORKS, GEOBLOCKED, UNAVAILABLE, BLOCKED_ONCE, RATE_LIMITED_ONCE, SEND_FAILS_ONCE, SEND_UNREACHABLE_ONCE }

/**
 * Homegate played in the process: it texts nobody and reaches no network. Any valid number is sent [CODE], the only code it
 * takes, which earns a made-up invite code.
 */
class ScriptedHomegateTransport(private val script: ScriptedHomegate, private val pace: () -> Duration) : HomegateTransport {
    /** The last part of every request's address, in order: never a number or a code. */
    val calls = mutableListOf<String>()

    override suspend fun execute(request: HomegateRequest): HomegateResponse {
        val route = request.url.substringAfterLast('/')
        val isFirst = route !in calls
        calls += route
        delay(pace())
        return when (route) {
            "info" -> answer(
                when (script) {
                    ScriptedHomegate.GEOBLOCKED -> 403
                    ScriptedHomegate.UNAVAILABLE -> 503
                    else -> 200
                },
            )
            "send_code" -> answer(if (isFirst) firstSend() else 200)
            "validate_code" -> {
                val isRight = request.body?.decodeToString().orEmpty().contains("\"code\":\"$CODE\"")
                answer(200, if (isRight) """{"valid":"true","signupCode":"$INVITE"}""" else """{"valid":"false"}""")
            }
            else -> answer(404)
        }
    }

    private fun firstSend(): Int = when (script) {
        ScriptedHomegate.BLOCKED_ONCE -> 403
        ScriptedHomegate.RATE_LIMITED_ONCE -> 429
        ScriptedHomegate.SEND_FAILS_ONCE -> 500
        ScriptedHomegate.SEND_UNREACHABLE_ONCE -> throw IOException("synthetic")
        else -> 200
    }

    private fun answer(status: Int, body: String = "") = HomegateResponse(status, body.encodeToByteArray())

    companion object {
        const val CODE = "123456"
        private const val INVITE = "TEST-0000-0000"
    }
}
