package app.pubky.account

import app.pubky.auth.AuthCallback
import app.pubky.auth.AuthSigner
import app.pubky.migration.MigrationBlock
import app.pubky.migration.MigrationRecord
import app.pubky.migration.MigrationStage
import app.pubky.migration.MigrationSummary
import app.pubky.rustadapter.GrantException
import app.pubky.rustadapter.GrantSession
import app.pubky.rustadapter.MigrationOutcome
import app.pubky.rustadapter.MigrationProgress
import app.pubky.rustadapter.MigrationReport
import app.pubky.rustadapter.MigrationStep
import app.pubky.session.FakeSession
import app.pubky.session.PUBKY
import app.pubky.session.PendingFlowStore
import app.pubky.session.REVISION
import app.pubky.session.SECRET
import app.pubky.session.SessionStore
import app.pubky.session.StoredSession
import app.pubky.session.report
import app.pubky.signup.HOMESERVER
import app.pubky.signup.INVITE
import app.pubky.signup.PendingInvite
import app.pubky.signup.SIGNUP_CODE
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

/** The engine around the social v1 gate, whose own steps are in `MigrationGateTest`. */
@OptIn(ExperimentalCoroutinesApi::class)
class AccountEngineMigrationTest(dispatching: String) : EngineTest(dispatching) {
    /** An account with old data. Its run ends as [migrate] says. */
    private fun unmigrated(migrate: suspend ((MigrationProgress) -> Unit) -> MigrationReport = { report() }) =
        FakeSession(secret = "$SECRET-saved").apply {
            flag = { null }
            legacyData = { true }
            this.migrate = migrate
        }

    private fun TestScope.signInTo(p: Process, session: FakeSession): FakeSession {
        launch(p)
        signIn(p)
        return approve(p, session)
    }

    /** The next launch finds the saved session, and gets [session] for it. */
    private fun TestScope.relaunch(session: FakeSession): Process =
        Process(this).also { p ->
            p.client.restored = { session }
            launch(p)
        }

    private fun TestScope.act(action: () -> Unit) {
        action()
        runCurrent()
    }

    private fun stage(p: Process) = (p.state as AccountState.Migrating).stage

    // Passing

    @Test
    fun theGateRunsOnTheSavedSessionAndOnlyThenInstallsThatSessionOnce() = onProcess { p ->
        val session = unmigrated { report(skipped = 1) }
        // What the gate's very first step finds.
        val savedAtTheFlag = mutableListOf<StoredSession?>()
        val heldAtTheFlag = mutableListOf<GrantSession?>()
        session.flag = {
            savedAtTheFlag += saved()
            heldAtTheFlag += p.holder.drop()
            null
        }
        signInTo(p, session)
        assertEquals(AccountState.Migrating(PUBKY, MigrationStage.Confirm), p.state)
        assertEquals("saved before the gate", listOf(StoredSession(PUBKY, session.secret)), savedAtTheFlag)
        assertEquals("not installed before the gate", listOf(null), heldAtTheFlag)
        assertNull("nothing can use it", p.holder.drop())

        act(p.engine::startMigration)
        assertEquals(MigrationStage.Summary(MigrationSummary(1, 0, 0)), stage(p))
        assertNull(p.holder.drop())
        act(p.engine::acknowledgeMigrationSummary)
        act(p.engine::acknowledgeMigrationSummary)

        val signedIn = p.state as AccountState.SignedIn
        assertEquals(1, p.seen.count { it is AccountState.SignedIn })
        assertSame(session, p.holder.perform(signedIn.login) { it })
        assertFalse(session.closed)
        assertEquals(0, session.signOuts)
        assertTrue("no second session was made", p.client.restoredSecrets.isEmpty())
    }

    @Test
    fun aMigratedAccountIsNeverShownTheGateAndAskedOnceOnly() = runTest {
        val first = Process(this)
        signInTo(first, FakeSession())
        assertTrue(first.state is AccountState.SignedIn)
        first.kill()
        val session = FakeSession()
        val second = relaunch(session)
        assertTrue(second.state is AccountState.SignedIn)
        assertTrue("its record is trusted", session.migrationCalls.isEmpty())
        assertTrue((first.seen + second.seen).none { it is AccountState.Migrating })
        second.kill()
    }

    // A sign-up

    /** A new account on a poor connection: neither its flag nor whether it has old data can be read. */
    private fun unreadable() = unmigrated().apply {
        flag = { throw GrantException.Network() }
        legacyData = { throw GrantException.Network() }
    }

    private fun TestScope.signUp(p: Process) {
        launch(p)
        invites.saved = PendingInvite(HOMESERVER, SIGNUP_CODE, p.clock.wallMillis())
        p.engine.signUp(AuthSigner.RING, INVITE, unsaved = null)
        runCurrent()
        assertTrue((p.state as AccountState.WaitingForWallet).isSignUp)
    }

    @Test
    fun aSignUpIsNeverAskedAboutOldDataAlsoWhenTheAppWasKilledWhileTheWalletWasOpen() = runTest {
        for (killed in listOf(false, true)) {
            var p = Process(this)
            signUp(p)
            if (killed) {
                p.kill()
                runCurrent()
                p = Process(this).also { launch(it) }
            }
            val session = approve(p, unreadable())
            assertTrue("killed $killed: ${p.state}", p.state is AccountState.SignedIn)
            assertTrue(p.seen.none { it is AccountState.Migrating })
            assertEquals(listOf("run if empty"), session.migrationCalls)
            act(p.engine::signOut)
            p.kill()
        }
    }

    @Test
    fun aSignInAfterACancelledSignUpIsAskedAsEverySignIn() = onProcess { p ->
        signUp(p)
        act(p.engine::cancelSignIn)
        signIn(p)
        approve(p, unreadable())
        assertEquals(AccountState.Migrating(PUBKY, MigrationStage.Confirm), p.state)
    }

    @Test
    fun aSignUpKilledInItsGateIsARestoreAtTheNextLaunch() = runTest {
        val first = Process(this)
        signUp(first)
        approve(first, unreadable().apply { migrate = { awaitCancellation() } })
        assertEquals(AccountState.Restoring, first.state)
        first.kill()
        runCurrent()
        val offline = unreadable()
        val second = relaunch(offline)
        assertEquals(AccountState.RestoreFailed(RestoreFailure.MIGRATION_NOT_CHECKED), second.state)
        assertEquals(listOf("flag"), offline.migrationCalls)
        assertNotNull(saved())
        val empty = unmigrated().apply { legacyData = { false } }
        second.client.restored = { empty }
        act(second.engine::retryRestore)
        assertTrue(second.state is AccountState.SignedIn)
        assertEquals(listOf("flag", "legacy", "run if empty"), empty.migrationCalls)
        assertTrue(second.seen.none { it is AccountState.Migrating })
        second.kill()
    }

    // Failing

    @Test
    fun aGateThatCannotCheckARestoreKeepsTheRecordForARetry() = onProcess { p ->
        save()
        val record = saved()
        // The launch and then a retry.
        for (attempt in listOf(p.engine::start, p.engine::retryRestore)) {
            val offline = FakeSession().apply { flag = { throw GrantException.Network() } }
            p.client.restored = { offline }
            act(attempt)
            assertEquals(AccountState.RestoreFailed(RestoreFailure.MIGRATION_NOT_CHECKED), p.state)
            assertEquals(listOf("flag"), offline.migrationCalls)
            assertEquals(record, saved())
            assertTrue(offline.closed)
            assertEquals("not revoked", 0, offline.signOuts)
            assertNull(p.holder.drop())
        }

        p.client.restored = { FakeSession() }
        act(p.engine::retryRestore)
        assertTrue(p.state is AccountState.SignedIn)
    }

    @Test
    fun aRefusedSessionIsClearedAndRevokedAndKeepsAccountData() = runTest {
        val refusedFlag = { FakeSession().apply { flag = { throw GrantException.AuthRejected() } } }
        val expired = { unmigrated { report(MigrationOutcome.SessionExpired) } }
        val cases = listOf(
            Triple(true, refusedFlag, SignInNotice.PermissionsUpgradeRequired),
            Triple(false, refusedFlag, SignInNotice.InsufficientPermissions),
            Triple(true, expired, SignInNotice.Expired),
            Triple(false, expired, SignInNotice.Expired),
        )
        for ((restoring, make, notice) in cases) {
            val session = make()
            val p = if (restoring) {
                save()
                relaunch(session)
            } else {
                Process(this).also { signInTo(it, session) }
            }
            if (p.state is AccountState.Migrating) act(p.engine::startMigration)
            assertEquals(signedOut(notice), p.state)
            assertNull(saved())
            assertDiscarded(session)
            assertEquals(0, p.removedAccountData)
            assertEquals(notice == SignInNotice.Expired, p.records.read(PUBKY).confirmedRun)
            assertNull(p.holder.drop())
            p.records.removeAll()
            p.kill()
        }
    }

    // Signing out of the gate

    private fun TestScope.assertSignedOutOf(p: Process, session: FakeSession) {
        act(p.engine::signOutFromMigration)
        assertEquals(signedOut(), p.state)
        assertDiscarded(session)
        assertEquals(1, p.removedAccountData)
        assertNull(p.holder.drop())
        val calls = session.migrationCalls.toList()
        advanceTimeBy(60_000)
        assertEquals("nothing goes on behind it", calls, session.migrationCalls)
        assertEquals(signedOut(), p.state)
    }

    @Test
    fun signingOutWorksInEveryStage() = runTest {
        val stages = mapOf<String, Pair<FakeSession, (MigrationStage) -> Boolean>>(
            "confirm" to Pair(unmigrated()) { it is MigrationStage.Confirm },
            "running" to Pair(unmigrated { awaitCancellation() }) { it is MigrationStage.Running },
            "waiting to retry" to Pair(unmigrated { report(MigrationOutcome.Incomplete) }) { it is MigrationStage.Running },
            "blocked" to Pair(unmigrated { report(MigrationOutcome.Unexpected) }) {
                it == MigrationStage.Blocked(MigrationBlock.Unexpected)
            },
            "summary" to Pair(unmigrated { report(skipped = 1) }) { it is MigrationStage.Summary },
        )
        for ((name, case) in stages) {
            val (session, isReached) = case
            val p = Process(this)
            signInTo(p, session)
            if (name != "confirm") act(p.engine::startMigration)
            assertTrue(name, isReached(stage(p)))
            assertSignedOutOf(p, session)
            assertNull(name, saved())
            assertEquals(name, MigrationRecord(), p.records.read(PUBKY))
            p.kill()
        }
    }

    @Test
    fun signingOutDoesNotWaitForACrateThatIsSlowToStop() = onProcess { p ->
        val answer = CompletableDeferred<MigrationReport>()
        var late: (MigrationProgress) -> Unit = {}
        val session = signInTo(p, unmigrated { onProgress ->
            late = onProgress
            withContext(NonCancellable) { answer.await() }
        })
        act(p.engine::startMigration)
        assertSignedOutOf(p, session)

        // The same account again, while the old run still has to end.
        signIn(p)
        val next = approve(p, unmigrated { awaitCancellation() })
        assertEquals("asked again", MigrationStage.Confirm, stage(p))
        late(MigrationProgress(MigrationStep.POSTS, 2, 3))
        answer.complete(report(skipped = 1))
        runCurrent()
        assertEquals("the old run changes nothing", MigrationStage.Confirm, stage(p))
        assertEquals(MigrationRecord(), p.records.read(PUBKY))
        assertNotNull(saved())
        assertFalse(next.closed)
    }

    @Test
    fun aScreenMaySignOutFromInsideTheStageItIsShown() = onProcess { p ->
        val session = unmigrated()
        launch(p)
        signIn(p)
        var asked = false
        p.onState = { state ->
            if (state is AccountState.Migrating && !asked) {
                asked = true
                p.engine.signOutFromMigration()
            }
        }
        approve(p, session)
        assertEquals(signedOut(), p.state)
        assertNull(saved())
        assertDiscarded(session)
        assertFalse("run" in session.migrationCalls)
    }

    @Test
    fun theOrdinarySignOutAndTheOtherActionsLeaveTheGateAlone() = onProcess { p ->
        val session = signInTo(p, unmigrated())
        val asking = p.state
        for (action in listOf(p.engine::signOut, p.engine::retryRestore, p.engine::cancelSignIn, p.engine::onForeground)) {
            act { action() }
            assertEquals(asking, p.state)
        }
        assertNotNull(saved())
        assertEquals(0, session.signOuts)
    }

    @Test
    fun theGatesActionsDoNothingWithoutAGateOnScreen() = onProcess { p ->
        val flag = CompletableDeferred<Long>()
        val actions = listOf(
            p.engine::startMigration, p.engine::retryMigration, p.engine::acknowledgeMigrationSummary,
            p.engine::signOutFromMigration,
        )
        fun assertIgnored() {
            val before = p.state
            for (action in actions) {
                act { action() }
                assertEquals(before, p.state)
            }
        }
        launch(p)
        assertIgnored()
        signIn(p)
        assertIgnored()
        approve(p, FakeSession().apply { this.flag = { flag.await() } })
        assertEquals(AccountState.Restoring, p.state)
        assertIgnored()
        flag.complete(REVISION)
        runCurrent()
        assertTrue(p.state is AccountState.SignedIn)
        assertIgnored()
        assertNotNull(saved())
    }

    // Callbacks

    @Test
    fun aWalletCallbackWhileTheGateRunsChangesNothing() = onProcess { p ->
        launch(p)
        val attempt = signIn(p).attempt
        val session = approve(p, unmigrated())
        val asking = p.state
        callback(p, AuthCallback.Cancel(attempt))
        callback(p, AuthCallback.Success(attempt))
        callback(p, AuthCallback.Cancel(UUID.randomUUID()))
        assertEquals(asking, p.state)
        assertNotNull(saved())
        act(p.engine::startMigration)
        assertSame(session, p.holder.perform((p.state as AccountState.SignedIn).login) { it })
    }

    // Killed

    /** How a deletion of the sign-out is caught by the kill. */
    private enum class Caught { BEFORE, AFTER }

    /**
     * Signs in, agrees to the update, signs out and is killed there. [caughtAt] is the deletion it is
     * killed at: the session's (`session`), the pending sign-in's (`pending`) or the other account data's (`data`).
     */
    private suspend fun TestScope.killedDuringSignOut(caughtAt: String, caught: Caught) {
        var signingOut = false
        suspend fun step(name: String, delete: suspend () -> Unit) {
            val here = signingOut && name == caughtAt
            if (here && caught == Caught.BEFORE) awaitCancellation()
            delete()
            if (here) awaitCancellation()
        }
        val p = Process(
            this,
            pending = object : PendingFlowStore by pendingFlows {
                override suspend fun delete() = step("pending") { pendingFlows.delete() }
            },
            sessionStore = object : SessionStore by sessions {
                override suspend fun delete() = step("session") { sessions.delete() }
            },
        )
        p.removeAccountData = { step("data") {} }
        signInTo(p, unmigrated { awaitCancellation() })
        act(p.engine::startMigration)
        assertTrue("agreed", p.records.read(PUBKY).confirmedRun)
        signingOut = true
        act(p.engine::signOutFromMigration)
        assertEquals(signedOut(), p.state)
        p.kill()
        runCurrent()
    }

    /** The next launch restores what is left of the session, or signs in to the same account. */
    private fun TestScope.assertAskedAgainAtTheNextLaunch(name: String, restores: Boolean) {
        val session = unmigrated()
        val next = relaunch(session)
        if (!restores) {
            assertEquals(name, signedOut(), next.state)
            signIn(next)
            approve(next, session)
        }
        assertEquals(name, AccountState.Migrating(PUBKY, MigrationStage.Confirm), next.state)
        assertFalse(name, "run" in session.migrationCalls)
        act(next.engine::signOutFromMigration)
        next.kill()
    }

    @Test
    fun aSignOutKilledAtAnyLaterDeletionNeverLeavesTheAgreementBehind() = runTest {
        for (step in listOf("session", "pending", "data")) {
            for (caught in Caught.entries) {
                killedDuringSignOut(step, caught)
                assertAskedAgainAtTheNextLaunch("$step $caught", restores = step == "session" && caught == Caught.BEFORE)
            }
        }
    }

    @Test
    fun aSignOutRemovesTheAgreementWithoutWaitingForAnEarlierDeletion() = runTest {
        var stuck = false
        val p = Process(
            this,
            pending = object : PendingFlowStore by pendingFlows {
                override suspend fun delete() = if (stuck) awaitCancellation() else pendingFlows.delete()
            },
        )
        launch(p)
        signIn(p)
        // The approval deletes the pending sign-in, and that hangs.
        stuck = true
        approve(p, unmigrated { awaitCancellation() })
        act(p.engine::startMigration)
        assertTrue("agreed", p.records.read(PUBKY).confirmedRun)
        act(p.engine::signOutFromMigration)
        assertNotNull("its turn has not come", saved())
        p.kill()
        runCurrent()
        assertAskedAgainAtTheNextLaunch("stuck", restores = true)
    }

    @Test
    fun aRecordWithARevisionTooLargeForIosDoesNotLetTheAccountThrough() = runTest {
        save()
        val directory = disk.root.resolve("migration").apply { mkdirs() }
        directory.resolve("$PUBKY.json").writeText(
            """{"migratedRev":4294967296,"confirmedRun":true,"droppedProfileImage":0,"droppedProfileLinks":0,""" +
                """"pendingProfileNotice":false}""",
        )
        val session = unmigrated()
        val p = relaunch(session)
        assertEquals("the whole record is void", AccountState.Migrating(PUBKY, MigrationStage.Confirm), p.state)
        assertEquals(listOf("flag", "legacy"), session.migrationCalls)
        p.kill()
    }

    @Test
    fun aProcessKilledAtAnyStageIsPickedUpByTheNextLaunch() = runTest {
        val interrupted = FakeSession().apply { flag = { awaitCancellation() } }
        // How far the first process gets, and what the second one shows at first.
        val cases = listOf<Triple<String, FakeSession, (MigrationStage) -> Boolean>>(
            Triple("checking", interrupted) { it is MigrationStage.Confirm },
            Triple("confirm", unmigrated()) { it is MigrationStage.Confirm },
            Triple("running", unmigrated { awaitCancellation() }) { it is MigrationStage.Running && !it.resumed },
            Triple("waiting to retry", unmigrated { report(MigrationOutcome.Incomplete, done = 2) }) {
                it is MigrationStage.Running && it.resumed
            },
            Triple("blocked", unmigrated { report(MigrationOutcome.QuotaExceeded(null), done = 2) }) {
                it is MigrationStage.Running && it.resumed
            },
        )
        for ((name, session, isShown) in cases) {
            val first = Process(this)
            signInTo(first, session)
            if (name != "checking" && name != "confirm") act(first.engine::startMigration)
            first.kill()
            runCurrent()
            assertNotNull(name, saved())

            val second = relaunch(unmigrated { awaitCancellation() })
            assertTrue("$name: ${second.state}", isShown(stage(second)))
            second.kill()
            runCurrent()

            val third = relaunch(unmigrated())
            // An update that was agreed to is finished without asking.
            if (name == "checking" || name == "confirm") {
                assertEquals(name, MigrationStage.Confirm, stage(third))
                act(third.engine::startMigration)
            }
            assertTrue(name, third.state is AccountState.SignedIn)
            act(third.engine::signOut)
            third.kill()
        }
    }

    @Test
    fun aProcessKilledAtTheSummaryIsSignedInByTheNextLaunch() = runTest {
        val first = Process(this)
        signInTo(first, unmigrated { report(image = 1) })
        act(first.engine::startMigration)
        assertTrue(stage(first) is MigrationStage.Summary)
        first.kill()
        val session = unmigrated()
        val second = relaunch(session)
        assertTrue(second.state is AccountState.SignedIn)
        assertTrue(session.migrationCalls.isEmpty())
        assertTrue("for the profile's editor", second.records.read(PUBKY).pendingProfileNotice)
        second.kill()
    }

    @Test
    fun noStageHoldsASecret() = onProcess { p ->
        signInTo(p, unmigrated { report(skipped = 1) })
        act(p.engine::startMigration)
        val text = p.seen.joinToString()
        assertTrue("Summary" in text)
        assertFalse(text, SECRET in text)
    }

    @Test
    fun aPrintedMigrationNamesNobody() =
        assertEquals("Migrating(<redacted>, Confirm)", AccountState.Migrating("synthetic-pubky", MigrationStage.Confirm).toString())
}
