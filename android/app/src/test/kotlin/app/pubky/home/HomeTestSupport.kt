package app.pubky.home

import app.pubky.nexus.Fixtures
import app.pubky.nexus.NexusHttpRequest
import app.pubky.nexus.NexusHttpResponse
import app.pubky.nexus.NexusTransport
import app.pubky.nexus.bodyStrings
import app.pubky.nexus.notFound
import app.pubky.nexus.ok
import app.pubky.nexus.path
import app.pubky.nexus.query
import kotlinx.coroutines.CompletableDeferred
import java.io.IOException

/** The author of every post the fake feeds answer with; the viewer is [Fixtures.VIEWER]. */
internal const val AUTHOR = Fixtures.AUTHOR_A

/** Ten posts `<prefix>0…9`, newest first from [base] one millisecond apart: one Nexus page. */
internal fun page(prefix: String, base: Long, count: Int = 10, ids: IntRange = 0 until count): String =
    ids.joinToString(",", "[", "]") { index -> Fixtures.postJson(AUTHOR, "$prefix$index", base - index, "$prefix $index") }

/** The composite ids [page] gives. */
internal fun ids(prefix: String, range: IntRange = 0 until 10): List<String> = range.map { "$AUTHOR:$prefix$it" }

/** A request for a page after the first: it carries a cursor (`start`) or an offset (`skip`). */
internal fun NexusHttpRequest.isOlderPage(): Boolean =
    path == "/v1/stream/posts" && query.orEmpty().split('&').any { it.startsWith("start=") || it.startsWith("skip=") }

internal fun NexusHttpRequest.isFirstPage(): Boolean = path == "/v1/stream/posts" && !isOlderPage()

internal fun NexusHttpRequest.queryValue(name: String): String? =
    query.orEmpty().split('&').firstOrNull { it.startsWith("$name=") }?.substringAfter('=')

/** What the fake answers a stream request with: a body, or a failure as a dropped connection gives. */
internal sealed interface Answer {
    class Body(val json: String) : Answer

    data object Failure : Answer
}

/**
 * A Nexus for the state holder's tests, like the iPhone app's `FakeHTTPClient`: first pages and older pages are
 * answered by [firstPage] and [olderPage] (each given its own 1-based request count), every author by `users/by_ids`.
 * [hold] parks the matching requests until [releaseHeld], so a test can stage what happens while one is out.
 * Everything runs on the test's one thread, so nothing here needs locking.
 */
internal class FakeNexus(
    var firstPage: (Int) -> Answer = { Answer.Body(page("NEW", 3_000_000)) },
    var olderPage: (Int, NexusHttpRequest) -> Answer = { _, _ -> Answer.Body(page("OLD", 1_000_000)) },
) : NexusTransport {
    /** Asked first, once the request is let go: the answer for this stream request, or null for [firstPage] or [olderPage]. */
    var stream: (NexusHttpRequest) -> Answer? = { null }
    /** The answer for posts asked for by these ids; null answers nothing is there. */
    var postsById: ((List<String>) -> Answer)? = null
    /** Answers 0.x files asked for by their addresses: it has none of them. */
    var knowsFiles = false
    val requests = mutableListOf<NexusHttpRequest>()
    private var holding: ((NexusHttpRequest) -> Boolean)? = null
    private val held = mutableListOf<CompletableDeferred<Unit>>()
    private var firstPages = 0
    private var olderPages = 0

    val heldCount: Int get() = held.count { !it.isCompleted }

    val olderPageRequests: List<NexusHttpRequest> get() = requests.filter { it.isOlderPage() }

    val firstPageRequests: List<NexusHttpRequest> get() = requests.filter { it.isFirstPage() }

    fun hold(matching: (NexusHttpRequest) -> Boolean) {
        holding = matching
    }

    /** Lets every parked request go, and parks no more. */
    fun releaseHeld() {
        holding = null
        held.forEach { it.complete(Unit) }
    }

    override suspend fun execute(request: NexusHttpRequest): NexusHttpResponse {
        requests += request
        if (holding?.invoke(request) == true) {
            val gate = CompletableDeferred<Unit>()
            held += gate
            gate.await()
        }
        return when (request.path) {
            "/v1/stream/posts" -> {
                val answer = stream(request) ?: if (request.isOlderPage()) olderPage(++olderPages, request) else firstPage(++firstPages)
                when (answer) {
                    is Answer.Body -> ok(answer.json)
                    Answer.Failure -> throw IOException("no route to host")
                }
            }
            "/v1/stream/posts/by_ids" -> when (val answer = postsById?.invoke(request.bodyStrings("post_ids"))) {
                is Answer.Body -> ok(answer.json)
                Answer.Failure -> throw IOException("no route to host")
                null -> notFound
            }
            "/v1/stream/users/by_ids" ->
                ok(request.bodyStrings("user_ids").joinToString(",", "[", "]") { Fixtures.userJson(it, "Author ${it.take(4)}") })
            "/v0/files/by_ids" -> if (knowsFiles) ok("[]") else notFound
            else -> notFound
        }
    }
}
