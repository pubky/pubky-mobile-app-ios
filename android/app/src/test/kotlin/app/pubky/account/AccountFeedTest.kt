package app.pubky.account

import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import app.pubky.Feed
import app.pubky.attachments.AttachmentScratch
import app.pubky.attachments.DeclaredFile
import app.pubky.attachments.FakeLegacyFileAddresses
import app.pubky.attachments.FakeMediaFiles
import app.pubky.attachments.PickOrigin
import app.pubky.attachments.PickedContent
import app.pubky.attachments.blobUri
import app.pubky.attachments.legacyFile
import app.pubky.attachments.withFiles
import app.pubky.auth.AuthCallbackInbox
import app.pubky.auth.AuthSigner
import app.pubky.auth.WalletOpener
import app.pubky.bookmarks.Bookmarks
import app.pubky.compose.ComposeContext
import app.pubky.compose.ComposerDraft
import app.pubky.compose.ComposerDraftStore
import app.pubky.compose.ComposerDrafts
import app.pubky.compose.ComposerModel
import app.pubky.compose.Composers
import app.pubky.compose.FakeSocialObjects
import app.pubky.compose.PostKind
import app.pubky.compose.PreparedPost
import app.pubky.compose.nexusPost
import app.pubky.feeds.CustomFeed
import app.pubky.feeds.FEED_FILES
import app.pubky.feeds.SavedFeeds
import app.pubky.feeds.feedsOf
import app.pubky.home.AUTHOR
import app.pubky.home.Answer
import app.pubky.home.FakeNexus
import app.pubky.home.ids
import app.pubky.home.queryValue
import app.pubky.migration.MigrationRecordStore
import app.pubky.moderation.ModerationRules
import app.pubky.nexus.CrateRulesV1MediaNames
import app.pubky.nexus.FeedFilter
import app.pubky.nexus.Fixtures
import app.pubky.nexus.NexusCache
import app.pubky.nexus.NexusClient
import app.pubky.nexus.NexusConfiguration
import app.pubky.nexus.NexusEndpoints
import app.pubky.nexus.NexusException
import app.pubky.nexus.NexusPolicy
import app.pubky.nexus.NexusRepository
import app.pubky.nexus.NexusTag
import app.pubky.nexus.NexusUser
import app.pubky.nexus.TimelinePost
import app.pubky.pictures.PictureStore
import app.pubky.preferences.SavedPreferences
import app.pubky.preferences.ViewerPreferencesStore
import app.pubky.preferences.ViewerSettings
import app.pubky.rustadapter.GrantException
import app.pubky.rustadapter.PostVersion
import app.pubky.profile.SavedProfile
import app.pubky.profile.StalledPick
import app.pubky.rustadapter.ProfileValue
import app.pubky.rustadapter.PublicReadException
import app.pubky.session.FakeSession
import app.pubky.session.InMemoryPendingFlowStore
import app.pubky.session.InMemorySessionStore
import app.pubky.session.PUBKY
import app.pubky.session.SentWrite
import app.pubky.session.StoredSession
import app.pubky.social.TagTarget
import app.pubky.social.followKeys
import app.pubky.signup.HomegateService
import app.pubky.signup.InMemoryPendingInviteStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlinx.serialization.builtins.serializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.io.File
import kotlin.coroutines.CoroutineContext

private const val OTHER = "synthetic-other"

/**
 * The account's feed joined to the engine and the preferences, over the real cache and repository, a scripted Nexus and made-up
 * sessions; each test runs with both dispatchers, as [AccountGraphTest]'s do.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(Parameterized::class)
class AccountFeedTest(private val isImmediate: Boolean) {
    @get:Rule
    val disk = TemporaryFolder()
    private val sessions = InMemorySessionStore()
    private val nexus = FakeNexus()
    private val directory get() = disk.root.resolve("nexus-cache")

    /** The pages and people cached on disk: everything but the owner's record. */
    private val cached get() = directory.list().orEmpty().filter { it != "owner" }

    /** What the picture cache would hold; [kept] is what is on disk, which a later process finds. */
    private class Pictures(val kept: MutableSet<String> = mutableSetOf()) : PictureStore {
        var isOpen = true

        override suspend fun removeAll() {
            isOpen = false
            kept.clear()
        }

        override fun open() {
            isOpen = true
        }
    }

    /** The cache's disk: runs on [io], or keeps what it is given while [isHeld]. */
    private class Disk(private val io: CoroutineDispatcher) : CoroutineDispatcher() {
        private val held = mutableListOf<() -> Unit>()
        val heldCount get() = held.size
        var isHeld = false

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (isHeld) held += { io.dispatch(context, block) } else io.dispatch(context, block)
        }

        fun release() {
            isHeld = false
            held.toList().also { held.clear() }.forEach { it() }
        }
    }

    private inner class Process(test: TestScope, picturesOnDisk: MutableSet<String> = mutableSetOf()) {
        private val io = StandardTestDispatcher(test.testScheduler)
        val scope = CoroutineScope(SupervisorJob() + if (isImmediate) MainLikeDispatcher(io) else io)
        val client = FakeGrantClient()

        /** What reading the account's profile gives. */
        var profile: suspend () -> String = { "{}" }
        val pictures = Pictures(picturesOnDisk)
        val cacheDisk = Disk(io)
        val copies = ViewerPreferencesStore(disk.root.resolve("viewer-preferences"), io)
        val attachments = AttachmentScratch(disk.root.resolve("attachments"))
        val drafts = ComposerDraftStore(disk.root.resolve("composer-drafts"), io)
        val repository = NexusRepository(
            NexusClient(nexus, io),
            NexusEndpoints(NexusConfiguration.PRODUCTION),
            CrateRulesV1MediaNames,
            NexusCache(directory, now = { 1_800_000_000_000L }, ioDispatcher = cacheDisk),
        )
        val graph = AccountGraph(
            scope = scope,
            client = client,
            sessions = sessions,
            pendingFlows = InMemoryPendingFlowStore(),
            invites = InMemoryPendingInviteStore(),
            homegate = HomegateService({ error("no test here signs up") }),
            wallets = WalletOpener(FakeWallets()),
            inbox = AuthCallbackInbox(),
            migrationRecords = MigrationRecordStore(disk.root.resolve("migration"), io),
            profileMarks = ProfileMarkStore(disk.root.resolve("profile-exists"), io),
            preferencesStore = copies,
            drafts = drafts,
            attachments = attachments,
            getPublic = { if (it.endsWith("profile.json")) profile() else throw PublicReadException.NotFound() },
            clock = FakeClock { test.currentTime },
            ioDispatcher = io,
        )
        val feeds = AccountFeed(repository, ModerationRules.PRODUCTION, pictures = null, stored = pictures, composers = countedComposers(), savedFeeds = graph.savedFeeds(FakeSocialObjects()))
            .also { graph.feed = it }
        val feed: Feed? get() = feeds.state.value.feed

        /** How many logins got composers, which are what can write. */
        var composersMade = 0
            private set

        private fun countedComposers(): Composers.Factory {
            val factory = graph.composers(FakeSocialObjects(), FakeMediaFiles(), FakeLegacyFileAddresses)
            return Composers.Factory { reader, ownPosts, login -> factory.composers(reader, ownPosts, login).also { composersMade++ } }
        }

        val isContinued get() = feeds.state.value.isContinued
    }

    private fun onProcess(body: suspend TestScope.(Process) -> Unit) = runTest {
        val process = Process(this)
        try {
            body(process)
        } finally {
            process.scope.cancel()
        }
    }

    private fun session(pubky: String = PUBKY, vararg mutes: String) = FakeSession(pubky).apply {
        text = { """{"privacy":{"blurCensored":false},"updatedAt":1,"version":1}""" }
        listing = { directory -> mutes.map { "$directory$it.json" } }
    }

    private suspend fun TestScope.restore(process: Process, session: FakeSession): FakeSession {
        sessions.write(StoredSession(session.pubky, session.secret))
        process.client.restored = { session }
        process.graph.engine.start()
        runCurrent()
        return session
    }

    private fun TestScope.signIn(process: Process, session: FakeSession): FakeSession {
        process.graph.engine.signIn(AuthSigner.RING)
        runCurrent()
        process.client.flows.last().approveWith(session)
        runCurrent()
        return session
    }

    /** The homeserver refuses the grant at the next read. */
    private fun TestScope.refuse(process: Process, session: FakeSession) {
        session.text = { throw GrantException.AuthRejected() }
        process.graph.onReturn()
        runCurrent()
        assertEquals(AccountState.SignedOut(), process.graph.engine.state.value)
    }

    /** Home's first page as [feed] reads it, or what it threw. */
    private suspend fun home(feed: Feed): Result<List<String>> = try {
        Result.success(feed.reader.read { repository, epoch -> repository.fetchTimeline(FeedFilter(), feed.reader.viewer, epoch) }.posts.map { it.id })
    } catch (error: NexusException) {
        Result.failure(error)
    }

    @Test
    fun nexusIsAskedNothingBeforeThePreferencesAreKnownAndThenAsTheViewer() = onProcess { process ->
        val gate = CompletableDeferred<Unit>()
        val session = session().apply { listing = { gate.await().let { _ -> listOf("$it$AUTHOR.json") } } }
        restore(process, session)
        assertTrue(process.graph.engine.state.value is AccountState.SignedIn)
        assertNull(process.feed)
        assertTrue(nexus.requests.isEmpty())

        gate.complete(Unit)
        runCurrent()
        val feed = checkNotNull(process.feed)
        assertTrue("a feed asks when it is read", nexus.requests.isEmpty())
        assertEquals(PUBKY, feed.reader.viewer)
        assertEquals(setOf(AUTHOR), feed.protections.mutedAuthors)
        assertEquals(ids("NEW"), home(feed).getOrThrow())
        assertEquals(PUBKY, nexus.firstPageRequests.single().queryValue("viewer_id"))
    }

    @Test
    fun preferencesThatCannotBeReadGiveNoFeed() = onProcess { process ->
        restore(process, session().apply { listing = { throw GrantException.Network() } })
        assertTrue(process.graph.engine.state.value is AccountState.SignedIn)
        assertNull(process.feed)
        assertTrue(nexus.requests.isEmpty())
    }

    @Test
    fun theSavedCopyGivesTheFeedAtOnceAndTheHomeserversAnswerChangesItInPlace() = onProcess { process ->
        process.copies.write(PUBKY, SavedPreferences(ViewerSettings(), setOf("saved")))
        val gate = CompletableDeferred<Unit>()
        restore(process, session().apply { listing = { gate.await().let { _ -> listOf("$it$AUTHOR.json") } } })
        val feed = checkNotNull(process.feed)
        assertEquals(setOf("saved"), feed.protections.mutedAuthors)

        gate.complete(Unit)
        runCurrent()
        assertSame(feed, process.feed)
        assertEquals(setOf(AUTHOR), feed.protections.mutedAuthors)
    }

    @Test
    fun aSignOutRemovesTheFeedAndPicturesAndALateAnswerIsNeitherShownNorStored() = onProcess { process ->
        restore(process, session())
        val feed = checkNotNull(process.feed)
        assertTrue(home(feed).isSuccess)
        process.pictures.kept += "a picture"
        assertTrue(cached.isNotEmpty())
        nexus.hold { true }
        val late = process.scope.async { home(feed) }
        runCurrent()

        process.graph.engine.signOut()
        runCurrent()
        assertNull(process.feed)
        assertEquals(emptyList<String>(), directory.list().orEmpty().toList())
        assertEquals(emptySet<String>(), process.pictures.kept)
        assertFalse("nor can the old screen load one now", process.pictures.isOpen)

        nexus.releaseHeld()
        runCurrent()
        assertTrue("${late.await()}", late.await().exceptionOrNull() is NexusException.Cancelled)
        assertEquals(emptyList<String>(), directory.list().orEmpty().toList())
    }

    /** Bookmarks are private: the list the account's cache kept is gone, what was in memory too, and a list on its way is not kept either. */
    @Test
    fun nothingOfTheBookmarksIsLeftAfterASignOut() = onProcess { process ->
        val session = restore(process, session())
        val url = FakeSocialObjects().bookmarkUrl(PUBKY, "pubky://$AUTHOR/pub/social/v1/posts/SAVED")
        session.listing = { directory -> listOf(url).filter { it.startsWith(directory) } }
        nexus.postsById = { asked -> Answer.Body(asked.joinToString(",", "[", "]") { Fixtures.postJson(AUTHOR, it.substringAfter(':'), indexedAt = 1) }) }
        val feed = checkNotNull(process.feed)
        val bookmarks = checkNotNull(feed.composers?.bookmarks)
        val post = nexusPost("SAVED", author = AUTHOR)
        suspend fun list() = feed.reader.read { repository, epoch ->
            repository.fetchBookmarked(Bookmarks.bookmarksFilter(), bookmarks.addresses(), PUBKY, epoch = epoch)
        }
        fun kept() = directory.walk().filter { it.isFile && "SAVED" in it.readText() }.toList()
        assertEquals(listOf(post.id), list().posts.map { it.id })
        assertTrue(kept().isNotEmpty())
        assertTrue(bookmarks.isSaved(post))
        bookmarks.toggle(nexusPost("NEW", author = AUTHOR))
        nexus.hold { true }
        val late = process.scope.async { runCatching { list() } }
        runCurrent()

        process.graph.engine.signOut()
        runCurrent()
        nexus.releaseHeld()
        runCurrent()
        assertTrue("${late.await()}", late.await().exceptionOrNull() is NexusException.Cancelled)
        assertEquals(emptyList<File>(), kept())
        assertEquals(emptyList<String>(), directory.list().orEmpty().toList())
        assertFalse(bookmarks.isSaved(post))
        assertNull(bookmarks.count(reported = 1))
        assertEquals(emptyList<TimelinePost>(), bookmarks.onTop(Bookmarks.bookmarksFilter(), emptyList()))
    }

    /**
     * The sign-out comes while the homeserver still lists what is saved, or during any of the requests that load it: two for the saved posts,
     * then their authors and 0.x files, then the originals of the reposts among them with their authors and files.
     */
    @Test
    fun nothingOfTheBookmarksIsAskedOfNexusAfterASignOut() {
        val steps = listOf("posts", "posts", "users", "files", "posts", "users", "files")
        val friend = Fixtures.AUTHOR_B
        fun file(author: String) = "pubky://$author/pub/pubky.app/files/0034A0X7NJ52G"
        nexus.knowsFiles = true
        nexus.postsById = { asked ->
            Answer.Body(
                asked.joinToString(",", "[", "]") {
                    val (author, id) = it.split(':')
                    val reposted = if (id == "SAVED1") "pubky://$friend/pub/social/v1/posts/ORIGINAL" else null
                    Fixtures.postJson(author, id, indexedAt = 1, attachments = listOf(file(author)), reposted = reposted)
                },
            )
        }
        for (step in 0..steps.size + 1) {
            onProcess { process ->
                val session = restore(process, session())
                val urls = (1..NexusPolicy.BY_IDS_CHUNK + 1).map { FakeSocialObjects().bookmarkUrl(PUBKY, "pubky://$AUTHOR/pub/social/v1/posts/SAVED$it") }
                val listing = CompletableDeferred<Unit>()
                session.listing = { directory -> listing.await().let { urls.filter { it.startsWith(directory) } } }
                val feed = checkNotNull(process.feed)
                val bookmarks = checkNotNull(feed.composers?.bookmarks)
                nexus.requests.clear()
                fun asked() = nexus.requests.map { it.url.substringBefore("/by_ids").substringAfterLast('/') }
                nexus.hold { nexus.requests.size == step }
                val load = process.scope.async {
                    runCatching {
                        feed.reader.read { repository, epoch ->
                            repository.fetchBookmarked(Bookmarks.bookmarksFilter(), bookmarks.addresses(), PUBKY, epoch = epoch)
                        }
                    }
                }
                if (step > 0) listing.complete(Unit)
                runCurrent()
                if (step > steps.size) {
                    assertEquals("all of them, when nobody signs out", steps, asked())
                    assertTrue("${load.await()}", load.await().isSuccess)
                    return@onProcess
                }
                assertEquals(steps.take(step), asked())

                process.graph.engine.signOut()
                runCurrent()
                listing.complete(Unit)
                nexus.releaseHeld()
                runCurrent()
                assertTrue("${load.await()}", load.await().exceptionOrNull() is NexusException.Cancelled)
                assertEquals("nothing more is asked after request $step", steps.take(step), asked())
            }
        }
    }

    /** After a refused grant, so that nothing but the end of the login separates the two: the cache stays the account's. */
    @Test
    fun theSameAccountSigningInAgainStartsWithNothingOfItsLastLogin() = onProcess { process ->
        val session = restore(process, session())
        val first = checkNotNull(process.feed)
        first.protections.reveal("a:1")
        nexus.hold { true }
        val late = process.scope.async { home(first) }
        runCurrent()
        refuse(process, session)
        assertNull(process.feed)

        signIn(process, session())
        val second = checkNotNull(process.feed)
        assertNotSame(first.reader, second.reader)
        assertNotSame(first.protections, second.protections)
        assertNotSame(first.id, second.id)
        nexus.releaseHeld()
        runCurrent()
        assertTrue("${late.await()}", late.await().exceptionOrNull() is NexusException.Cancelled)
        assertNull("not stored for the new login", second.reader.read { repository, _ -> repository.cachedTimeline(FeedFilter(), PUBKY) }.valueOrNull)

        assertTrue(home(first).exceptionOrNull() is NexusException.Cancelled)
        assertEquals(ids("NEW"), home(second).getOrThrow())
    }

    /** What was published, edited and deleted is the login's, also when the same account signs in next. */
    @Test
    fun whatTheViewerDidEndsWithTheLoginAndALateAnswerChangesNothingInTheNext() = onProcess { process ->
        suspend fun FakeSession.actIn(feed: Feed): Triple<PreparedPost, TimelinePost, CompletableDeferred<Unit>> {
            val login = (process.graph.engine.state.value as AccountState.SignedIn).login
            val url = "pubky://$pubky/pub/social/v1/posts/1"
            val post = PreparedPost(login, PostVersion("1", "1", url, "$url/1.json", "{}"), "mine", PostKind.NOTE, null, null, emptyList(), emptyList())
            feed.ownPosts.published.record(post, emptyList(), author = null)
            return Triple(post, checkNotNull(feed.ownPosts.published.post("$pubky:1")), CompletableDeferred())
        }
        val session = restore(process, session())
        val first = checkNotNull(process.feed).ownPosts
        val (published, shown, answer) = session.actIn(checkNotNull(process.feed))
        first.edited.record(published.copy(content = "edited"), shown)
        assertEquals("edited", first.edited.shown(shown).details.content)
        val deleting = process.scope.async { first.deleted.delete(shown) { answer.await() } }
        runCurrent()
        assertTrue(first.deleted.isDeleted(shown))

        refuse(process, session)
        signIn(process, session())
        val feed = checkNotNull(process.feed)
        assertEquals(ids("NEW"), home(feed).getOrThrow())
        answer.complete(Unit)
        runCurrent()
        assertTrue(deleting.isCompleted)
        for (posts in listOf(first, feed.ownPosts)) {
            // A composer that finishes late, whichever feed it asks for.
            posts.published.record(published, emptyList(), author = null)
            posts.edited.record(published, shown)
            assertEquals(emptyList<TimelinePost>(), posts.published.onTop(FeedFilter(), emptyList()))
            assertSame(shown, posts.edited.shown(shown))
            assertFalse(posts.deleted.isDeleted(shown))
        }
        assertEquals("the page of the new login stays", ids("NEW"), feed.reader.read { repository, _ -> repository.cachedTimeline(FeedFilter(), PUBKY) }.valueOrNull?.posts?.map { it.id })
    }

    /** What the account is made of has the clean-up, for its own login ([app.pubky.attachments.LegacyFileDeletionTest] has the rules). */
    @Test
    fun theOldFilesOfADeletedPostGoAfterItAsTheSignedInAccount() = onProcess { process ->
        val session = restore(process, session())
        val file = legacyFile("FA", blobUri("BA", PUBKY), PUBKY)
        assertTrue(checkNotNull(process.feed?.composers).delete(nexusPost("D", PUBKY).withFiles(listOf(file))))
        runCurrent()
        assertEquals(listOf("fake://$PUBKY/old/D", file.src, file.uri), session.writes.map { it.url })
    }

    @Test
    fun aRefusedGrantKeepsTheCacheForTheSameAccountAndAnotherAccountRemovesIt() = onProcess { process ->
        val first = restore(process, session())
        assertTrue(home(checkNotNull(process.feed)).isSuccess)
        process.pictures.kept += "a picture"
        refuse(process, first)
        assertNull(process.feed)
        assertTrue(cached.isNotEmpty())

        val again = signIn(process, session())
        assertEquals(ids("NEW"), checkNotNull(process.feed).reader.read { repository, _ -> repository.cachedTimeline(FeedFilter(), PUBKY) }.valueOrNull?.posts?.map { it.id })
        assertEquals(setOf("a picture"), process.pictures.kept)
        refuse(process, again)

        val entries = cached.toSet()
        signIn(process, session(OTHER, AUTHOR))
        assertEquals(OTHER, process.feed?.reader?.viewer)
        assertEquals(setOf(AUTHOR), process.feed?.protections?.mutedAuthors)
        assertEquals(emptySet<String>(), process.pictures.kept)
        assertTrue(process.pictures.isOpen)
        // The one file that may have the same name is the new account's own record of flagged people.
        assertTrue("${cached.size}", cached.size <= 1 && entries.size > 1)
        assertEquals(1, nexus.firstPageRequests.size)
    }

    /** They are private, and the cache is the only place on the device that has them. */
    @Test
    fun theSavedFeedsLeaveTheDeviceWithASignOutAndStayForTheSameAccountAfterARefusedGrant() = onProcess { process ->
        fun withFeeds() = session().apply {
            val settings = text
            listing = { directory -> if (directory == feedsOf(PUBKY)) FEED_FILES.keys.map { "$directory$it.json" } else emptyList() }
            text = { url -> if (url.startsWith(feedsOf(PUBKY))) FEED_FILES[url.substringAfterLast('/').removeSuffix(".json")] else settings(url) }
        }
        fun onDisk() = directory.walk().filter { it.isFile }.count { "Mining" in it.readText() }
        fun shown() = process.feed?.savedFeeds?.state?.value?.feeds.orEmpty().map { it.name }
        fun appear() {
            checkNotNull(process.feed?.savedFeeds).onAppear()
            runCurrent()
        }
        val first = restore(process, withFeeds())
        appear()
        assertEquals(listOf("Mining", "Bitcoin"), shown())
        assertEquals(1, onDisk())
        val ended = checkNotNull(process.feed?.savedFeeds)
        refuse(process, first)
        assertEquals(emptyList<CustomFeed>(), ended.state.value.feeds)
        assertEquals(1, onDisk())

        val again = signIn(process, withFeeds())
        appear()
        assertEquals(listOf("Mining", "Bitcoin"), shown())
        assertFalse("from the cache", feedsOf(PUBKY) in again.reads)

        // Signed out while they are listed again.
        refuse(process, again)
        val answer = CompletableDeferred<Unit>()
        signIn(process, withFeeds().also { late -> late.text.let { text -> late.text = { url -> if (url.startsWith(feedsOf(PUBKY))) answer.await(); text(url) } } })
        assertEquals("still there for the sign-out to remove", 1, onDisk())
        process.repository.cache.remove(SavedFeeds.cacheKey(PUBKY))
        checkNotNull(process.feed?.reader).read { repository, epoch -> repository.cache.write("other", String.serializer(), "Mining", epoch) }
        appear()
        process.graph.engine.signOut()
        runCurrent()
        assertEquals(0, onDisk())
        answer.complete(Unit)
        runCurrent()
        assertEquals(0, onDisk())
    }

    /** As on iOS: a login cannot be restored without its homeserver, and what is cached waits behind that. */
    @Test
    fun aRelaunchOfflineShowsNoFeedUntilARetryRestoresTheLoginAndThenTheCachedPage() = onProcess { before ->
        restore(before, session())
        assertTrue(home(checkNotNull(before.feed)).isSuccess)
        before.pictures.kept += "a picture"
        val asked = nexus.requests.size
        val stored = cached.toSet()
        assertTrue(stored.isNotEmpty())

        val relaunched = Process(this, before.pictures.kept)
        try {
            relaunched.client.restoreFailure = GrantException.Network()
            restore(relaunched, session())
            assertEquals(AccountState.RestoreFailed(RestoreFailure.HOMESERVER_UNREACHABLE), relaunched.graph.engine.state.value)
            assertNull(relaunched.feed)
            val tried = relaunched.client.restoredSecrets.size
            relaunched.graph.onReturn()
            runCurrent()
            assertEquals("a return to the front does not try again", tried, relaunched.client.restoredSecrets.size)
            assertNull(relaunched.feed)
            assertEquals("nothing of it is removed", stored, cached.toSet())
            assertEquals(setOf("a picture"), relaunched.pictures.kept)

            relaunched.client.restoreFailure = null
            relaunched.graph.retry()
            runCurrent()
            assertTrue("with the screens of the process before", relaunched.isContinued)
            val reader = checkNotNull(relaunched.feed).reader
            assertEquals(ids("NEW"), reader.read { repository, _ -> repository.cachedTimeline(FeedFilter(), PUBKY) }.valueOrNull?.posts?.map { it.id })
            assertEquals(asked, nexus.requests.size)
            assertEquals("nor by the login that goes on", setOf("a picture"), relaunched.pictures.kept)
        } finally {
            relaunched.scope.cancel()
        }
    }

    /** It has not activated the cache yet, and must not take it back for its account once another has it. */
    @Test
    fun aReaderFirstUsedAfterItsLoginEndedLeavesTheNextAccountsCacheAlone() = onProcess { process ->
        val session = restore(process, session())
        val unused = checkNotNull(process.feed)
        refuse(process, session)
        signIn(process, session(OTHER))
        assertTrue(home(checkNotNull(process.feed)).isSuccess)
        val before = cached.toSet()
        assertTrue(home(unused).exceptionOrNull() is NexusException.Cancelled)
        assertEquals(before, cached.toSet())
        assertTrue(process.repository.cache.isOwnedBy(OTHER))
    }

    /** Its first activation is still at the disk when the login ends, and would hand it the epoch the next login reads under. */
    @Test
    fun aLoginThatEndsDuringItsReadersFirstActivationReadsAndStoresNothing() = onProcess { process ->
        val session = restore(process, session())
        val first = checkNotNull(process.feed)
        process.cacheDisk.isHeld = true
        var hasRun = false
        val late = process.scope.async {
            runCatching {
                first.reader.read { repository, epoch ->
                    hasRun = true
                    repository.fetchTimeline(FeedFilter(), first.reader.viewer, epoch)
                }
            }
        }
        runCurrent()
        assertEquals("the activation is held", 1, process.cacheDisk.heldCount)
        refuse(process, session)
        signIn(process, session())

        process.cacheDisk.release()
        runCurrent()
        assertTrue("${late.await()}", late.await().exceptionOrNull() is NexusException.Cancelled)
        assertFalse(hasRun)
        assertTrue(nexus.requests.isEmpty())
        val second = checkNotNull(process.feed)
        assertNull(second.reader.read { repository, _ -> repository.cachedTimeline(FeedFilter(), PUBKY) }.valueOrNull)
        assertEquals("the next login reads as ever", ids("NEW"), home(second).getOrThrow())
    }

    @Test
    fun onlyARestoredLoginGoesOnWithTheScreensOfTheProcessBefore() = onProcess { process ->
        val session = restore(process, session())
        assertTrue(process.isContinued)
        assertNotNull(process.feed)
        refuse(process, session)
        assertFalse(process.isContinued)
        signIn(process, session())
        assertNotNull(process.feed)
        assertFalse(process.isContinued)
    }

    /** The app goes to the background while the sign-out runs, a little later every time; the composer saves then, whatever ended. */
    @Test
    fun noDraftIsLeftByAComposerThatSavesDuringAnExplicitSignOutOrAfterIt() = (0..40).forEach { rounds ->
        onProcess { process ->
            restore(process, session())
            val composer = ComposerDrafts(process.drafts, checkNotNull(process.feed).reader, process.scope)
            suspend fun save(text: String) = process.scope.launch { composer.save(ComposerDraft(ComposerDraft.Target.Post, text)) }.join()
            save("before")
            assertEquals("before", process.drafts.read(PUBKY)?.text)

            process.graph.engine.signOut()
            process.scope.launch {
                repeat(rounds) { yield() }
                save("during")
            }
            runCurrent()
            assertEquals(AccountState.SignedOut(), process.graph.engine.state.value)
            assertNull("after $rounds rounds", process.drafts.read(PUBKY))
        }
    }

    /** The same composer, still there under the next login. */
    @Test
    fun aDraftIsNeverSavedUnderAnotherLogin() = onProcess { process ->
        val session = restore(process, session())
        val composer = ComposerDrafts(process.drafts, checkNotNull(process.feed).reader, process.scope)
        composer.save(ComposerDraft(ComposerDraft.Target.Post, "mine"))
        refuse(process, session)
        signIn(process, session())
        composer.save(ComposerDraft(ComposerDraft.Target.Post, "late"))
        composer.remove()
        runCurrent()
        assertNull(composer.read())
        assertEquals("the end of a login by itself leaves what was saved", "mine", process.drafts.read(PUBKY)?.text)
    }

    // Writing, as the debug build wires it. The addresses are [FakeSocialObjects]'.

    private val Process.composers get() = checkNotNull(checkNotNull(feed).composers)

    private fun TestScope.compose(process: Process, text: String): ComposerModel {
        process.composers.start(ComposeContext.Post)
        runCurrent()
        return checkNotNull(process.composers.open).also {
            it.textField.setTextAndPlaceCursorAtEnd(text)
            it.textChanged()
        }
    }

    @Test
    fun nothingCanWriteBeforeTheMigrationTheProfileAndThePreferencesHaveLetTheAccountIn() = onProcess { process ->
        val preferences = CompletableDeferred<Unit>()
        val session = session().apply {
            flag = { null }
            legacyData = { true }
            listing = { preferences.await().let { emptyList() } }
        }
        process.drafts.write(PUBKY, ComposerDraft(ComposerDraft.Target.Post, "from before"))
        restore(process, session)
        assertTrue(process.graph.engine.state.value is AccountState.Migrating)
        assertNull(process.feed)
        process.graph.engine.startMigration()
        runCurrent()
        assertTrue("${process.graph.engine.state.value}", process.graph.engine.state.value is AccountState.SignedIn)
        assertNull("its preferences are still read", process.feed)
        assertEquals(emptyList<SentWrite>(), session.writes)

        preferences.complete(Unit)
        runCurrent()
        process.composers.restore()
        runCurrent()
        val composer = checkNotNull(process.composers.open)
        assertEquals("from before", composer.textField.text.toString())
        assertEquals("nothing is sent by itself", emptyList<SentWrite>(), session.writes)
        composer.publish()
        runCurrent()
        assertEquals(1, session.writes.size)
        assertTrue(session.writes.single().url.startsWith("fake://$PUBKY/post/"))
        assertNull(process.drafts.read(PUBKY))
    }

    /** All else is there at once, so only the profile can hold the account back. */
    @Test
    fun nothingCanWriteWhileTheProfileIsStillRead() = onProcess { process ->
        val answer = CompletableDeferred<String>()
        process.profile = { answer.await() }
        val session = restore(process, session())
        assertEquals(AccountState.Restoring, process.graph.engine.state.value)
        assertNothingCanWrite(process, session)

        answer.complete("{}")
        runCurrent()
        assertEquals(1, process.composersMade)
        compose(process, "Hello").publish()
        runCurrent()
        assertEquals(1, session.writes.size)
    }

    @Test
    fun withoutAProfileThereIsNoFeedAndOnlyTheOnboardingCanWrite() = onProcess { process ->
        process.profile = { throw PublicReadException.NotFound() }
        val session = restore(process, session())
        assertTrue(process.graph.engine.state.value is AccountState.ProfileMissing)
        assertNull(process.feed)
        assertNotNull(process.feeds.state.value.onboarding)
        assertEquals(emptyList<SentWrite>(), session.writes)
        assertTrue("and by itself it asks nobody", nexus.requests.isEmpty() && session.reads.isEmpty())
    }

    private fun assertNothingCanWrite(process: Process, session: FakeSession) {
        assertNull(process.feed)
        assertEquals("no composer was made", 0, process.composersMade)
        assertEquals(emptyList<SentWrite>(), session.writes)
        assertTrue(nexus.requests.isEmpty())
    }

    private val endings: Map<String, suspend TestScope.(Process, FakeSession) -> Unit> = mapOf(
        "a sign-out" to { process, _ ->
            process.graph.engine.signOut()
            runCurrent()
        },
        "a refused grant" to { process, session -> refuse(process, session) },
    )

    /** One of each kind is at its first request when the login ends; the tag and the deletion of the second version were to follow. */
    @Test
    fun nothingIsWrittenAfterTheLoginHasEndedNotEvenByTheNextLoginOfTheSameAccount() = endings.forEach { (name, end) ->
        onProcess { process ->
            val old = "fake://$PUBKY/post/M"
            val session = restore(process, session())
            val answer = CompletableDeferred<Unit>()
            session.beforeWrite = { answer.await() }
            session.listing = { if (it == "$old/") listOf("$old/1", "$old/2") else emptyList() }
            val before = process.composers
            compose(process, "Hello #tag").publish()
            assertTrue(before.delete(nexusPost("M", PUBKY)))
            runCurrent()
            assertEquals(2, session.writes.size)

            end(process, session)
            assertNull(name, process.feed)
            assertNull(name, before.open)
            val next = signIn(process, session())
            answer.complete(Unit)
            before.start(ComposeContext.Post)
            assertFalse(before.delete(nexusPost("N", PUBKY)))
            runCurrent()
            assertNull(name, before.open)
            assertNull(name, before.notice)
            assertNull(name, before.deletion)
            assertEquals(name, 2, session.writes.size)
            assertEquals(name, emptyList<SentWrite>(), next.writes)

            compose(process, "Hello again").publish()
            runCurrent()
            assertEquals(name, 1, next.writes.size)
        }
    }

    /** The first of an unfollow's two requests is out when the login ends, and a follow of someone else's. */
    @Test
    fun aFollowThatIsOnItsWayWhenTheLoginEndsShowsWritesAndDropsNothingAfterIt() = endings.forEach { (name, end) ->
        onProcess { process ->
            val session = restore(process, session())
            val answer = CompletableDeferred<Unit>()
            session.beforeWrite = { answer.await() }
            val before = process.composers.follows
            before.toggle("a", nexus = true)
            before.toggle("b", nexus = false)
            runCurrent()
            assertEquals(listOf("fake://$PUBKY/old/follow/a", "fake://$PUBKY/follow/b"), session.writes.map { it.url })

            end(process, session)
            val next = signIn(process, session())
            val reader = checkNotNull(process.feed).reader
            val keys = (followKeys("a", PUBKY) + followKeys("b", PUBKY)).distinct()
            reader.read { repository, epoch -> for (key in keys) repository.cache.write(key, String.serializer(), key, epoch) }
            answer.complete(Unit)
            runCurrent()
            before.toggle("c", nexus = false)
            runCurrent()

            assertTrue(name, before.isFollowing("a", nexus = true) && !before.isFollowing("b", nexus = false) && !before.isFollowing("c", nexus = false))
            assertNull(name, before.lastError)
            assertEquals(name, 2, session.writes.size)
            assertEquals(name, emptyList<SentWrite>(), next.writes)
            for (key in keys) assertNotNull("$name: $key", reader.read { repository, _ -> repository.cache.read(key, String.serializer()) })

            val follows = process.composers.follows
            assertFalse(name, follows.isFollowing("b", nexus = false))
            follows.toggle("b", nexus = false)
            runCurrent()
            assertTrue(name, follows.isFollowing("b", nexus = false))
            assertEquals(name, 1, next.writes.size)
        }
    }

    /** The first of an untag's two requests is out when the login ends, and another tag. */
    @Test
    fun aTagThatIsOnItsWayWhenTheLoginEndsShowsWritesAndDropsNothingAfterIt() = endings.forEach { (name, end) ->
        onProcess { process ->
            val session = restore(process, session())
            val answer = CompletableDeferred<Unit>()
            session.beforeWrite = { answer.await() }
            val before = process.composers.tagging
            val post = TagTarget("a", "1")
            val own = listOf(NexusTag("old", listOf(PUBKY), 1))
            before.toggle(post, "old", own)
            before.add(post, "new", own)
            runCurrent()
            assertEquals(listOf("fake://$PUBKY/tag/old/on/old/fake://a/post/1", "fake://$PUBKY/tag/new/on/fake://a/post/1"), session.writes.map { it.url })

            end(process, session)
            val next = signIn(process, session())
            val reader = checkNotNull(process.feed).reader
            val key = NexusRepository.Key.post("a:1", PUBKY)
            reader.read { repository, epoch -> repository.cache.write(key, String.serializer(), key, epoch) }
            answer.complete(Unit)
            runCurrent()
            before.add(post, "late", own)
            before.own.showWritten(listOf("late"), post)
            runCurrent()

            assertEquals(name, own, before.own.shown(post, own))
            assertNull(name, before.own.lastError)
            assertEquals(name, 2, session.writes.size)
            assertEquals(name, emptyList<SentWrite>(), next.writes)
            assertNotNull(name, reader.read { repository, _ -> repository.cache.read(key, String.serializer()) })

            val tagging = process.composers.tagging
            assertEquals(name, own, tagging.own.shown(post, own))
            tagging.add(post, "new", own)
            runCurrent()
            assertEquals(name, listOf("old", "new"), tagging.own.shown(post, own).map { it.label })
            assertEquals(name, 1, next.writes.size)
        }
    }

    /** The sign-out empties the folder while two uploads still read from it. A third file and the post were to follow. */
    @Test
    fun aSignOutDuringAnUploadSendsNothingMoreSaysNothingAndLeavesNoFile() = onProcess { process ->
        val folder = disk.root.resolve("attachments")
        val session = restore(process, session())
        val answer = CompletableDeferred<Unit>()
        val read = mutableListOf<Int>()
        session.beforeWrite = { write ->
            File(checkNotNull(write.text)).inputStream().use {
                // The request is out, and does not hear of the cancellation.
                withContext(NonCancellable) { answer.await() }
                read += it.readBytes().size
            }
        }
        val before = process.composers
        val composer = compose(process, "Hello")
        composer.attach(List(3) { Document("$it.pdf", ByteArray(it + 1)) }, PickOrigin.DOCUMENTS)
        // They are copied on threads of their own.
        val deadline = System.nanoTime() + 10_000_000_000
        while (composer.attachments.isLoading && System.nanoTime() < deadline) {
            Thread.sleep(5)
            runCurrent()
        }
        assertEquals(3, folder.list().orEmpty().size)
        composer.publish()
        runCurrent()
        assertEquals(2, session.writes.size)

        process.graph.engine.signOut()
        runCurrent()
        assertEquals(AccountState.SignedOut(), process.graph.engine.state.value)
        assertEquals("emptied though it is still read", emptyList<String>(), folder.list().orEmpty().toList())
        assertEquals(emptyList<Int>(), read)

        answer.complete(Unit)
        runCurrent()
        assertEquals("both were read to their end", setOf(1, 2), read.toSet())
        assertEquals("nothing followed", 2, session.writes.size)
        assertFalse("${composer.phase}", composer.phase is ComposerModel.Phase.Failed)
        assertNull(before.open)
        assertNull(before.notice)
        assertEquals(emptyList<String>(), folder.list().orEmpty().toList())
    }

    private class Document(private val name: String, private val bytes: ByteArray) : PickedContent {
        override fun declared() = DeclaredFile(name, bytes.size.toLong())

        override fun open() = bytes.inputStream()

        override fun cancel() = Unit
    }

    /** The profile is read, or already being stored, when the login ends; another status waits for its turn. */
    @Test
    fun aStatusThatIsOnItsWayWhenTheLoginEndsShowsAndWritesNothingAfterIt() = endings.forEach { (name, end) ->
        for (isRead in listOf(false, true)) onProcess { process ->
            val session = restore(process, session())
            val answer = CompletableDeferred<Unit>()
            val json = """{"name":"Viewer"}"""
            val profileUrl = "fake://$PUBKY/profile"
            session.text = { url ->
                if (url == profileUrl && !isRead) answer.await()
                if (url == profileUrl) json else null
            }
            session.beforeWrite = { answer.await() }
            val before = process.composers.profile
            val details = NexusClient.json.decodeFromString(NexusUser.serializer(), Fixtures.userJson(PUBKY, "Viewer")).details
            before.status.set("away", details.indexedAt)
            before.status.set("sick", details.indexedAt)
            runCurrent()
            assertEquals("sick", before.status.shown(details))
            val sent = if (isRead) 1 else 0
            assertEquals(name, sent, session.writes.size)

            end(process, session)
            val next = signIn(process, session())
            next.text = { if (it == profileUrl) json else null }
            answer.complete(Unit)
            runCurrent()
            before.status.set("working", details.indexedAt)
            runCurrent()
            assertEquals(name, details.status.orEmpty(), before.status.shown(details))
            assertNull(name, before.lastError)
            assertEquals(name, sent, session.writes.size)
            assertEquals(name, emptyList<SentWrite>(), next.writes)

            process.composers.profile.status.set("sick", details.indexedAt)
            runCurrent()
            assertEquals(name, 1, next.writes.size)
        }
    }

    /** The next login is another account's: nothing of the picture is left for it, in memory or on the device. */
    @Test
    fun aSavedAvatarGoesWithItsLogin() = endings.forEach { (name, end) ->
        onProcess { process ->
            val session = restore(process, session())
            val before = checkNotNull(process.feed).ownPosts.profile
            val folder = disk.root.resolve("attachments").apply { mkdirs() }
            val (shown, late) = listOf("shown", "late").map { folder.resolve(it).apply { writeText(name) } }
            val stored = ProfileValue("Viewer", null, "pubky://$PUBKY/pub/social/v1/files/A.jpg", null, null)
            before.record(stored, SavedProfile.Picture.Replaced(shown))
            assertEquals(name, SavedProfile.Picture.Replaced(shown), before.picture(PUBKY))

            end(process, session)
            assertNull(name, before.picture(PUBKY))
            assertFalse(name, shown.exists())
            // A save that was on its way.
            before.record(stored, SavedProfile.Picture.Replaced(late))
            assertNull(name, before.picture(PUBKY))
            assertFalse(name, late.exists())

            signIn(process, session(OTHER))
            val next = checkNotNull(process.feed).ownPosts.profile
            assertTrue(name, next.isEmpty)
            assertNull(name, next.picture(PUBKY))
            assertEquals(name, emptyList<String>(), folder.list().orEmpty().toList())
        }
    }

    /** A refused grant purges nothing, so the pick itself has to end. */
    @Test
    fun anAvatarStillBeingPickedGoesWithItsLogin() = endings.forEach { (name, end) ->
        onProcess { process ->
            val session = restore(process, session())
            val folder = disk.root.resolve("attachments")
            StalledPick().use { stalled ->
                process.composers.profile.edit().pick(stalled)
                runCurrent()
                stalled.awaitStall(folder)
                end(process, session)
                assertTrue(name, stalled.isCancelled)
                assertEquals(name, emptyList<String>(), folder.list().orEmpty().toList())
            }
        }
    }

    @Test
    fun aGrantRefusedDuringAPublishEndsAtTheSignInScreenAndTheDraftWaitsForTheSameAccount() = onProcess { process ->
        val session = restore(process, session())
        val composer = compose(process, "Half a thought")
        process.composers.saveDraft()
        session.beforeWrite = { throw GrantException.AuthRejected() }
        composer.publish()
        runCurrent()
        assertEquals(AccountState.SignedOut(), process.graph.engine.state.value)
        assertNull(process.feed)

        signIn(process, session())
        process.composers.restore()
        runCurrent()
        assertEquals("Half a thought", process.composers.open?.textField?.text?.toString())
    }

    @Test
    fun aDraftGoesWithASignOutAndWithAnotherAccount() {
        onProcess { process ->
            restore(process, session())
            compose(process, "Half a thought")
            process.composers.saveDraft()
            runCurrent()
            assertNotNull(process.drafts.read(PUBKY))
            val before = process.composers
            process.graph.engine.signOut()
            before.saveDraft()
            runCurrent()
            assertNull(process.drafts.read(PUBKY))
        }
        onProcess { process ->
            val session = restore(process, session())
            compose(process, "Half a thought")
            process.composers.saveDraft()
            refuse(process, session)
            assertNotNull(process.drafts.read(PUBKY))
            signIn(process, session(OTHER))
            process.composers.restore()
            runCurrent()
            assertNull(process.composers.open)
            assertNull(process.drafts.read(PUBKY))
        }
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "immediate={0}")
        fun dispatching() = listOf(false, true)
    }
}
