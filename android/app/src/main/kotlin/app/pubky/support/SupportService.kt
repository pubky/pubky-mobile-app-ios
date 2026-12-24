package app.pubky.support

import app.pubky.session.decodeRecord
import app.pubky.session.string
import app.pubky.signup.HomegateRequest
import app.pubky.signup.HomegateTransport
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException

/** What became of a message to Pubky's support desk. */
sealed interface SupportOutcome {
    data object Sent : SupportOutcome

    /** Not taken, or not known to be. No two are equal: the same one again is told again. */
    sealed interface Failed : SupportOutcome

    /** In the route's own words. */
    class Refused(val message: String) : Failed

    /** The route said nothing but its [status]. */
    class RefusedWithout(val status: Int) : Failed

    /** Lost on the way there or back: the message may have arrived all the same. */
    class NoAnswer : Failed

    /** The viewer's name is not known, so nothing was sent. */
    class NoName : Failed
}

/**
 * iOS `SupportService`: messages to Pubky's support desk through the web app's own routes, which hold its credential. One POST each, without
 * a session or a cookie, and never a second one: [http] is the client Homegate's sends go through, which neither repeats a request nor
 * follows a redirect. Whatever is sent lands on somebody's desk, so only [app.pubky.account.RealAccount] has one over the network.
 */
class SupportService(private val http: HomegateTransport, private val webUrl: String = WEB_URL) {
    /** The body has web's keys. */
    suspend fun sendFeedback(pubky: String, comment: String, name: String): SupportOutcome = post(
        "feedback",
        buildJsonObject {
            put("pubky", pubky)
            put("comment", comment)
            put("name", name)
        },
    )

    /** [postUrl] is what the "More" menu copies, the post's page on the web. */
    suspend fun sendReport(pubky: String, postUrl: String, issue: ReportIssue, reason: String, name: String): SupportOutcome = post(
        "report",
        buildJsonObject {
            put("pubky", pubky)
            put("postUrl", postUrl)
            put("issueType", issue.id)
            put("reason", reason)
            put("name", name)
        },
    )

    private suspend fun post(route: String, body: JsonObject): SupportOutcome {
        val answer = try {
            http.execute(HomegateRequest("POST", "$webUrl/api/$route", body.toString().encodeToByteArray()))
        } catch (_: IOException) {
            return SupportOutcome.NoAnswer()
        }
        if (answer.status in 200..299) return SupportOutcome.Sent
        val said = decodeRecord(answer.body)?.string("error")
        return if (said.isNullOrEmpty()) SupportOutcome.RefusedWithout(answer.status) else SupportOutcome.Refused(said)
    }

    companion object {
        const val WEB_URL = "https://pubky.app"
    }
}
