package app.pubky.nexus

import app.pubky.nexus.Fixtures.AUTHOR_A
import app.pubky.nexus.Fixtures.AUTHOR_B
import app.pubky.nexus.Fixtures.AUTHOR_C
import app.pubky.nexus.Fixtures.VIEWER
import app.pubky.nexus.Fixtures.compositeId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import java.io.File
import java.io.IOException
import java.util.Collections
import kotlin.coroutines.cancellation.CancellationException

/**
 * The repository's local-first reads over a real cache directory and a fake Nexus: what each fetch stores and under
 * which key, warm and empty caches, a cold offline launch, reconnecting, account isolation, and fetches that fail, are
 * cancelled or answer late (parity row R2; iOS `NexusLayerTests`, `AccountScopeTests`).
 */
class NexusRepositoryCacheTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(30)

    @get:Rule
    val folder = TemporaryFolder()

    private val endpoints = NexusEndpoints(NexusConfiguration.PRODUCTION)
    private val filter = FeedFilter(reach = FeedReach.ALL)

    /** The injected clock, in epoch milliseconds. */
    private var now = 1_790_000_000_000

    private val postTtl = NexusPolicy.POST_TTL.inWholeMilliseconds
    private val userTtl = NexusPolicy.USER_TTL.inWholeMilliseconds

    /** A fake Nexus whose answers a test can replace, suspend or take offline; it records every request. */
    private class ScriptedTransport(var responder: suspend (NexusHttpRequest) -> NexusHttpResponse) : NexusTransport {
        val requests: MutableList<NexusHttpRequest> = Collections.synchronizedList(mutableListOf())

        override suspend fun execute(request: NexusHttpRequest): NexusHttpResponse {
            requests += request
            return responder(request)
        }

        fun paths(): List<String> = synchronized(requests) { requests.map { it.path } }

        fun requestsTo(path: String): List<NexusHttpRequest> = synchronized(requests) { requests.filter { it.path == path } }
    }

    private class App(val repository: NexusRepository, val transport: ScriptedTransport, val directory: File) {
        val cache: NexusCache get() = repository.cache
    }

    private fun fixtures(request: NexusHttpRequest): NexusHttpResponse =
        when {
            request.path.startsWith("/v1/post/") -> ok(Fixtures.bytes("post-view.json"))
            request.path == "/v1/user/$AUTHOR_A" -> ok(Fixtures.bytes("user-view.json"))
            else -> FixtureNexus()(request)
        }

    private val offline: suspend (NexusHttpRequest) -> NexusHttpResponse = { throw IOException("offline") }

    /** A launch of the app on [directory], signed in as [viewer]: a new cache, repository and transport. */
    private suspend fun launchApp(
        directory: File = folder.newFolder(),
        viewer: String = VIEWER,
        responder: suspend (NexusHttpRequest) -> NexusHttpResponse = ::fixtures,
    ): App {
        val transport = ScriptedTransport(responder)
        val cache = NexusCache(directory, now = { now })
        cache.activate(viewer)
        return App(NexusRepository(NexusClient(transport), endpoints, CrateRulesV1MediaNames, cache), transport, directory)
    }

    private fun test(block: suspend () -> Unit) = runBlocking { withTimeout(10_000) { block() } }

    private fun ownerOnly(directory: File) = assertEquals(listOf("owner"), directory.list()!!.toList())

    private suspend fun App.cachedUserDetails(pubky: String): NexusUserDetails? =
        cache.read(NexusRepository.Key.user(pubky), NexusUserDetails.serializer())?.value

    // Whose blob a file has (iOS `FileTableTests`)

    /** P1 is A's and has a file, and so has P5, B's, which P4 reposts. */
    @Test
    fun everyReadOfPostsRecordsTheViewersOwnFilesThoseOfARepostedPostIncluded() = test {
        for ((author, id) in listOf(AUTHOR_A to "0FX00000000F1", AUTHOR_B to "0FX00000000F2")) {
            val own = Fixtures.legacyFileUri(author, id)
            suspend fun App.assertKnows(isKnown: Boolean, how: String) {
                val known = listOf(AUTHOR_A to "0FX00000000F1", AUTHOR_B to "0FX00000000F2")
                    .mapNotNull { (owner, file) -> cache.blobOf(Fixtures.legacyFileUri(owner, file), cache.epoch()) }
                assertEquals(how, if (isKnown) listOf("pubky://$author/pub/pubky.app/blobs/0FX00000000Z1") else emptyList(), known)
            }

            val first = launchApp(viewer = author)
            val page = first.repository.fetchTimeline(filter, author)
            first.assertKnows(true, "fetched")

            suspend fun relaunched(read: suspend (NexusRepository) -> Unit) = launchApp(first.directory, author, offline).also {
                it.assertKnows(false, "nothing was read yet")
                read(it.repository)
            }.assertKnows(true, "cached")
            relaunched { it.cachedTimeline(filter, author) }
            val post = page.posts.first { post -> (post.attachments + post.original?.attachments.orEmpty()).any { it.uri == own } }
            first.cache.write(NexusRepository.Key.post(post.id, author), TimelinePost.serializer(), post, first.cache.epoch())
            first.cache.write(NexusRepository.Key.replies("x:y", author), TimelinePage.serializer(), page, first.cache.epoch())
            relaunched { it.cachedPost(post.id, author) }
            relaunched { it.cachedReplies("x:y", author) }
        }
    }

    // Keys

    @Test
    fun keysAreTheIPhoneAppsCharacterForCharacter() {
        val key = NexusRepository.Key
        assertEquals("timeline:all:recent:all::$VIEWER", key.timeline(filter, VIEWER))
        assertEquals(
            "timeline:$AUTHOR_A:replies:popularity:images:a,b:$VIEWER",
            key.timeline(FeedFilter(sort = FeedSort.POPULARITY, kind = FeedKind.IMAGES, tags = listOf("a", "b"), author = AUTHOR_A, authorReplies = true), VIEWER),
        )
        assertEquals("timeline:network:recent:all::$VIEWER", key.timeline(FeedFilter(), VIEWER))
        assertEquals("post:$AUTHOR_A:0FX0:$VIEWER", key.post("$AUTHOR_A:0FX0", VIEWER))
        assertEquals("post:$AUTHOR_A:0FX0:-", key.post("$AUTHOR_A:0FX0", null))
        assertEquals("replies:$AUTHOR_A:0FX0:-", key.replies("$AUTHOR_A:0FX0", null))
        assertEquals("user:$AUTHOR_A", key.user(AUTHOR_A))
        assertEquals("userview:$AUTHOR_A:$VIEWER", key.userView(AUTHOR_A, VIEWER))
        assertEquals("userview:$AUTHOR_A:-", key.userView(AUTHOR_A, null))
        assertEquals("users:followers:$AUTHOR_A:$VIEWER", key.users(UserStreamSource.FOLLOWERS, AUTHOR_A, VIEWER))
    }

    @Test
    fun aViewerNeverReadsAnotherViewersEntries() = test {
        val app = launchApp()
        val post = app.repository.fetchPost(AUTHOR_C, Fixtures.id(3), VIEWER)
        app.repository.fetchReplies(AUTHOR_C, Fixtures.id(3), VIEWER)
        app.repository.fetchUser(AUTHOR_A, VIEWER)
        app.repository.fetchTimeline(filter, VIEWER)

        assertTrue(app.repository.cachedPost(post.id, VIEWER) is LocalFirstRead.Fresh)
        assertTrue(app.repository.cachedReplies(post.id, VIEWER) is LocalFirstRead.Fresh)
        assertTrue(app.repository.cachedUser(AUTHOR_A, VIEWER) is LocalFirstRead.Fresh)
        assertTrue(app.repository.cachedTimeline(filter, VIEWER) is LocalFirstRead.Fresh)

        // Another viewer, same cache, same lifetime window.
        assertEquals(LocalFirstRead.Miss, app.repository.cachedPost(post.id, AUTHOR_B))
        assertEquals(LocalFirstRead.Miss, app.repository.cachedPost(post.id, null))
        assertEquals(LocalFirstRead.Miss, app.repository.cachedReplies(post.id, AUTHOR_B))
        assertEquals(LocalFirstRead.Miss, app.repository.cachedUser(AUTHOR_A, AUTHOR_B))
        assertEquals(LocalFirstRead.Miss, app.repository.cachedTimeline(filter, AUTHOR_B))
    }

    @Test
    fun detailsCachedForOneViewerAreSharedWithEveryViewer() = test {
        // `user:` holds public profile fields only.
        val app = launchApp()
        app.repository.fetchUser(AUTHOR_A, VIEWER)
        val requests = app.transport.requests.size

        val details = app.repository.fetchUserDetails(listOf(AUTHOR_A), AUTHOR_B)

        assertEquals("Fixture Author A", details[AUTHOR_A]?.name)
        assertEquals(requests, app.transport.requests.size)
    }

    // What each fetch stores

    @Test
    fun aTimelineFetchStoresItsFirstPageAndItsAuthors() = test {
        val app = launchApp()
        val page = app.repository.fetchTimeline(filter, VIEWER)

        assertEquals("the page reads back whole: authors, files, originals", LocalFirstRead.Fresh(page), app.repository.cachedTimeline(filter, VIEWER))
        for (author in listOf(AUTHOR_A, AUTHOR_B, AUTHOR_C)) assertNotNull(author, app.cachedUserDetails(author))
    }

    @Test
    fun aLaterPageStoresOnlyItsAuthors() = test {
        val app = launchApp()
        app.repository.fetchMoreTimeline(filter, VIEWER, before = 1790000002000, skip = 0)

        assertEquals("the first page is the resumable unit", LocalFirstRead.Miss, app.repository.cachedTimeline(filter, VIEWER))
        assertNotNull(app.cachedUserDetails(AUTHOR_A))
    }

    @Test
    fun aPostFetchStoresThePostUnderTheIdNexusGaveAndItsAuthor() = test {
        // Asked for P77, Nexus answers P3 (the fixture whatever the path).
        val app = launchApp()
        val post = app.repository.fetchPost(AUTHOR_C, Fixtures.id(77), VIEWER)

        assertEquals(compositeId(AUTHOR_C, 3), post.id)
        assertEquals(LocalFirstRead.Fresh(post), app.repository.cachedPost(compositeId(AUTHOR_C, 3), VIEWER))
        assertEquals(LocalFirstRead.Miss, app.repository.cachedPost(compositeId(AUTHOR_C, 77), VIEWER))
        assertEquals(post.author, app.cachedUserDetails(AUTHOR_C))
    }

    @Test
    fun aColdFetchAsksForEachAuthorOnceAcrossItsPostsAndOriginals() = test {
        val app = launchApp()
        val page = app.repository.fetchTimeline(filter, VIEWER)

        assertEquals(
            "the originals' author came with the page's authors",
            listOf(listOf(AUTHOR_A, AUTHOR_B, AUTHOR_C).sorted()),
            app.transport.requestsTo("/v1/stream/users/by_ids").map { it.bodyStrings("user_ids") },
        )
        val originals = page.posts.mapNotNull { it.original }
        assertEquals(2, originals.size)
        for (original in originals) assertEquals(AUTHOR_B, original.author?.id)
        assertEquals(LocalFirstRead.Fresh(page), app.repository.cachedTimeline(filter, VIEWER))
    }

    @Test
    fun aRepliesFetchStoresThePageUnderThePostAndViewer() = test {
        val app = launchApp()
        val page = app.repository.fetchReplies(AUTHOR_A, Fixtures.id(1), viewer = null)

        assertEquals(LocalFirstRead.Fresh(page), app.repository.cachedReplies(compositeId(AUTHOR_A, 1), null))
        assertEquals(LocalFirstRead.Miss, app.repository.cachedReplies(compositeId(AUTHOR_A, 1), VIEWER))
    }

    @Test
    fun aUserFetchStoresTheViewAndTheDetails() = test {
        val app = launchApp()
        val user = app.repository.fetchUser(AUTHOR_A, VIEWER)

        assertEquals(LocalFirstRead.Fresh(user), app.repository.cachedUser(AUTHOR_A, VIEWER))
        assertEquals(user.details, app.cachedUserDetails(AUTHOR_A))
        now += userTtl
        assertEquals(LocalFirstRead.Stale(user), app.repository.cachedUser(AUTHOR_A, VIEWER))
    }

    @Test
    fun userDetailsComeFromTheCacheWhileFreshAndFromNexusAfter() = test {
        val app = launchApp()
        app.repository.fetchUserDetails(listOf(AUTHOR_A, AUTHOR_C), VIEWER)
        assertEquals(1, app.transport.requests.size)

        val details = app.repository.userDetails(listOf(AUTHOR_C, AUTHOR_A), VIEWER)
        assertEquals(listOf(AUTHOR_C, AUTHOR_A), details.map { it.id })
        assertEquals("no request while fresh", 1, app.transport.requests.size)

        now += userTtl
        app.repository.fetchUserDetails(listOf(AUTHOR_A, AUTHOR_B), VIEWER)
        assertEquals(listOf(AUTHOR_A, AUTHOR_B).sorted(), app.transport.requests.last().bodyStrings("user_ids"))
    }

    @Test
    fun freshAuthorDetailsAreReusedInHydrationAndStaleOnesAskedForAgain() = test {
        val app = launchApp()
        app.repository.fetchUserDetails(listOf(AUTHOR_A, AUTHOR_B, AUTHOR_C), VIEWER)
        app.transport.requests.clear()

        app.repository.fetchTimeline(filter, VIEWER)
        assertEquals(
            "neither the page's authors nor the originals' are asked for",
            listOf("/v1/stream/posts", "/v0/files/by_ids", "/v1/stream/posts/by_ids", "/v0/files/by_ids"),
            app.transport.paths(),
        )

        now += userTtl
        app.transport.requests.clear()
        app.repository.fetchTimeline(filter, VIEWER)
        assertEquals(listOf(AUTHOR_A, AUTHOR_B, AUTHOR_C).sorted(), app.transport.requestsTo("/v1/stream/users/by_ids").first().bodyStrings("user_ids"))
    }

    // Warm, cold, empty, reconnect

    @Test
    fun aWarmCacheAnswersAfterARelaunchWithoutARequest() = test {
        val first = launchApp()
        val page = first.repository.fetchTimeline(filter, VIEWER)

        now += postTtl - 1
        val relaunch = launchApp(first.directory)
        assertEquals(LocalFirstRead.Fresh(page), relaunch.repository.cachedTimeline(filter, VIEWER))
        assertEquals(listOf<String>(), relaunch.transport.paths())
    }

    @Test
    fun aColdOfflineLaunchShowsTheStalePageAndAFailedRefreshKeepsIt() = test {
        val first = launchApp()
        val page = first.repository.fetchTimeline(filter, VIEWER)

        now += postTtl
        val relaunch = launchApp(first.directory, responder = offline)
        assertEquals(LocalFirstRead.Stale(page), relaunch.repository.cachedTimeline(filter, VIEWER))
        try {
            relaunch.repository.fetchTimeline(filter, VIEWER)
            fail("offline")
        } catch (_: NexusException.Network) {
        }
        assertEquals("the stale page is still there, as it was", LocalFirstRead.Stale(page), relaunch.repository.cachedTimeline(filter, VIEWER))
    }

    @Test
    fun anEmptyCacheOfflineIsAMissAndStaysOne() = test {
        val app = launchApp(responder = offline)
        assertEquals(LocalFirstRead.Miss, app.repository.cachedTimeline(filter, VIEWER))
        try {
            app.repository.fetchTimeline(filter, VIEWER)
            fail("offline")
        } catch (_: NexusException.Network) {
        }
        assertEquals(LocalFirstRead.Miss, app.repository.cachedTimeline(filter, VIEWER))
        ownerOnly(app.directory)
    }

    @Test
    fun reconnectingRefreshesAStalePage() = test {
        val first = launchApp()
        first.repository.fetchTimeline(filter, VIEWER)
        now += postTtl
        val app = launchApp(first.directory, responder = offline)
        assertTrue(app.repository.cachedTimeline(filter, VIEWER) is LocalFirstRead.Stale)
        assertTrue(runCatching { app.repository.fetchTimeline(filter, VIEWER) }.isFailure)

        // Back online, Nexus has a new page.
        app.transport.responder = { request ->
            if (request.path == "/v1/stream/posts") ok("[${Fixtures.postJson(AUTHOR_A, Fixtures.id(9), 1790000009000)}]") else fixtures(request)
        }
        val refreshed = app.repository.fetchTimeline(filter, VIEWER)

        assertEquals(listOf(compositeId(AUTHOR_A, 9)), refreshed.posts.map { it.id })
        assertEquals(LocalFirstRead.Fresh(refreshed), app.repository.cachedTimeline(filter, VIEWER))
    }

    @Test
    fun noV1UriEntersTheLegacyLookupWhenPostsComeFromTheCache() = test {
        val first = launchApp()
        val page = first.repository.fetchTimeline(filter, VIEWER)
        val v1Attachments = page.posts.flatMap { it.attachments + it.original?.attachments.orEmpty() }.filter { SocialUri.isV1Address(it.uri) }
        assertTrue(v1Attachments.isNotEmpty())

        // A relaunch once the page is stale and its authors still fresh: the page is shown from the cache, refreshed.
        now += postTtl
        val relaunch = launchApp(first.directory)
        val cached = relaunch.repository.cachedTimeline(filter, VIEWER)
        assertEquals("v1 rows read back as they were built", LocalFirstRead.Stale(page), cached)
        relaunch.repository.fetchTimeline(filter, VIEWER)

        val sent = relaunch.transport.requestsTo("/v0/files/by_ids").flatMap { it.bodyStrings("uris") }
        assertTrue("no v1 URI is sent: $sent", sent.isNotEmpty() && sent.none { SocialUri.isV1Address(it) || "/social/v1/" in it })
        assertEquals("fresh cached authors are reused", listOf<NexusHttpRequest>(), relaunch.transport.requestsTo("/v1/stream/users/by_ids"))
    }

    // Failed, cancelled and late fetches

    @Test
    fun aFetchThatFailsPartWayWritesNothing() = test {
        // The authors arrive, then the file lookup fails.
        val app = launchApp(responder = { request -> if (request.path == "/v0/files/by_ids") NexusHttpResponse(500, ByteArray(0)) else fixtures(request) })

        try {
            app.repository.fetchTimeline(filter, VIEWER)
            fail("500")
        } catch (_: NexusException.BadStatus) {
        }
        assertTrue(app.transport.requestsTo("/v1/stream/users/by_ids").isNotEmpty())
        assertNull(app.cachedUserDetails(AUTHOR_A))
        assertEquals(LocalFirstRead.Miss, app.repository.cachedTimeline(filter, VIEWER))
        ownerOnly(app.directory)
    }

    @Test
    fun aFetchCancelledPartWayWritesNothing() = test {
        val reached = CompletableDeferred<Unit>()
        val app = launchApp(responder = { request ->
            if (request.path == "/v0/files/by_ids") {
                reached.complete(Unit)
                awaitCancellation()
            }
            fixtures(request)
        })

        coroutineScope {
            val fetch = launch { app.repository.fetchTimeline(filter, VIEWER) }
            reached.await()
            fetch.cancelAndJoin()
        }
        assertNull(app.cachedUserDetails(AUTHOR_A))
        assertEquals(LocalFirstRead.Miss, app.repository.cachedTimeline(filter, VIEWER))
        ownerOnly(app.directory)
    }

    @Test
    fun aFetchCancelledWhileItsCommitRunsStoresEverything() = test {
        // The commit reads the clock once it holds the lock: cancelling the fetch there is cancelling it mid-commit. On a
        // cold cache nothing else in the fetch reads the clock.
        var fetch: Job? = null
        val directory = folder.newFolder()
        val cache = NexusCache(directory, now = { fetch?.cancel(); now })
        cache.activate(VIEWER)
        val repository = NexusRepository(NexusClient(ScriptedTransport(::fixtures)), endpoints, CrateRulesV1MediaNames, cache)

        var outcome: Throwable? = null
        coroutineScope {
            fetch = launch {
                try {
                    repository.fetchTimeline(filter, VIEWER)
                } catch (e: CancellationException) {
                    outcome = e
                    throw e
                }
            }
        }

        assertTrue("the caller was cancelled: $outcome", outcome is CancellationException)
        val stored = NexusCache(directory, now = { now }).also { it.activate(VIEWER) }
        val repositoryAfter = NexusRepository(NexusClient(ScriptedTransport(offline)), endpoints, CrateRulesV1MediaNames, stored)
        val page = repositoryAfter.cachedTimeline(filter, VIEWER)
        assertTrue("the page was stored: $page", page is LocalFirstRead.Fresh && page.value.posts.size == 8)
        for (author in listOf(AUTHOR_A, AUTHOR_B, AUTHOR_C)) {
            assertNotNull("and every author: $author", stored.read(NexusRepository.Key.user(author), NexusUserDetails.serializer()))
        }
    }

    /** Starts a timeline fetch as [VIEWER] that waits for [release] once Nexus has its request, runs [meanwhile], lets it finish. */
    private suspend fun lateTimeline(app: App, meanwhile: suspend () -> Unit): TimelinePage = coroutineScope {
        val reached = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        app.transport.responder = { request ->
            if (request.path == "/v1/stream/posts") {
                reached.complete(Unit)
                release.await()
            }
            fixtures(request)
        }
        val fetch = async(start = CoroutineStart.UNDISPATCHED) { app.repository.fetchTimeline(filter, VIEWER) }
        reached.await()
        meanwhile()
        release.complete(Unit)
        fetch.await()
    }

    @Test
    fun anAnswerThatArrivesAfterTheAccountChangedIsNotStored() = test {
        val app = launchApp()

        val page = lateTimeline(app) { app.cache.activate(AUTHOR_B) }

        assertEquals("the caller still gets its answer", 8, page.posts.size)
        assertEquals(LocalFirstRead.Miss, app.repository.cachedTimeline(filter, VIEWER))
        assertNull(app.cachedUserDetails(AUTHOR_A))
        ownerOnly(app.directory)
    }

    @Test
    fun anAnswerThatArrivesAfterAWipeIsNotStoredEvenForTheSameAccount() = test {
        val app = launchApp()

        lateTimeline(app) {
            app.cache.removeAll()
            app.cache.activate(VIEWER)
        }

        assertEquals(LocalFirstRead.Miss, app.repository.cachedTimeline(filter, VIEWER))
        ownerOnly(app.directory)
    }
}
