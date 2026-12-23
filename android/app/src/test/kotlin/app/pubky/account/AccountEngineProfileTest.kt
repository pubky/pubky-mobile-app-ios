package app.pubky.account

import app.pubky.auth.AuthCallback
import app.pubky.migration.MigrationStage
import app.pubky.rustadapter.GrantException
import app.pubky.rustadapter.PublicReadException
import app.pubky.session.FakeSession
import app.pubky.session.PUBKY
import app.pubky.session.REVISION
import app.pubky.session.SECRET
import app.pubky.session.SessionLogin
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

/** The engine from the moment the migration gate has passed: account data, then the check for a profile. */
@OptIn(ExperimentalCoroutinesApi::class)
class AccountEngineProfileTest(dispatching: String) : EngineTest(dispatching) {
    private val url = "pubky://$PUBKY/pub/social/v1/profile.json"
    private val missing = AccountState.ProfileMissing(SessionLogin(PUBKY, epoch = 1))
    private val notChecked = AccountState.RestoreFailed(RestoreFailure.PROFILE_NOT_CHECKED)
    private val timedOut = AccountState.RestoreFailed(RestoreFailure.PROFILE_CHECK_TIMED_OUT)
    private val timeout = AccountEngine.PROFILE_CHECK_TIMEOUT.inWholeMilliseconds

    /** The login of the first session a process installs. */
    private val firstLogin = SessionLogin(PUBKY, 1)

    private val noProfile: suspend () -> String = { throw PublicReadException.NotFound() }
    private val offline: suspend () -> String = { throw PublicReadException.Unreachable() }

    private fun TestScope.act(action: () -> Unit) {
        action()
        runCurrent()
    }

    private fun TestScope.signInTo(p: Process, session: FakeSession = FakeSession()): FakeSession {
        launch(p)
        signIn(p)
        return approve(p, session)
    }

    /** What a refused call does: the holder drops the session and tells the engine. */
    private suspend fun TestScope.refuse(p: Process) {
        runCatching { p.holder.perform(firstLogin) { throw GrantException.AuthRejected() } }
        runCurrent()
    }

    /** Every state in which a session is held and the profile is not settled, by the read that leads there. */
    private val unsettled: Map<AccountState, suspend () -> String> = mapOf(
        AccountState.Restoring to { awaitCancellation() },
        notChecked to offline,
        missing to noProfile,
    )

    // The answers

    @Test
    fun anExistingProfileSignsInOnceTheAccountsDataIsActivated() = onProcess { p ->
        val answer = CompletableDeferred<String>()
        p.profile = { answer.await() }
        val activating = CompletableDeferred<Unit>()
        p.activateAccountData = { activating.await() }
        val session = signInTo(p)
        assertEquals(AccountState.Restoring, p.state)
        assertEquals(listOf(PUBKY), p.activated)
        assertTrue("the data first", p.profileReads.isEmpty())
        activating.complete(Unit)
        runCurrent()
        assertEquals(AccountState.Restoring, p.state)
        assertEquals(listOf(url), p.profileReads)
        assertFalse(p.marks.isMarked(PUBKY))

        // Whatever the file holds.
        answer.complete("not a profile")
        runCurrent()
        assertEquals(AccountState.SignedIn(firstLogin), p.state)
        assertTrue(p.marks.isMarked(PUBKY))
        assertSame(session, p.holder.perform(firstLogin) { it })
        advanceTimeBy(2 * timeout)
        assertEquals("the deadline is over", AccountState.SignedIn(firstLogin), p.state)
    }

    @Test
    fun aMissingProfileIsAStateOfItsOwnThatCanBeCheckedAgain() = onProcess { p ->
        p.profile = noProfile
        val session = signInTo(p)
        assertEquals(missing, p.state)
        act(p.engine::retryRestore)
        assertEquals(missing, p.state)
        assertEquals("read again", listOf(url, url), p.profileReads)
        assertFalse(p.marks.isMarked(PUBKY))

        p.profile = { "{}" }
        act(p.engine::retryRestore)
        assertEquals(AccountState.SignedIn(firstLogin), p.state)
        assertSame(session, p.holder.perform(firstLogin) { it })
    }

    @Test
    fun anyOtherAnswerIsUnknownAndKeepsTheSession() = onProcess { p ->
        val failures = listOf(
            PublicReadException.Unreachable(), PublicReadException.Status(500), PublicReadException.Status(403),
            PublicReadException.Invalid(), IllegalStateException("Fake"), PublicReadException.RecordUnresolved(),
            PublicReadException.HomeserverUnreachable(),
        )
        p.profile = { throw failures[0] }
        val session = signInTo(p)
        for ((index, failure) in failures.withIndex()) {
            p.profile = { throw failure }
            if (index > 0) act(p.engine::retryRestore)
            assertEquals("$failure", notChecked, p.state)
            assertEquals("a failed read is not kept", index + 1, p.profileReads.size)
        }
        assertNotNull(saved())
        assertFalse(session.closed)
        assertFalse(p.marks.isMarked(PUBKY))
    }

    @Test
    fun aRetryUsesTheSessionThatIsHeld() = onProcess { p ->
        save()
        val session = FakeSession()
        p.client.restored = { session }
        p.profile = offline
        assertEquals(notChecked, launch(p))
        p.profile = { "{}" }
        act(p.engine::retryRestore)
        assertEquals(AccountState.SignedIn(firstLogin), p.state)
        assertEquals("restored once", 1, p.client.restoredSecrets.size)
        assertSame(session, p.holder.perform(firstLogin) { it })
        assertFalse(session.closed)
        assertEquals(listOf(PUBKY, PUBKY), p.activated)
    }

    @Test
    fun anAccountWhoseDataCannotBeActivatedIsNotLetIn() = onProcess { p ->
        p.activateAccountData = { throw IllegalStateException("Fake") }
        signInTo(p)
        assertEquals(notChecked, p.state)
        assertTrue(p.profileReads.isEmpty())
        p.activateAccountData = {}
        act(p.engine::retryRestore)
        assertTrue(p.state is AccountState.SignedIn)
    }

    // The deadline and the shared read

    @Test
    fun aRetryWaitsForTheReadThatIsStillOut() = onProcess { p ->
        val answer = CompletableDeferred<String>()
        p.profile = { answer.await() }
        signInTo(p)
        advanceTimeBy(timeout - 1)
        runCurrent()
        assertEquals(AccountState.Restoring, p.state)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(timedOut, p.state)

        act(p.engine::retryRestore)
        act(p.engine::retryRestore)
        assertEquals(AccountState.Restoring, p.state)
        advanceTimeBy(timeout)
        runCurrent()
        assertEquals("each wait has its own deadline", timedOut, p.state)

        act(p.engine::retryRestore)
        answer.complete("{}")
        runCurrent()
        assertTrue(p.state is AccountState.SignedIn)
        assertEquals("one read", listOf(url), p.profileReads)
    }

    @Test
    fun anAnswerAfterTheDeadlineWaitsForTheRetryUnlessItFailed() = runTest {
        val late = mapOf<suspend () -> String, (AccountState) -> Boolean>(
            suspend { "{}" } to { it is AccountState.SignedIn },
            noProfile to { it == missing },
        )
        for ((answer, isExpected) in late) {
            val p = Process(this)
            val arrives = CompletableDeferred<Unit>()
            p.profile = { arrives.await(); answer() }
            signInTo(p)
            advanceTimeBy(timeout)
            runCurrent()
            arrives.complete(Unit)
            runCurrent()
            assertEquals("nothing moves by itself", timedOut, p.state)
            assertFalse("no mark", p.marks.isMarked(PUBKY))
            act(p.engine::retryRestore)
            assertTrue("${p.state}", isExpected(p.state))
            assertEquals("no second read", 1, p.profileReads.size)
            act(p.engine::signOut)
            p.kill()
        }

        val p = Process(this)
        val fails = CompletableDeferred<Unit>()
        p.profile = { fails.await(); offline() }
        signInTo(p)
        advanceTimeBy(timeout)
        fails.complete(Unit)
        runCurrent()
        assertEquals(timedOut, p.state)
        p.profile = { "{}" }
        act(p.engine::retryRestore)
        assertTrue(p.state is AccountState.SignedIn)
        assertEquals(2, p.profileReads.size)
        p.kill()
    }

    @Test
    fun aLateAnswerForAnEndedSessionChangesNothing() = onProcess { p ->
        val old = CompletableDeferred<String>()
        p.profile = { old.await() }
        val first = signInTo(p)
        advanceTimeBy(timeout)
        runCurrent()
        act(p.engine::signOut)
        assertEquals(signedOut(), p.state)
        assertDiscarded(first)

        // Another account, whose own read is out when the old one ends.
        val own = CompletableDeferred<String>()
        p.profile = { own.await() }
        signIn(p)
        approve(p, FakeSession(pubky = "someone-else"))
        old.complete("{}")
        runCurrent()
        assertEquals(AccountState.Restoring, p.state)
        assertFalse(p.marks.isMarked(PUBKY))
        assertFalse(p.marks.isMarked("someone-else"))
        assertEquals(listOf(url, "pubky://someone-else/pub/social/v1/profile.json"), p.profileReads)

        own.completeExceptionally(PublicReadException.NotFound())
        runCurrent()
        assertEquals("someone-else", (p.state as AccountState.ProfileMissing).login.owner)
        assertEquals(listOf(PUBKY, "someone-else"), p.activated)
    }

    // A refused grant

    @Test
    fun aRefusedGrantEndsTheLoginWhereverTheCheckStands() = runTest {
        for ((state, answer) in unsettled) {
            val p = Process(this)
            p.profile = answer
            val session = signInTo(p)
            assertEquals(state, p.state)
            act { p.holder.onRejected(SessionLogin(PUBKY, 7)) }
            assertEquals("another login's", state, p.state)

            refuse(p)
            assertEquals("$state", signedOut(), p.state)
            assertNull(saved())
            assertTrue(session.closed)
            assertEquals(0, session.signOuts)
            assertEquals("account data stays", 0, p.removedAccountData)
            advanceTimeBy(2 * timeout)
            assertEquals("no deadline is left", signedOut(), p.state)

            p.profile = { "{}" }
            signIn(p)
            approve(p)
            assertTrue(p.state is AccountState.SignedIn)
            act(p.engine::signOut)
            p.kill()
        }
    }

    @Test
    fun aGrantRefusedWhileTheProfileIsReadDiscardsTheAnswer() = onProcess { p ->
        val answer = CompletableDeferred<String>()
        p.profile = { answer.await() }
        signInTo(p)
        refuse(p)
        answer.complete("{}")
        runCurrent()
        assertEquals(signedOut(), p.state)
        assertFalse(p.marks.isMarked(PUBKY))
    }

    // The mark

    @Test
    fun aProfileOnceSeenIsNotReadAgainUntilAnExplicitSignOut() = runTest {
        val first = Process(this)
        signInTo(first)
        first.kill()

        val second = Process(this)
        second.profile = { error("not to be read") }
        assertTrue(launch(second) is AccountState.SignedIn)
        assertTrue(second.profileReads.isEmpty())
        assertEquals("the data is activated all the same", listOf(PUBKY), second.activated)
        refuse(second)
        assertEquals(signedOut(), second.state)
        assertTrue("a refused grant keeps it", second.marks.isMarked(PUBKY))
        signIn(second)
        approve(second)
        assertTrue(second.state is AccountState.SignedIn)
        assertTrue(second.profileReads.isEmpty())

        act(second.engine::signOut)
        assertFalse(second.marks.isMarked(PUBKY))
        second.profile = noProfile
        signIn(second)
        approve(second)
        assertTrue("read again", second.state is AccountState.ProfileMissing)
        second.kill()
    }

    @Test
    fun aMarkThatCannotBeKeptOrReadCostsOneRead() = runTest {
        // A file where the directory should be.
        disk.root.resolve("profile-exists").writeText("")
        val first = Process(this)
        signInTo(first)
        assertTrue(first.state is AccountState.SignedIn)
        first.kill()
        val second = Process(this)
        assertTrue(launch(second) is AccountState.SignedIn)
        assertEquals(1, second.profileReads.size)
        second.kill()
    }

    // Signing out

    @Test
    fun signingOutRevokesTheHeldSessionAndClearsEverything() = runTest {
        for ((state, answer) in unsettled - AccountState.Restoring) {
            val p = Process(this)
            p.profile = answer
            val session = signInTo(p)
            assertEquals(state, p.state)
            act(p.engine::signOut)
            assertEquals(signedOut(), p.state)
            assertNull(saved())
            assertDiscarded(session)
            assertNull(p.holder.drop())
            assertTrue("no second session was made to revoke", p.client.restoredSecrets.isEmpty())
            assertEquals(1, p.removedAccountData)
            assertFalse(p.records.read(PUBKY).isTrusted(REVISION))
            p.kill()
        }
    }

    @Test
    fun nothingButARefusalEndsARunningCheck() = onProcess { p ->
        val answer = CompletableDeferred<String>()
        p.profile = { answer.await() }
        launch(p)
        val attempt = signIn(p).attempt
        approve(p)
        val actions = listOf(
            p.engine::signOut, p.engine::cancelSignIn, p.engine::signOutFromMigration, p.engine::onForeground,
        )
        for (action in actions) act { action() }
        callback(p, AuthCallback.Cancel(attempt))
        callback(p, AuthCallback.Cancel(UUID.randomUUID()))
        assertEquals(AccountState.Restoring, p.state)
        assertNotNull(saved())
        answer.complete("{}")
        runCurrent()
        assertTrue(p.state is AccountState.SignedIn)
    }

    @Test
    fun aScreenMaySignOutFromInsideTheMissingProfile() = onProcess { p ->
        p.profile = noProfile
        launch(p)
        signIn(p)
        p.onState = { if (it is AccountState.ProfileMissing) p.engine.signOut() }
        assertDiscarded(approve(p))
        assertEquals(signedOut(), p.state)
        assertNull(saved())
    }

    // The gate comes first

    @Test
    fun aLegacyProfileReachesTheMigrationAndNoDecisionAboutItsProfile() = onProcess { p ->
        val session = FakeSession().apply {
            flag = { null }
            legacyData = { true }
        }
        p.profile = noProfile
        // The run copies the profile.
        val run = session.migrate
        session.migrate = { onProgress -> run(onProgress).also { p.profile = { "{}" } } }
        signInTo(p, session)
        assertEquals(AccountState.Migrating(PUBKY, MigrationStage.Confirm), p.state)
        advanceTimeBy(10 * timeout)
        act(p.engine::retryRestore)
        assertEquals(AccountState.Migrating(PUBKY, MigrationStage.Confirm), p.state)
        assertTrue(p.profileReads.isEmpty())
        assertTrue(p.activated.isEmpty())

        act(p.engine::startMigration)
        assertTrue(p.state is AccountState.SignedIn)
        assertTrue(p.seen.none { it is AccountState.ProfileMissing || it is AccountState.RestoreFailed })
    }

    @Test
    fun aGateThatCannotCheckNeverAsksForTheProfile() = onProcess { p ->
        save()
        p.profile = noProfile
        p.client.restored = { FakeSession().apply { flag = { throw GrantException.Network() } } }
        assertEquals(AccountState.RestoreFailed(RestoreFailure.MIGRATION_NOT_CHECKED), launch(p))
        assertTrue(p.profileReads.isEmpty())
    }

    // Killed

    @Test
    fun aProcessKilledAtAnyStepIsCheckedByTheNextLaunch() = runTest {
        val steps = mapOf<String, (Process) -> Unit>(
            "activating" to { it.activateAccountData = { awaitCancellation() } },
            "reading" to { it.profile = { awaitCancellation() } },
            "failed" to { it.profile = offline },
            "missing" to { it.profile = noProfile },
        )
        for ((name, stop) in steps) {
            val first = Process(this)
            stop(first)
            signInTo(first)
            assertFalse(name, first.state is AccountState.SignedIn)
            first.kill()
            runCurrent()
            assertNotNull(name, saved())

            val second = Process(this)
            assertTrue(name, launch(second) is AccountState.SignedIn)
            assertEquals(name, listOf(url), second.profileReads)
            act(second.engine::signOut)
            second.kill()
        }
    }

    @Test
    fun noStateOfTheCheckHoldsASecret() = onProcess { p ->
        p.profile = noProfile
        signInTo(p)
        p.profile = offline
        act(p.engine::retryRestore)
        val text = (p.seen + p.state).joinToString()
        assertTrue("ProfileMissing" in text && "PROFILE_NOT_CHECKED" in text)
        assertFalse(text, SECRET in text)
    }
}
