package app.pubky.account

import app.pubky.attachments.AttachmentScratch
import app.pubky.auth.AuthCallbackInbox
import app.pubky.auth.AuthSigner
import app.pubky.auth.WalletOpener
import app.pubky.compose.ComposerDraft
import app.pubky.compose.ComposerDraftStore
import app.pubky.migration.MigrationRecordStore
import app.pubky.notifications.LastReadStore
import app.pubky.preferences.ViewerPreferencesState
import app.pubky.preferences.ViewerPreferencesState.Known
import app.pubky.preferences.ViewerPreferencesState.NotKnown
import app.pubky.preferences.ViewerPreferencesState.Unavailable
import app.pubky.preferences.ViewerPreferencesStore
import app.pubky.rustadapter.GrantException
import app.pubky.rustadapter.PublicReadException
import app.pubky.search.RecentSearchStore
import app.pubky.session.FakeSession
import app.pubky.session.InMemoryPendingFlowStore
import app.pubky.session.InMemorySessionStore
import app.pubky.session.PUBKY
import app.pubky.session.SessionRead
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.io.IOException

private const val OTHER = "synthetic-other"

/** The engine and the preferences joined, over fakes; each test runs with both dispatchers, as [EngineTest]'s do. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(Parameterized::class)
class AccountGraphTest(private val isImmediate: Boolean) {
    @get:Rule
    val disk = TemporaryFolder()
    private val sessions = InMemorySessionStore()
    private val copies get() = disk.root.resolve("viewer-preferences").list().orEmpty().toSet()

    /** One run of the app over the same records. */
    private inner class Process(test: TestScope) {
        private val io = StandardTestDispatcher(test.testScheduler)
        val scope = CoroutineScope(SupervisorJob() + if (isImmediate) MainLikeDispatcher(io) else io)
        val client = FakeGrantClient()
        val publicReads = mutableListOf<String>()
        val attachments = AttachmentScratch(disk.root.resolve("attachments"))
        val drafts = ComposerDraftStore(disk.root.resolve("composer-drafts"), io)
        val lastReads = LastReadStore(disk.root.resolve("notifications-last-seen"), io)
        val searches = RecentSearchStore(disk.root.resolve("recent-searches"), io)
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
            drafts = drafts,
            attachments = attachments,
            recentSearches = searches,
            lastReads = lastReads,
            getPublic = {
                publicReads += it
                if (it.endsWith("profile.json")) "{}" else throw PublicReadException.NotFound()
            },
            clock = FakeClock { test.currentTime },
            ioDispatcher = io,
        )
        val state get() = graph.engine.state.value
        val preferences: ViewerPreferencesState get() = graph.preferences.state.value

        /** Whether the shell may be drawn: what [AccountRoot] goes by. */
        val showsShell get() = state is AccountState.SignedIn && statusOf(state, preferences) == null
        val status get() = statusOf(state, preferences)
    }

    private fun onProcess(body: suspend TestScope.(Process) -> Unit) = runTest {
        val process = Process(this)
        try {
            body(process)
        } finally {
            process.scope.cancel()
        }
    }

    private fun session(pubky: String = PUBKY, blurs: Boolean = false) = FakeSession(pubky).apply {
        text = { """{"privacy":{"blurCensored":$blurs},"updatedAt":1,"version":1}""" }
    }

    private fun FakeSession.goOffline() {
        text = { throw GrantException.Network() }
        listing = { throw GrantException.Network() }
    }

    private suspend fun TestScope.restore(process: Process, session: FakeSession): FakeSession {
        sessions.write(StoredSession(session.pubky, session.secret))
        process.client.restored = { session }
        process.graph.engine.start()
        runCurrent()
        return session
    }

    private fun TestScope.signIn(process: Process, session: FakeSession) {
        process.graph.engine.signIn(AuthSigner.RING)
        runCurrent()
        process.client.flows.last().approveWith(session)
        runCurrent()
    }

    private fun known(pubky: String = PUBKY, blurs: Boolean = false, fresh: Boolean = true) = Known(pubky, blurs, emptySet(), fresh)

    @Test
    fun withNothingSavedItStartsSignedOutAndAsksNoServer() = onProcess { process ->
        assertEquals(AccountState.Launching, process.state)
        process.graph.engine.start()
        runCurrent()
        assertEquals(AccountState.SignedOut(), process.state)
        assertEquals(emptyList<String>(), process.publicReads + process.client.restoredSecrets + process.client.restoredFlowStates)
        assertEquals(0, process.client.requests.size)
    }

    @Test
    fun theShellWaitsForThePreferencesOfASignIn() = onProcess { process ->
        process.graph.engine.start()
        runCurrent()
        val gate = CompletableDeferred<Unit>()
        val session = session().apply { listing = { gate.await().let { emptyList() } } }
        signIn(process, session)
        assertTrue("${process.state}", process.state is AccountState.SignedIn)
        assertEquals(restoringCopy, process.status)
        assertFalse(process.showsShell)
        assertTrue("blurs meanwhile", process.graph.viewerPolicy.blursModerated)

        gate.complete(Unit)
        runCurrent()
        assertEquals(known(), process.preferences)
        assertTrue(process.showsShell)
        assertFalse(process.graph.viewerPolicy.blursModerated)
    }

    @Test
    fun preferencesThatCannotBeReadWithholdTheShellUntilARetryReadsThem() = onProcess { process ->
        val session = restore(process, session().apply { goOffline() })
        assertEquals(Unavailable, process.preferences)
        assertEquals(preferencesUnavailableCopy, process.status)
        process.graph.retry()
        runCurrent()
        assertEquals(preferencesUnavailableCopy, process.status)

        val online = session()
        session.text = online.text
        session.listing = online.listing
        process.graph.retry()
        runCurrent()
        assertTrue(process.showsShell)
        assertEquals("the session is not restored again", 1, process.client.restoredSecrets.size)
    }

    @Test
    fun aRetryBeforeSigningInRestoresAgain() = onProcess { process ->
        process.client.restoreFailure = GrantException.Network()
        restore(process, session())
        assertEquals(AccountState.RestoreFailed(RestoreFailure.HOMESERVER_UNREACHABLE), process.state)
        process.client.restoreFailure = null
        process.graph.retry()
        runCurrent()
        assertTrue(process.showsShell)
    }

    @Test
    fun aReturnReadsThemAgainAndNeverTakesTheShellAway() = onProcess { process ->
        val session = restore(process, session(blurs = false))
        val reads = session.reads.size
        val changed = session(blurs = true).text
        val gate = CompletableDeferred<Unit>()
        session.text = { gate.await().let { _ -> changed(it) } }
        process.graph.onReturn()
        runCurrent()
        assertEquals(2 * reads, session.reads.size)
        assertTrue("while it reads", process.showsShell)
        gate.complete(Unit)
        runCurrent()
        assertEquals(known(blurs = true), process.preferences)

        session.goOffline()
        process.graph.onReturn()
        runCurrent()
        assertEquals(known(blurs = true, fresh = false), process.preferences)
        assertTrue("offline", process.showsShell)
    }

    @Test
    fun aReturnWhileSignedOutReadsNothing() = onProcess { process ->
        val session = restore(process, session())
        process.graph.engine.signOut()
        runCurrent()
        val reads = session.reads.size
        process.graph.onReturn()
        runCurrent()
        assertEquals(reads, session.reads.size)
        assertEquals(NotKnown, process.preferences)
    }

    @Test
    fun anotherAccountStartsWithoutThePreferencesOfTheFirst() = onProcess { process ->
        restore(process, session())
        assertEquals(setOf("$PUBKY.json"), copies)
        process.graph.engine.signOut()
        runCurrent()
        val other = session(OTHER).apply { goOffline() }
        signIn(process, other)
        assertEquals(OTHER, (process.state as AccountState.SignedIn).login.owner)
        assertEquals(Unavailable, process.preferences)
        assertTrue(process.graph.viewerPolicy.blursModerated)
        assertFalse(process.showsShell)
    }

    @Test
    fun signingOutRemovesThePreferencesCopyAlsoWhileTheyAreUnavailable() = onProcess { process ->
        restore(process, session())
        assertEquals(setOf("$PUBKY.json"), copies)
        process.graph.engine.signOut()
        runCurrent()
        assertEquals(emptySet<String>(), copies)
        assertEquals(NotKnown, process.preferences)
        assertEquals(SessionRead.Absent, sessions.read())

        signIn(process, session().apply { goOffline() })
        assertEquals(preferencesUnavailableCopy, process.status)
        process.graph.engine.signOut()
        runCurrent()
        assertEquals(AccountState.SignedOut(), process.state)
    }

    @Test
    fun aGrantRefusedDuringTheReadEndsTheLogin() = onProcess { process ->
        val session = restore(process, session().apply { text = { throw GrantException.AuthRejected() } })
        assertEquals(AccountState.SignedOut(), process.state)
        assertNull(process.status)
        assertTrue(session.closed)
        assertEquals(SessionRead.Absent, sessions.read())
        assertFalse(process.showsShell)
    }

    @Test
    fun aGrantRefusedDuringAReloadEndsThePolicysAnswersAndKeepsTheCopy() = onProcess { process ->
        val muted = "someone".padEnd(52, 'y')
        val session = restore(process, session().apply { listing = { listOf("$it$muted.json") } })
        assertFalse(process.graph.viewerPolicy.blursModerated)
        assertEquals(setOf(muted), process.graph.viewerPolicy.mutedAuthors)

        session.text = { throw GrantException.AuthRejected() }
        process.graph.onReturn()
        runCurrent()
        assertEquals(AccountState.SignedOut(), process.state)
        assertEquals(NotKnown, process.preferences)
        assertTrue(process.graph.viewerPolicy.blursModerated)
        assertEquals(emptySet<String>(), process.graph.viewerPolicy.mutedAuthors)
        assertEquals(setOf("$PUBKY.json"), copies)
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "immediate={0}")
        fun dispatching() = listOf(false, true)
    }

    @Test
    fun aDraftStaysWhenTheLoginEndsByItselfAndGoesWithASignOutOrAnotherAccount() = onProcess { process ->
        val draft = ComposerDraft(ComposerDraft.Target.Post, "unsent")
        val refused = restore(process, session())
        process.drafts.write(PUBKY, draft)
        refused.text = { throw GrantException.AuthRejected() }
        process.graph.onReturn()
        runCurrent()
        assertEquals(AccountState.SignedOut(), process.state)
        signIn(process, session())
        assertEquals(draft, process.drafts.read(PUBKY))

        process.graph.engine.signOut()
        runCurrent()
        assertNull(process.drafts.read(PUBKY))

        process.drafts.write(PUBKY, draft)
        signIn(process, session(OTHER))
        assertNull("as every other record of it", process.drafts.read(PUBKY))
    }

    /** iOS's `AccountScope`: only its sign-out clears the recent searches, and then those of every account. */
    @Test
    fun recentSearchesStayWhenALoginEndsByItselfAndForAnotherAccountAndGoWithASignOut() = onProcess { process ->
        suspend fun saved(pubky: String) = process.searches.of(pubky).also { it.load() }.terms.value
        val refused = restore(process, session())
        process.searches.of(PUBKY).remember("first")
        refused.text = { throw GrantException.AuthRejected() }
        process.graph.onReturn()
        runCurrent()
        assertEquals(AccountState.SignedOut(), process.state)
        signIn(process, session(OTHER))
        process.searches.of(OTHER).remember("second")
        assertEquals(listOf("first") to listOf("second"), saved(PUBKY) to saved(OTHER))

        process.graph.engine.signOut()
        runCurrent()
        assertEquals(emptyList<String>() to emptyList<String>(), saved(PUBKY) to saved(OTHER))
    }

    /** iOS's `sessionRejected` and `removeAccountDefaultsAndMedia`: only an explicit sign-out removes the read marks, and then everybody's. */
    @Test
    fun readMarksStayWhenALoginEndsByItselfAndGoWithASignOut() = onProcess { process ->
        suspend fun saved(pubky: String) = process.lastReads.of(pubky).read()
        val refused = restore(process, session())
        process.lastReads.of(PUBKY).write(1)
        process.lastReads.of(OTHER).write(2)
        refused.text = { throw GrantException.AuthRejected() }
        process.graph.onReturn()
        runCurrent()
        assertEquals(AccountState.SignedOut(), process.state)
        assertEquals("refused", 1L to 2L, saved(PUBKY) to saved(OTHER))

        // One that has passed no gate here yet.
        signIn(process, FakeSession("synthetic-third").apply { flag = { throw GrantException.AuthRejected() } })
        assertEquals(AccountState.SignedOut(SignInNotice.InsufficientPermissions), process.state)
        assertEquals("refused at the gate", 1L to 2L, saved(PUBKY) to saved(OTHER))

        signIn(process, session(OTHER))
        assertEquals("another account", 1L to 2L, saved(PUBKY) to saved(OTHER))

        process.graph.engine.signOut()
        runCurrent()
        assertEquals("signed out", null to null, saved(PUBKY) to saved(OTHER))
    }

    @Test
    fun aSavedSessionThatIsRefusedAtTheStartLeavesTheReadMarks() = onProcess { process ->
        process.lastReads.of(PUBKY).write(1)
        process.client.restoreFailure = GrantException.AuthRejected()
        restore(process, session())
        assertEquals(AccountState.SignedOut(), process.state)
        assertEquals(1L, process.lastReads.of(PUBKY).read())
    }

    @Test
    fun aSignOutRemovesTheFilesPickedForADraftAndStopsTheCopiesUnderWay() = onProcess { process ->
        restore(process, session())
        val directory = disk.root.resolve("attachments")
        val generation = process.attachments.generation
        process.attachments.create(generation).second.close()
        assertEquals(1, directory.list().orEmpty().size)

        process.graph.engine.signOut()
        runCurrent()
        assertEquals(emptyList<String>(), directory.list().orEmpty().toList())
        assertThrows("a copy that began before", IOException::class.java) { process.attachments.create(generation) }
    }
}
