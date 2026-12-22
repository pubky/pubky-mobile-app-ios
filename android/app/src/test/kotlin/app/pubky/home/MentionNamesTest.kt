package app.pubky.home

import app.pubky.nexus.Fixtures
import app.pubky.nexus.NexusCache
import app.pubky.nexus.NexusClient
import app.pubky.nexus.NexusConfiguration
import app.pubky.nexus.NexusEndpoints
import app.pubky.nexus.CrateRulesV1MediaNames
import app.pubky.nexus.NexusHttpRequest
import app.pubky.nexus.NexusHttpResponse
import app.pubky.nexus.NexusPolicy
import app.pubky.nexus.NexusReader
import app.pubky.nexus.NexusRepository
import app.pubky.nexus.NexusTransport
import app.pubky.nexus.bodyStrings
import app.pubky.nexus.ok
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.util.Collections
import java.util.concurrent.Executors
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext

private const val ALICE = Fixtures.AUTHOR_A
private const val BOB = Fixtures.AUTHOR_B
private const val CAROL = Fixtures.AUTHOR_C

/** iOS's `MentionNamesTests`, through the real repository and cache. The viewer's saved name waits for sign-in (M3). */
class MentionNamesTest {
    @get:Rule
    val folder = TemporaryFolder()

    /** Nexus answering `users/by_ids` from [names], recording each request's ids. */
    private class NameServer(names: Map<String, String>) : NexusTransport {
        val names = Collections.synchronizedMap(HashMap(names))
        val calls: MutableList<List<String>> = Collections.synchronizedList(mutableListOf())

        @Volatile var failing = false

        /** Thrown by the next request, once: a cancellation that is not the asking scope's own, as a timeout inside is. */
        @Volatile var cancellation: CancellationException? = null

        /** While set, a request waits for [gate] after completing [arrived]. */
        @Volatile var gate: CompletableDeferred<Unit>? = null
        val arrived = CompletableDeferred<Unit>()

        override suspend fun execute(request: NexusHttpRequest): NexusHttpResponse {
            val ids = request.bodyStrings("user_ids")
            calls += ids
            arrived.complete(Unit)
            gate?.await()
            cancellation?.let {
                cancellation = null
                throw it
            }
            if (failing) throw IOException("no route to host")
            return ok(ids.mapNotNull { id -> names[id]?.let { Fixtures.userJson(id, it) } }.joinToString(",", "[", "]"))
        }
    }

    /** One clock for the names and the repository's cache, which apply the same lifetime. */
    @Volatile private var clock = 1_800_000_000_000L

    /** The one thread the names are used on, as the app uses them on the main thread. */
    private val main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val scope = CoroutineScope(main + Job())

    @After
    fun close() {
        scope.cancel()
        main.close()
    }

    /** Thrown by the cache's clock when the next answer is stored, once: outside what [NexusClient] turns into its own. */
    @Volatile private var storeFailure: RuntimeException? = null

    private fun cacheClock(): Long {
        storeFailure?.let {
            storeFailure = null
            throw it
        }
        return clock
    }

    private lateinit var cache: NexusCache

    private fun store(server: NameServer): MentionNames {
        cache = NexusCache(folder.newFolder(), now = ::cacheClock)
        val repository = NexusRepository(
            client = NexusClient(server),
            endpoints = NexusEndpoints(NexusConfiguration("https://nexus.invalid", "https://nexus.invalid/static")),
            v1MediaNames = CrateRulesV1MediaNames,
            cache = cache,
        )
        return MentionNames(NexusReader(Fixtures.VIEWER, repository), scope, now = { clock })
    }

    private suspend fun MentionNames.ask(vararg pubkys: String) = withContext(main) { request(pubkys.toList()) }

    /** Until every lookup asked for has finished. */
    private suspend fun idle() = withContext(main) { scope.coroutineContext.job.children.forEach { it.join() } }

    private fun test(block: suspend () -> Unit) = runBlocking(Dispatchers.Default) { withTimeout(10_000) { block() } }

    @Test
    fun requestsInTheSameMomentShareOneCall() = test {
        val server = NameServer(mapOf(ALICE to "Alice", BOB to "Bob"))
        val store = store(server)
        withContext(main) {
            store.request(listOf(ALICE))
            store.request(listOf(BOB, ALICE))
        }
        idle()
        assertEquals(listOf(listOf(ALICE, BOB)), server.calls.map { it.sorted() })
        assertEquals(mapOf(ALICE to "Alice", BOB to "Bob"), store.names.value)
    }

    @Test
    fun aLookedUpPubkyNamedOrNotIsNotAskedForAgainWithinTheLifetime() = test {
        val server = NameServer(mapOf(ALICE to "Alice", BOB to ""))
        val store = store(server)
        store.ask(ALICE, BOB, CAROL)
        idle()
        assertEquals("a nameless or unknown profile has no entry", mapOf(ALICE to "Alice"), store.names.value)
        clock += NexusPolicy.USER_TTL.inWholeMilliseconds - 1
        store.ask(ALICE, BOB, CAROL)
        idle()
        assertEquals(1, server.calls.size)
    }

    @Test
    fun afterTheLifetimeAPubkyIsAskedForAgainAndCanGainOrLoseItsName() = test {
        val server = NameServer(mapOf(ALICE to "Alice", BOB to "Bob"))
        val store = store(server)
        store.ask(ALICE, BOB, CAROL)
        idle()
        server.names[ALICE] = ""
        server.names.remove(BOB)
        server.names[CAROL] = "Carol"
        clock += NexusPolicy.USER_TTL.inWholeMilliseconds + 1
        store.ask(ALICE, BOB, CAROL)
        idle()
        assertEquals(2, server.calls.size)
        assertEquals(mapOf(CAROL to "Carol"), store.names.value)
    }

    @Test
    fun aFailedLookupIsAskedForAgainNextTime() = test {
        val server = NameServer(mapOf(ALICE to "Alice"))
        server.failing = true
        val store = store(server)
        store.ask(ALICE)
        idle()
        assertEquals(emptyMap<String, String>(), store.names.value)
        server.failing = false
        store.ask(ALICE)
        idle()
        assertEquals(2, server.calls.size)
        assertEquals(mapOf(ALICE to "Alice"), store.names.value)
    }

    @Test
    fun anUnexpectedFailureLosesNeitherItsPubkysNorTheBatchesAfterIt() = test {
        val server = NameServer(mapOf(ALICE to "Alice", BOB to "Bob"))
        val gate = CompletableDeferred<Unit>()
        server.gate = gate
        storeFailure = IllegalStateException("not a Nexus failure")
        val store = store(server)
        store.ask(ALICE)
        server.arrived.await()
        store.ask(BOB)
        gate.complete(Unit)
        idle()
        assertEquals("the queued batch went out", mapOf(BOB to "Bob"), store.names.value)
        store.ask(ALICE, BOB)
        idle()
        assertEquals(listOf(listOf(ALICE), listOf(BOB), listOf(ALICE)), server.calls)
        assertEquals(mapOf(ALICE to "Alice", BOB to "Bob"), store.names.value)
    }

    @Test
    fun aCancellationThatIsNotTheScopesOwnLeavesTheQueuedLookupToGoOut() = test {
        val server = NameServer(mapOf(ALICE to "Alice", BOB to "Bob"))
        val gate = CompletableDeferred<Unit>()
        server.gate = gate
        server.cancellation = CancellationException("a timeout inside the transport")
        val store = store(server)
        store.ask(ALICE)
        server.arrived.await()
        store.ask(BOB)
        gate.complete(Unit)
        idle()
        assertEquals("the queued lookup went out", mapOf(BOB to "Bob"), store.names.value)
        store.ask(ALICE, BOB)
        idle()
        assertEquals(listOf(listOf(ALICE), listOf(BOB), listOf(ALICE)), server.calls)
    }

    @Test
    fun aCancellationThatIsNotTheScopesOwnLeavesTheNextChunkToGoOut() = test {
        val pubkys = (0..100).map { "x".repeat(49) + it.toString().padStart(3, '0') }
        val server = NameServer(pubkys.associateWith { "User" })
        server.cancellation = CancellationException("a timeout inside the transport")
        val store = store(server)
        store.ask(*pubkys.toTypedArray())
        idle()
        assertEquals("the second chunk went out", setOf(pubkys.last()), store.names.value.keys)
        store.ask(*pubkys.toTypedArray())
        idle()
        assertEquals("only the first is asked for again", listOf(100, 1, 100), server.calls.map { it.size })
        assertEquals(101, store.names.value.size)
    }

    @Test
    fun pubkysAskedForDuringALookupGoOutOnceAfterIt() = test {
        val server = NameServer(mapOf(ALICE to "Alice", BOB to "Bob"))
        val gate = CompletableDeferred<Unit>()
        server.gate = gate
        val store = store(server)
        store.ask(ALICE)
        server.arrived.await()
        store.ask(ALICE, BOB)
        store.ask(BOB)
        gate.complete(Unit)
        idle()
        assertEquals(listOf(listOf(ALICE), listOf(BOB)), server.calls)
        assertEquals(mapOf(ALICE to "Alice", BOB to "Bob"), store.names.value)
    }

    @Test
    fun moreThanOneHundredPubkysGoOutInChunks() = test {
        val pubkys = (0..100).map { "x".repeat(49) + it.toString().padStart(3, '0') }
        val server = NameServer(pubkys.associateWith { "User" })
        val store = store(server)
        store.ask(*pubkys.toTypedArray())
        idle()
        assertEquals(listOf(100, 1), server.calls.map { it.size })
        assertEquals(101, store.names.value.size)
    }

    /** Not an iOS case: an answer that lands after another account took the cache is neither shown nor stored. */
    @Test
    fun anAnswerAfterTheAccountChangedIsDropped() = test {
        val server = NameServer(mapOf(ALICE to "Alice"))
        val gate = CompletableDeferred<Unit>()
        server.gate = gate
        val store = store(server)
        store.ask(ALICE)
        server.arrived.await()
        cache.activate(CAROL)
        gate.complete(Unit)
        idle()
        assertEquals(emptyMap<String, String>(), store.names.value)
        val next = NexusRepository(NexusClient(server), NexusEndpoints(NexusConfiguration("https://nexus.invalid", "https://nexus.invalid/static")), CrateRulesV1MediaNames, cache)
        next.fetchUserDetails(listOf(ALICE), CAROL)
        assertEquals("nothing was cached for the next account", 2, server.calls.size)
    }
}
