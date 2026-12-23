package app.pubky.account

import app.pubky.attachments.AttachmentScratch
import app.pubky.attachments.FakeMediaFiles
import app.pubky.auth.AuthCallbackInbox
import app.pubky.auth.AuthSigner
import app.pubky.auth.WalletOpener
import app.pubky.compose.ComposerDraftStore
import app.pubky.compose.FakeSocialObjects
import app.pubky.compose.VIEWER
import app.pubky.migration.MigrationRecordStore
import app.pubky.moderation.ModerationRules
import app.pubky.nexus.CrateRulesV1MediaNames
import app.pubky.nexus.NexusCache
import app.pubky.nexus.NexusClient
import app.pubky.nexus.NexusConfiguration
import app.pubky.nexus.NexusEndpoints
import app.pubky.nexus.NexusRepository
import app.pubky.notifications.LastReadStore
import app.pubky.onboarding.ANA
import app.pubky.onboarding.Onboarding
import app.pubky.onboarding.Onboarding.Step
import app.pubky.onboarding.OnboardingNexus
import app.pubky.onboarding.OnboardingSnapshot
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/** The onboarding joined to the engine and the feed: when there is one, where it leads, and what is left of it for the next login. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(Parameterized::class)
class OnboardingAccountTest(private val isImmediate: Boolean) {
    @get:Rule
    val disk = TemporaryFolder()
    private val sessions = InMemorySessionStore()
    private val nexus = OnboardingNexus()

    /** One run of the app over what the last one left on the disk. The profile's public address answers what [homeserver] has stored. */
    private inner class Process(test: TestScope, val homeserver: FakeSession) {
        private val io = StandardTestDispatcher(test.testScheduler)
        val scope = CoroutineScope(SupervisorJob() + if (isImmediate) MainLikeDispatcher(io) else io)
        val client = FakeGrantClient().apply { restored = { homeserver } }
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
            preferencesStore = ViewerPreferencesStore(disk.root.resolve("viewer-preferences"), io),
            drafts = ComposerDraftStore(disk.root.resolve("composer-drafts"), io),
            attachments = AttachmentScratch(disk.root.resolve("attachments")),
            lastReads = LastReadStore(disk.root.resolve("marks"), io),
            getPublic = { url -> if (url.endsWith("profile.json")) homeserver.stored[PROFILE] ?: throw PublicReadException.NotFound() else throw PublicReadException.NotFound() },
            clock = FakeClock { test.currentTime },
            ioDispatcher = io,
        )
        private val repository = NexusRepository(
            NexusClient(nexus, io),
            NexusEndpoints(NexusConfiguration.PRODUCTION),
            CrateRulesV1MediaNames,
            NexusCache(disk.root.resolve("nexus-cache"), now = { 1_800_000_000_000L }, ioDispatcher = io),
        )
        val feeds = AccountFeed(
            repository,
            ModerationRules.PRODUCTION,
            pictures = null,
            composers = graph.composers(FakeSocialObjects(), FakeMediaFiles()),
            notifications = graph.notifications(),
        ).also { graph.feed = it }
        val feed get() = feeds.state.value.feed
        val onboarding get() = feeds.state.value.onboarding
        val state get() = graph.engine.state.value
    }

    private fun homeserver() = FakeSession(VIEWER).apply { text = { if (it == PROFILE) stored[it] else SETTINGS } }

    /** The app starts and finds the saved session of [homeserver]'s account. */
    private suspend fun TestScope.launch(homeserver: FakeSession, body: suspend (Process) -> Unit) {
        sessions.write(StoredSession(homeserver.pubky, homeserver.secret))
        val process = Process(this, homeserver)
        try {
            process.graph.engine.start()
            runCurrent()
            body(process)
        } finally {
            process.scope.cancel()
        }
    }

    private fun TestScope.reach(step: Step, process: Process): Onboarding {
        val onboarding = checkNotNull(process.onboarding)
        if (step >= Step.INTERESTS) onboarding.continueFromProfile()
        runCurrent()
        if (step >= Step.SUGGESTIONS) {
            onboarding.continueFromInterests()
            onboarding.suggestions.load(emptyList())
        }
        runCurrent()
        assertEquals(step, onboarding.step)
        return onboarding
    }

    /** As the system's saved state brings it to the next process. */
    private fun Onboarding.killed() = snapshot(process = "the one before")

    @Test
    fun itEndsAtHomeWithTheSameFeedItWroteWithAndALaterLaunchGoesThereAtOnce() = runTest {
        val homeserver = homeserver()
        launch(homeserver) { process ->
            assertTrue(process.state is AccountState.ProfileMissing && process.feed == null)
            val onboarding = reach(Step.SUGGESTIONS, process)
            onboarding.follows.toggle(ANA, nexus = false)
            runCurrent()
            onboarding.finish()
            runCurrent()
            assertTrue(process.state is AccountState.SignedIn)
            val feed = checkNotNull(process.feed)
            assertNull(process.onboarding)
            assertSame(onboarding.follows, feed.composers?.follows)
            assertTrue(feed.arrival.showsWelcome && !feed.ownPosts.profile.isEmpty)
            val notifications = "/v1/user/$VIEWER/notifications"
            assertEquals("notifications wait for the shell", 0, nexus.requestsTo(notifications).size)
            checkNotNull(feed.notifications).onAppear()
            runCurrent()
            assertEquals(1, nexus.requestsTo(notifications).size)
        }
        launch(homeserver) { process ->
            assertTrue(process.state is AccountState.SignedIn && process.onboarding == null)
            assertFalse("the welcome was told", checkNotNull(process.feed).arrival.showsWelcome)
        }
        assertEquals("one profile", 1, homeserver.writes.count { it.url == PROFILE })
    }

    @Test
    fun anAccountWithAProfileHasNone() = runTest {
        val homeserver = homeserver().apply { stored[PROFILE] = """{"name":"Satoshi"}""" }
        launch(homeserver) { process ->
            assertNotNull(process.feed)
            assertNull(process.onboarding)
        }
    }

    /** "Check again", after another client has created the profile. */
    @Test
    fun aProfileThatIsThereAtTheNextCheckEndsIt() = runTest {
        val homeserver = homeserver()
        launch(homeserver) { process ->
            assertNotNull(process.onboarding)
            homeserver.stored[PROFILE] = """{"name":"Satoshi"}"""
            process.graph.engine.retryRestore()
            runCurrent()
            assertTrue(process.state is AccountState.SignedIn && process.onboarding == null)
            assertFalse(checkNotNull(process.feed).arrival.showsWelcome)
            assertTrue(homeserver.writes.none { it.url == PROFILE })
        }
    }

    @Test
    fun afterAProcessDeathItGoesOnAtEachStepAndOnAFreshLaunchOnlyWithoutAProfile() {
        for (step in Step.entries) runTest {
            disk.root.listFiles().orEmpty().forEach { it.deleteRecursively() }
            val homeserver = homeserver()
            lateinit var saved: OnboardingSnapshot
            launch(homeserver) { process ->
                process.onboarding?.interests?.toggle("music")
                saved = reach(step, process).killed()
            }
            for (isEarly in listOf(true, false)) {
                sessions.write(StoredSession(homeserver.pubky, homeserver.secret))
                val process = Process(this, homeserver)
                if (isEarly) process.feeds.resume(saved)
                process.graph.engine.start()
                runCurrent()
                if (!isEarly) process.feeds.resume(saved)
                runCurrent()
                assertNull("$step, $isEarly", process.feed)
                val onboarding = checkNotNull(process.onboarding)
                assertEquals(step to listOf("music"), onboarding.step to onboarding.interests.selected)
                process.scope.cancel()
            }
            launch(homeserver) { process -> assertEquals(step == Step.PROFILE, process.onboarding != null) }
            launch(homeserver) { process ->
                process.feeds.resume(saved)
                runCurrent()
                val onboarding = checkNotNull(process.onboarding)
                if (onboarding.step == Step.PROFILE) onboarding.continueFromProfile()
                runCurrent()
                if (onboarding.step == Step.INTERESTS) onboarding.continueFromInterests()
                onboarding.suggestions.load(onboarding.interests.selected)
                runCurrent()
                onboarding.finish()
                runCurrent()
                assertTrue("$step", process.state is AccountState.SignedIn && process.feed?.arrival?.showsWelcome == true)
            }
            assertEquals("one profile", 1, homeserver.writes.count { it.url == PROFILE })
        }
    }

    /** A rotation brings the saved state back too, in the process that made it. */
    @Test
    fun aRotationChangesNothing() = runTest {
        launch(homeserver()) { process ->
            val onboarding = reach(Step.INTERESTS, process)
            process.feeds.resume(checkNotNull(process.feeds.interrupt()))
            assertSame(onboarding, process.onboarding)
            onboarding.continueFromInterests()
            onboarding.suggestions.load(emptyList())
            runCurrent()
            val saved = checkNotNull(process.feeds.interrupt())
            onboarding.finish()
            runCurrent()
            process.feeds.resume(saved)
            assertNotNull("Home stays", process.feed)
        }
    }

    @Test
    fun whatAnotherAccountWasAtIsNotGoneOnWith() = runTest {
        lateinit var saved: OnboardingSnapshot
        launch(homeserver()) { saved = reach(Step.INTERESTS, it).killed().copy(pubky = "someone-else") }
        launch(homeserver()) { process ->
            process.feeds.resume(saved)
            runCurrent()
            assertEquals(Step.PROFILE, process.onboarding?.step)
        }
    }

    /** At each step something is on its way when the login ends; its answer comes when the same account is there again. */
    @Test
    fun nothingOfAnOnboardingIsLeftForTheNextLogin() {
        for (step in Step.entries) for (isRefused in listOf(false, true)) runTest {
            disk.root.listFiles().orEmpty().forEach { it.deleteRecursively() }
            val homeserver = homeserver()
            launch(homeserver) { process ->
                val onboarding = reach(step, process)
                onboarding.interests.toggle("music")
                val feedReader = onboarding.follows
                val answer = CompletableDeferred<Unit>()
                homeserver.beforeWrite = { answer.await() }
                nexus.before = { answer.await() }
                when (step) {
                    Step.PROFILE -> onboarding.continueFromProfile()
                    Step.INTERESTS -> onboarding.interests.loadPopular()
                    Step.SUGGESTIONS -> onboarding.followAll()
                }
                runCurrent()
                val written = homeserver.writes.size
                if (isRefused) {
                    homeserver.beforeWrite = { throw GrantException.AuthRejected() }
                    onboarding.follows.toggle("somebody", nexus = false)
                } else {
                    process.graph.engine.signOut()
                }
                runCurrent()
                assertTrue("$step", process.state is AccountState.SignedOut)
                assertTrue(process.onboarding == null && process.feed == null)

                val next = homeserver()
                process.graph.engine.signIn(AuthSigner.RING)
                runCurrent()
                process.client.flows.last().approveWith(next)
                runCurrent()
                nexus.before = {}
                answer.complete(Unit)
                runCurrent()
                val fresh = process.onboarding
                assertTrue("$step", next.writes.isEmpty())
                assertTrue(homeserver.writes.size <= written + 1)
                assertFalse(feedReader.isFollowing(ANA, nexus = false))
                assertNull(onboarding.notice)
                if (fresh != null) {
                    assertEquals(Step.PROFILE to emptyList<String>(), fresh.step to fresh.interests.selected)
                    assertTrue(fresh !== onboarding && fresh.notice == null && fresh.follows.followed.isEmpty())
                }
            }
            nexus.before = {}
        }
    }

    companion object {
        private const val PROFILE = "fake://$VIEWER/profile"
        private const val SETTINGS = """{"privacy":{"blurCensored":false},"updatedAt":1,"version":1}"""

        @JvmStatic
        @Parameterized.Parameters(name = "immediate {0}")
        fun dispatching() = listOf(false, true)
    }
}
