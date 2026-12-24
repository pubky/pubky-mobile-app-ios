package app.pubky.notifications

import app.pubky.Feed
import app.pubky.account.AccountFeed
import app.pubky.account.AccountGraph
import app.pubky.account.AccountState
import app.pubky.account.FakeClock
import app.pubky.account.FakeGrantClient
import app.pubky.account.FakeWallets
import app.pubky.account.MainLikeDispatcher
import app.pubky.account.ProfileMarkStore
import app.pubky.attachments.AttachmentScratch
import app.pubky.auth.AuthCallbackInbox
import app.pubky.auth.AuthSigner
import app.pubky.auth.WalletOpener
import app.pubky.compose.ComposerDraftStore
import app.pubky.migration.MigrationRecordStore
import app.pubky.moderation.ModerationRules
import app.pubky.nexus.CrateRulesV1MediaNames
import app.pubky.nexus.NexusCache
import app.pubky.nexus.NexusClient
import app.pubky.nexus.NexusConfiguration
import app.pubky.nexus.NexusEndpoints
import app.pubky.nexus.NexusRepository
import app.pubky.preferences.ViewerPreferencesStore
import app.pubky.rustadapter.GrantException
import app.pubky.rustadapter.PublicReadException
import app.pubky.session.FakeSession
import app.pubky.session.InMemoryPendingFlowStore
import app.pubky.session.InMemorySessionStore
import app.pubky.session.StoredSession
import app.pubky.signup.HomegateService
import app.pubky.signup.InMemoryPendingInviteStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The notifications as part of an account's feed: whose they are, and what is left of them when its login ends. */
@OptIn(ExperimentalCoroutinesApi::class)
class NotificationsAccountTest {
    @get:Rule
    val disk = TemporaryFolder()
    private val sessions = InMemorySessionStore()
    private val nexus = NotificationNexus()
    private val home = LastReadHome()
    private val marks get() = disk.root.resolve("marks").list().orEmpty().toList()

    private inner class Process(private val test: TestScope) {
        private val io = StandardTestDispatcher(test.testScheduler)
        private fun directory(name: String) = disk.root.resolve(name)
        val scope = CoroutineScope(SupervisorJob() + MainLikeDispatcher(io))
        val client = FakeGrantClient()
        val graph = AccountGraph(
            scope = scope,
            client = client,
            sessions = sessions,
            pendingFlows = InMemoryPendingFlowStore(),
            invites = InMemoryPendingInviteStore(),
            homegate = HomegateService({ error("no test here signs up") }),
            wallets = WalletOpener(FakeWallets()),
            inbox = AuthCallbackInbox(),
            migrationRecords = MigrationRecordStore(directory("migration"), io),
            profileMarks = ProfileMarkStore(directory("profile-exists"), io),
            preferencesStore = ViewerPreferencesStore(directory("viewer-preferences"), io),
            drafts = ComposerDraftStore(directory("composer-drafts"), io),
            attachments = AttachmentScratch(directory("attachments")),
            lastReads = LastReadStore(directory("marks"), io),
            getPublic = { if (it.endsWith("profile.json")) "{}" else throw PublicReadException.NotFound() },
            clock = FakeClock { test.currentTime },
            ioDispatcher = io,
        )
        private val repository = NexusRepository(
            NexusClient(nexus, io), NexusEndpoints(NexusConfiguration.PRODUCTION), CrateRulesV1MediaNames, NexusCache(directory("cache"), ioDispatcher = io),
        )
        private val feeds = AccountFeed(repository, ModerationRules.PRODUCTION, pictures = null, notifications = graph.notifications()).also { graph.feed = it }
        val feed: Feed? get() = feeds.state.value.feed

        /** Opens the list of the account signed in. */
        fun read(): Notifications = checkNotNull(feed?.notifications).also {
            it.onAppear()
            test.runCurrent()
            it.markSeen()
            test.runCurrent()
        }
    }

    private fun onProcess(body: suspend TestScope.(Process) -> Unit) = runTest {
        val process = Process(this)
        try {
            body(process)
        } finally {
            process.scope.cancel()
        }
    }

    private suspend fun TestScope.restore(process: Process): FakeSession {
        val session = home.session()
        sessions.write(StoredSession(session.pubky, session.secret))
        process.client.restored = { session }
        process.graph.engine.start()
        runCurrent()
        return session
    }

    private fun TestScope.signIn(process: Process): FakeSession {
        val session = home.session()
        process.graph.engine.signIn(AuthSigner.RING)
        runCurrent()
        process.client.flows.last().approveWith(session)
        runCurrent()
        return session
    }

    @Test
    fun aSignOutRemovesTheMarkAndTheNextLoginStartsFromTheHomeservers() = onProcess { process ->
        restore(process)
        val first = process.read()
        assertEquals(listOf("$VIEWER.json"), marks)
        process.graph.engine.signOut()
        runCurrent()
        assertEquals(emptyList<String>(), marks)
        assertEquals(NotificationsState(), first.state.value)

        signIn(process)
        val second = checkNotNull(process.feed?.notifications)
        assertNotSame(first, second)
        second.onAppear()
        runCurrent()
        assertEquals("what this account read before", 0, second.state.value.unreadCount)
    }

    @Test
    fun aRefusedGrantLeavesTheMarkAndTheNextLoginGoesOnFromIt() = onProcess { process ->
        val session = restore(process)
        val ended = process.read()
        session.text = { throw GrantException.AuthRejected() }
        ended.syncLastRead()
        runCurrent()
        assertNull(process.feed)
        assertEquals(listOf("$VIEWER.json"), marks)
        assertEquals(NotificationsState(), ended.state.value)

        // The homeserver never got it.
        home.mark = null
        signIn(process)
        val next = checkNotNull(process.feed?.notifications)
        next.onAppear()
        runCurrent()
        assertEquals("what this account read before", 0, next.state.value.unreadCount)
    }

    @Test
    fun aMarkUnderWayWhenTheUserSignsOutIsNotFollowedByAnotherNorSaved() = onProcess { process ->
        val session = restore(process)
        val gate = CompletableDeferred<Unit>()
        val answer = session.text
        val model = checkNotNull(process.feed?.notifications)
        model.onAppear()
        runCurrent()
        session.text = { url -> gate.await().let { _ -> answer(url) } }
        model.markSeen()
        runCurrent()
        process.graph.engine.signOut()
        runCurrent()
        gate.complete(Unit)
        runCurrent()
        assertEquals(emptyList<Any>(), session.writes.filter { it.url == LAST_READ_URL })
        assertNull(home.mark)
        assertEquals(emptyList<String>(), marks)
    }

    @Test
    fun aLaunchWithoutASessionIsNoSignOutAndLeavesTheMark() = onProcess { process ->
        disk.root.resolve("marks").mkdirs()
        disk.root.resolve("marks/$VIEWER.json").writeText("""{"pubky":"$VIEWER","lastSeen":1}""")
        process.graph.engine.start()
        runCurrent()
        assertEquals(AccountState.SignedOut(), process.graph.engine.state.value)
        assertEquals(listOf("$VIEWER.json"), marks)
    }
}
