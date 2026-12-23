package app.pubky.notifications

import app.pubky.account.MainLikeDispatcher
import app.pubky.home.queryValue
import app.pubky.nexus.CrateRulesV1MediaNames
import app.pubky.nexus.Fixtures
import app.pubky.nexus.NexusCache
import app.pubky.nexus.NexusClient
import app.pubky.nexus.NexusConfiguration
import app.pubky.nexus.NexusEndpoints
import app.pubky.nexus.NexusHttpRequest
import app.pubky.nexus.NexusHttpResponse
import app.pubky.nexus.NexusPolicy
import app.pubky.nexus.NexusReader
import app.pubky.nexus.NexusRepository
import app.pubky.nexus.NexusTransport
import app.pubky.nexus.bodyStrings
import app.pubky.nexus.notFound
import app.pubky.nexus.ok
import app.pubky.nexus.path
import app.pubky.rustadapter.PublicReadException
import app.pubky.session.FakeSession
import app.pubky.session.SessionHolder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import java.io.File
import java.io.IOException

internal const val VIEWER = Fixtures.VIEWER
internal const val ACTOR = Fixtures.AUTHOR_A
internal const val PER_PAGE = NexusPolicy.NOTIFICATIONS_PER_PAGE

/** The time of the newest notification. */
internal const val NEWEST = 1_789_600_000_000L

internal const val LAST_READ_URL = "pubky://$VIEWER/priv/app.pubky/v1/last_read.json"

internal fun follow(timestamp: Long, by: String = ACTOR) = """{"timestamp":$timestamp,"body":{"type":"follow","followed_by":"$by"}}"""

internal fun mention(timestamp: Long, by: String = ACTOR) =
    """{"timestamp":$timestamp,"body":{"type":"mention","mentioned_by":"$by","post_uri":"pubky://$by/pub/social/v1/posts/P$timestamp","post_kind":"short"}}"""

/**
 * A Nexus with [total] notifications, newest first and a second apart, as the real one pages them: `start` is the newest to answer with, `end` the
 * oldest. It answers for the people asked for, and records every request.
 */
internal class NotificationNexus(var total: Int = 3) : NexusTransport {
    var entry: (Int) -> String = { follow(timestamp(it)) }

    /** The time of the newest, which a test moves on for something new. */
    var newest = NEWEST

    /** Answers a request for a page in place of the stream; null leaves it to that. */
    var page: (NexusHttpRequest) -> String? = { null }
    var isOffline = false
    var knowsPeople = true

    /** While set, a matching request waits for it. */
    var gate: CompletableDeferred<Unit>? = null
    var holds: (NexusHttpRequest) -> Boolean = { it.isPage }
    private val requests = mutableListOf<NexusHttpRequest>()

    val pages get() = requests.filter { it.isPage }

    /** Whom each request for people asked for. */
    val people get() = requests.filter { it.path == "/v1/stream/users/by_ids" }.map { it.bodyStrings("user_ids") }

    /** When each was, for a test in which some were at the same time. */
    var timestamps: (Int) -> Long = { newest - it * 1_000L }

    fun timestamp(index: Int) = timestamps(index)

    private val NexusHttpRequest.isPage get() = path == "/v1/user/$VIEWER/notifications"

    override suspend fun execute(request: NexusHttpRequest): NexusHttpResponse {
        requests += request
        val held = gate
        if (held != null && holds(request)) held.await()
        if (isOffline) throw IOException("no route to host")
        return when {
            request.isPage -> ok(page(request) ?: stream(request))
            request.path == "/v1/stream/users/by_ids" ->
                ok(request.bodyStrings("user_ids").filter { knowsPeople }.joinToString(",", "[", "]") { Fixtures.userJson(it, "Name ${it.take(4)}") })
            else -> notFound
        }
    }

    private fun stream(request: NexusHttpRequest): String {
        val start = request.queryValue("start")?.toLong() ?: Long.MAX_VALUE
        val end = request.queryValue("end")?.toLong() ?: Long.MIN_VALUE
        return (0 until total).filter { timestamp(it) in end..start }.take(checkNotNull(request.queryValue("limit")).toInt()).joinToString(",", "[", "]", transform = entry)
    }
}

/** The viewer's homeserver, which the sessions of several devices can share. */
internal class LastReadHome {
    var mark: Long? = null
    var legacy: suspend () -> String = { throw PublicReadException.NotFound() }

    fun session() = FakeSession(VIEWER).apply {
        text = { url -> if (url == LAST_READ_URL) mark?.let { """{"timestamp":$it}""" } else null }
        afterWrite = { write -> if (write.url == LAST_READ_URL) mark = Regex("\\d+").find(checkNotNull(write.text))?.value?.toLong() }
    }
}

internal val FakeSession.marksWritten: List<String?> get() = writes.map { check(it.url == LAST_READ_URL); it.text }

/** One device's login over [nexus] and [home], on the dispatcher the app has: the main thread's, immediate. */
@OptIn(ExperimentalCoroutinesApi::class)
internal class NotificationsRig(
    private val test: TestScope,
    directory: File,
    val nexus: NotificationNexus = NotificationNexus(),
    val home: LastReadHome = LastReadHome(),
) {
    private val io = StandardTestDispatcher(test.testScheduler)
    val scope = CoroutineScope(SupervisorJob() + MainLikeDispatcher(io))
    val store = LastReadStore(directory.resolve("marks"), io)
    val session = home.session()
    val holder = SessionHolder()
    val login = holder.install(session)
    val repository = NexusRepository(
        NexusClient(nexus, io), NexusEndpoints(NexusConfiguration.PRODUCTION), CrateRulesV1MediaNames, NexusCache(directory.resolve("cache"), ioDispatcher = io),
    )
    val reader = NexusReader(VIEWER, repository)
    val service = LastReadService(holder, login) { home.legacy() }
    val model = Notifications(reader, service, store.of(VIEWER), scope)
    val state get() = model.state.value
    val saved: suspend () -> Long? = { store.of(VIEWER).read() }

    fun load() {
        model.onAppear()
        test.runCurrent()
    }

    fun markSeen() {
        model.markSeen()
        test.runCurrent()
    }
}
