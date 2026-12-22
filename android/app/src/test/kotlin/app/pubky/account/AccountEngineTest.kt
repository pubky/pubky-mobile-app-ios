package app.pubky.account

import app.pubky.auth.AuthCallback
import app.pubky.auth.AuthCallbackInbox
import app.pubky.auth.AuthCallbackKind
import app.pubky.auth.AuthCallbackLinks
import app.pubky.auth.AuthSigner
import app.pubky.auth.RingErrorCode
import app.pubky.auth.SignInPolicy
import app.pubky.auth.WalletOpenOutcome
import app.pubky.auth.WalletOpener
import app.pubky.rustadapter.GrantException
import app.pubky.session.FakeSession
import app.pubky.session.InMemoryPendingFlowStore
import app.pubky.session.InMemorySessionStore
import app.pubky.session.NotSignedInException
import app.pubky.session.PUBKY
import app.pubky.session.PendingFlowRead
import app.pubky.session.PendingFlowRecord
import app.pubky.session.PendingFlowStore
import app.pubky.session.RecordLoss
import app.pubky.session.SECRET
import app.pubky.session.SessionHolder
import app.pubky.session.SessionRead
import app.pubky.session.SessionStore
import app.pubky.session.SessionStoreException
import app.pubky.session.StoreFailure
import app.pubky.session.StoredSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.util.UUID

/**
 * The engine over fakes and virtual time. Every test runs twice: with each resumption queued, and with each run at once
 * where it happens ([MainLikeDispatcher]).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(Parameterized::class)
class AccountEngineTest(private val dispatching: String) {
    private val failure = StoreFailure(StoreFailure.Source.KEYSTORE, "Fake")
    private val policy = SignInPolicy()

    /** What outlives a process: the two records. Each [Process] is one run of the app over them. */
    private val sessions = InMemorySessionStore()
    private val pendingFlows = InMemoryPendingFlowStore()

    private inner class Process(
        test: TestScope,
        pending: PendingFlowStore = pendingFlows,
        sessionStore: SessionStore = sessions,
        parent: Job = SupervisorJob(),
    ) {
        private val dispatcher: CoroutineDispatcher =
            StandardTestDispatcher(test.testScheduler).let { if (dispatching == QUEUED) it else MainLikeDispatcher(it) }
        val scope = CoroutineScope(parent + dispatcher)
        val clock = FakeClock { test.currentTime }
        val client = FakeGrantClient()
        val wallets = FakeWallets()
        val inbox = AuthCallbackInbox()
        val holder = SessionHolder()
        var removedAccountData = 0
        var removeAccountData: suspend () -> Unit = {}
        var check: suspend (FakeSession) -> Eligibility = { Eligibility.ELIGIBLE }
        val checked = mutableListOf<FakeSession>()
        val seen = mutableListOf<AccountState>()
        val engine = AccountEngine(
            scope = scope,
            client = client,
            sessions = sessionStore,
            pendingFlows = pending,
            holder = holder,
            wallets = WalletOpener(wallets),
            inbox = inbox,
            eligibility = { session ->
                checked += session as FakeSession
                check(session)
            },
            accountData = {
                removedAccountData += 1
                removeAccountData()
            },
            policy = policy,
            clock = clock,
        )
        val state get() = engine.state.value
        val flow get() = client.flows.last()

        init {
            scope.launch { engine.state.collect(seen::add) }
        }

        /** The process is gone; what it was doing never finishes. */
        fun kill() = scope.cancel()
    }

    /** Runs [body] on one process and ends it, whose timers would otherwise be waited for. */
    private fun onProcess(
        pending: PendingFlowStore = pendingFlows,
        sessionStore: SessionStore = sessions,
        body: suspend TestScope.(Process) -> Unit,
    ) = runTest {
        val process = Process(this, pending, sessionStore)
        try {
            body(process)
        } finally {
            process.kill()
        }
    }

    private fun TestScope.launch(process: Process): AccountState {
        process.engine.start()
        runCurrent()
        return process.state
    }

    private fun TestScope.signIn(process: Process, signer: AuthSigner = AuthSigner.RING): AccountState.WaitingForWallet {
        process.engine.signIn(signer)
        runCurrent()
        return process.state as AccountState.WaitingForWallet
    }

    private fun TestScope.approve(process: Process, session: FakeSession = FakeSession()): FakeSession {
        process.flow.approveWith(session)
        runCurrent()
        return session
    }

    private fun TestScope.callback(process: Process, callback: AuthCallback) {
        process.inbox.offer(callback)
        runCurrent()
    }

    private suspend fun saved(): StoredSession? = (sessions.read() as? SessionRead.Supported)?.session

    private fun signedOut(notice: SignInNotice? = null) = AccountState.SignedOut(notice)

    private fun assertDiscarded(session: FakeSession) {
        assertEquals("revoked", 1, session.signOuts)
        assertTrue(session.closed)
    }

    // Sign-in

    @Test
    fun aSignInSavesTheFlowOpensTheWalletAndSignsInOnTheApproval() = onProcess { p ->
        var savedWhenOpened: PendingFlowRead? = null
        p.wallets.onOpen = { p.scope.launch { savedWhenOpened = pendingFlows.read() } }
        assertEquals(signedOut(), launch(p))

        val waiting = signIn(p)
        assertEquals(AccountState.WaitingForWallet(waiting.attempt, AuthSigner.RING, finishing = false), waiting)
        assertEquals(waiting.attempt, (savedWhenOpened as PendingFlowRead.Found).record.attemptId)
        assertEquals(listOf("pubkyauth://signin_grant?secret=$SECRET"), p.wallets.opened)
        assertEquals(AuthCallbackLinks.link(AuthCallbackKind.CANCEL, waiting.attempt), p.client.requests.single().cancelLink)

        val session = approve(p)
        val signedIn = p.state as AccountState.SignedIn
        assertEquals(PUBKY, signedIn.login.owner)
        assertEquals(session, p.holder.perform(signedIn.login) { it })
        assertEquals(StoredSession(PUBKY, session.secret), saved())
        assertEquals(PendingFlowRead.Absent, pendingFlows.read())
        assertTrue(p.flow.closed)
    }

    @Test
    fun aFlowThatCannotStartOrBeSavedOpensNoWallet() = onProcess { p ->
        launch(p)
        p.client.startFailure = GrantException.Network()
        p.engine.signIn(AuthSigner.RING)
        runCurrent()
        assertEquals(signedOut(SignInNotice.Failed), p.state)

        p.client.startFailure = null
        p.client.configureFlow = { it.saveFailure = GrantException.Invalid() }
        p.engine.signIn(AuthSigner.RING)
        runCurrent()
        assertEquals(signedOut(SignInNotice.Failed), p.state)
        assertTrue(p.flow.cancelled && p.flow.closed)

        p.client.configureFlow = {}
        pendingFlows.nextWriteFailure = failure
        p.engine.signIn(AuthSigner.RING)
        runCurrent()
        assertEquals(signedOut(SignInNotice.Failed), p.state)
        assertTrue(p.flow.cancelled && p.flow.closed)
        assertTrue(p.wallets.opened.isEmpty())
    }

    @Test
    fun aSecondStartDoesNothing() = onProcess { p ->
        launch(p)
        p.engine.signIn(AuthSigner.RING)
        p.engine.signIn(AuthSigner.BITKIT)
        runCurrent()
        p.engine.signIn(AuthSigner.BITKIT)
        runCurrent()
        assertEquals(1, p.client.flows.size)
        assertEquals(AuthSigner.RING, (p.state as AccountState.WaitingForWallet).signer)
    }

    @Test
    fun aWalletThatDoesNotOpenEndsTheAttemptWithItsOutcome() = onProcess { p ->
        launch(p)
        val cases = listOf(
            Triple(AuthSigner.RING, { p.wallets.installed = false }, WalletOpenOutcome.NOT_INSTALLED),
            Triple(AuthSigner.BITKIT, { p.wallets.handles = false }, WalletOpenOutcome.CANNOT_SIGN_IN),
            Triple(AuthSigner.RING, { p.wallets.opens = false }, WalletOpenOutcome.NOT_AVAILABLE),
        )
        for ((signer, breakIt, outcome) in cases) {
            p.wallets.apply { installed = true; handles = true; opens = true }
            breakIt()
            p.engine.signIn(signer)
            runCurrent()
            assertEquals(signedOut(SignInNotice.WalletNotOpened(signer, outcome)), p.state)
            assertTrue(p.flow.cancelled && p.flow.closed)
            assertEquals(PendingFlowRead.Absent, pendingFlows.read())
        }
    }

    @Test
    fun aFailedWaitEndsTheSignIn() = onProcess { p ->
        launch(p)
        signIn(p)
        p.flow.failWith(GrantException.Network())
        runCurrent()
        assertEquals(signedOut(SignInNotice.Failed), p.state)
        assertEquals(PendingFlowRead.Absent, pendingFlows.read())
    }

    @Test
    fun anApprovalWithFewerCapabilitiesIsRevokedAndNeverSaved() = onProcess { p ->
        launch(p)
        signIn(p)
        val session = approve(p, FakeSession(capabilities = listOf("/pub/pubky.app/:rw")))
        assertEquals(signedOut(SignInNotice.InsufficientPermissions), p.state)
        assertNull(saved())
        assertDiscarded(session)
        assertTrue(p.checked.isEmpty())
    }

    @Test
    fun aSessionThatCannotBeSavedIsRevoked() = onProcess { p ->
        launch(p)
        signIn(p)
        assertDiscarded(approve(p, FakeSession().apply { exportFailure = GrantException.Invalid() }))
        assertEquals(signedOut(SignInNotice.SessionNotSaved), p.state)

        signIn(p)
        sessions.nextWriteFailure = failure
        assertDiscarded(approve(p))
        assertEquals(signedOut(SignInNotice.SessionNotSaved), p.state)
        assertNull(saved())
        assertNull(p.holder.drop())
    }

    // Cancel, deadline and late approvals

    @Test
    fun cancellingStopsTheFlowAndTheNextSignInWorks() = onProcess { p ->
        launch(p)
        signIn(p)
        val cancelled = p.flow
        p.engine.cancelSignIn()
        runCurrent()
        assertEquals(signedOut(SignInNotice.Cancelled), p.state)
        assertTrue(cancelled.cancelled && cancelled.closed)
        assertEquals(PendingFlowRead.Absent, pendingFlows.read())

        signIn(p)
        approve(p)
        assertTrue(p.state is AccountState.SignedIn)
    }

    @Test
    fun anApprovalAfterACancelIsRevokedAndLeavesTheNextAttemptAlone() = onProcess { p ->
        launch(p)
        p.client.configureFlow = { it.cancelComesTooLate = true }
        signIn(p)
        val late = p.flow
        p.engine.cancelSignIn()
        runCurrent()
        val next = signIn(p)

        val session = FakeSession()
        late.approveWith(session)
        runCurrent()
        assertDiscarded(session)
        assertNull(saved())
        assertEquals(next, p.state)
        assertTrue("the next attempt's record stays", pendingFlows.read() is PendingFlowRead.Found)
    }

    @Test
    fun aCancelWhileTheApprovedSessionIsExportedWins() = onProcess { p ->
        launch(p)
        signIn(p)
        val gate = CompletableDeferred<Unit>()
        val session = approve(p, FakeSession().apply { exportGate = gate })
        assertTrue(p.state is AccountState.WaitingForWallet)
        p.engine.cancelSignIn()
        runCurrent()
        assertEquals(signedOut(SignInNotice.Cancelled), p.state)

        gate.complete(Unit)
        runCurrent()
        assertDiscarded(session)
        assertNull(saved())
        assertEquals(signedOut(SignInNotice.Cancelled), p.state)
    }

    @Test
    fun aCancelOnceTheSessionIsBeingSavedAndCheckedComesTooLate() {
        val writing = CompletableDeferred<Unit>()
        val slow = object : SessionStore by sessions {
            override suspend fun write(session: StoredSession) {
                writing.await()
                sessions.write(session)
            }
        }
        onProcess(sessionStore = slow) { p ->
            launch(p)
            signIn(p)
            val gate = CompletableDeferred<Eligibility>()
            p.check = { gate.await() }
            approve(p)
            p.engine.cancelSignIn()
            runCurrent()
            assertEquals(AccountState.Restoring, p.state)
            assertNull(saved())

            writing.complete(Unit)
            runCurrent()
            assertNotNull(saved())
            assertEquals(1, p.checked.size)
            p.engine.cancelSignIn()
            runCurrent()
            assertEquals(AccountState.Restoring, p.state)

            gate.complete(Eligibility.ELIGIBLE)
            runCurrent()
            assertTrue(p.state is AccountState.SignedIn)
        }
    }

    /** [store], whose deletions wait for [deleting]. */
    private fun slowToDelete(deleting: CompletableDeferred<Unit>, store: PendingFlowStore = pendingFlows) =
        object : PendingFlowStore by store {
            override suspend fun delete() {
                deleting.await()
                store.delete()
            }
        }

    /** [end] ends the attempt; until its record is gone the state is [during] and nothing the user or a wallet does counts. */
    private fun endsOnlyOnceItsRecordIsGone(
        notice: SignInNotice,
        approvalMayStillCome: Boolean = true,
        during: (AccountState) -> Boolean = { it is AccountState.WaitingForWallet },
        pending: PendingFlowStore = pendingFlows,
        end: suspend TestScope.(Process) -> Unit,
    ) {
        val deleting = CompletableDeferred<Unit>()
        onProcess(slowToDelete(deleting, pending)) { p ->
            launch(p)
            p.client.configureFlow = { it.cancelComesTooLate = true }
            end(p)
            runCurrent()
            val ending = p.state
            assertTrue("$ending", during(ending))
            val flows = p.client.flows.size
            val attempt = (pendingFlows.read() as PendingFlowRead.Found).record.attemptId

            p.engine.cancelSignIn()
            p.engine.signIn(AuthSigner.BITKIT)
            p.engine.signOut()
            p.engine.retryRestore()
            p.engine.onForeground()
            callback(p, AuthCallback.Success(attempt))
            callback(p, AuthCallback.Error(attempt, RingErrorCode.AUTH_FAILED))
            p.clock.asleep += policy.attemptTimeoutMillis
            p.engine.onForeground()
            advanceTimeBy(policy.attemptTimeoutMillis + 1)
            val late = FakeSession()
            p.flow.approveWith(late)
            runCurrent()
            assertEquals(ending, p.state)
            assertEquals(flows, p.client.flows.size)
            assertNull(saved())
            if (approvalMayStillCome) assertDiscarded(late)

            deleting.complete(Unit)
            runCurrent()
            assertEquals(signedOut(notice), p.state)
            assertEquals(PendingFlowRead.Absent, pendingFlows.read())
        }
    }

    @Test
    fun aCancelledSignInIsSignedOutOnlyOnceItsRecordIsGone() = endsOnlyOnceItsRecordIsGone(SignInNotice.Cancelled) { p ->
        signIn(p)
        p.engine.cancelSignIn()
    }

    @Test
    fun aSignInTheWalletEndedIsSignedOutOnlyOnceItsRecordIsGone() {
        endsOnlyOnceItsRecordIsGone(SignInNotice.Cancelled) { p -> callback(p, AuthCallback.Cancel(signIn(p).attempt)) }
        endsOnlyOnceItsRecordIsGone(SignInNotice.WalletDeclined(RingErrorCode.UNKNOWN)) { p ->
            callback(p, AuthCallback.Error(signIn(p).attempt, RingErrorCode.UNKNOWN))
        }
        endsOnlyOnceItsRecordIsGone(SignInNotice.WalletNotOpened(AuthSigner.RING, WalletOpenOutcome.NOT_INSTALLED)) { p ->
            p.wallets.installed = false
            p.engine.signIn(AuthSigner.RING)
        }
    }

    @Test
    fun anExpiredSignInIsSignedOutOnlyOnceItsRecordIsGone() {
        endsOnlyOnceItsRecordIsGone(SignInNotice.Expired) { p ->
            signIn(p)
            advanceTimeBy(policy.attemptTimeoutMillis + 1)
        }
        endsOnlyOnceItsRecordIsGone(SignInNotice.Expired) { p ->
            signIn(p)
            p.clock.asleep = policy.attemptTimeoutMillis
            p.engine.onForeground()
        }
    }

    @Test
    fun aFailedSignInIsSignedOutOnlyOnceItsRecordIsGone() {
        endsOnlyOnceItsRecordIsGone(SignInNotice.Failed, approvalMayStillCome = false) { p ->
            signIn(p)
            p.flow.failWith(GrantException.Network())
        }
        endsOnlyOnceItsRecordIsGone(SignInNotice.InsufficientPermissions, approvalMayStillCome = false) { p ->
            signIn(p)
            approve(p, FakeSession(capabilities = emptyList()))
        }
        endsOnlyOnceItsRecordIsGone(
            SignInNotice.SessionNotSaved,
            approvalMayStillCome = false,
            during = { it == AccountState.Restoring },
        ) { p ->
            signIn(p)
            sessions.nextWriteFailure = failure
            approve(p)
        }
        val failsOnceWritten = object : PendingFlowStore by pendingFlows {
            override suspend fun write(record: PendingFlowRecord) {
                pendingFlows.write(record)
                throw SessionStoreException(failure)
            }
        }
        endsOnlyOnceItsRecordIsGone(
            SignInNotice.Failed,
            approvalMayStillCome = false,
            during = { it == AccountState.Starting },
            pending = failsOnceWritten,
        ) { p -> p.engine.signIn(AuthSigner.RING) }
    }

    @Test
    fun aDeletionThatFailsStillEndsTheAttempt() = onProcess { p ->
        launch(p)
        signIn(p)
        pendingFlows.nextDeleteFailure = failure
        p.engine.cancelSignIn()
        runCurrent()
        assertEquals(signedOut(SignInNotice.Cancelled), p.state)
        assertTrue(pendingFlows.read() is PendingFlowRead.Found)
    }

    @Test
    fun aSignInBegunTheMomentTheLastOneEndedKeepsItsCallbacks() = onProcess { p ->
        launch(p)
        signIn(p)
        signInOnceSignedOut(p)
        p.engine.cancelSignIn()
        runCurrent()
        assertGoesOn(p)
    }

    /** The attempt now waiting kept its record, and the inbox is still kept for its callbacks: another's cannot push one out. */
    private suspend fun TestScope.assertGoesOn(p: Process) {
        val next = p.state as AccountState.WaitingForWallet
        assertEquals(next.attempt, (pendingFlows.read() as PendingFlowRead.Found).record.attemptId)
        p.inbox.offer(AuthCallback.Success(UUID.randomUUID()))
        callback(p, AuthCallback.Success(next.attempt))
        assertEquals(next.copy(finishing = true), p.state)
    }

    /** As a screen could: signs in from inside the change to signed out. */
    private fun TestScope.signInOnceSignedOut(p: Process) {
        p.scope.launch {
            p.engine.state.first { it is AccountState.SignedOut }
            p.engine.signIn(AuthSigner.BITKIT)
        }
        runCurrent()
    }

    @Test
    fun aSignInBegunTheMomentTheUserSignsOutIsLeftAlone() {
        for (slow in listOf(false, true)) {
            val deleting = CompletableDeferred<Unit>()
            onProcess(if (slow) slowToDelete(deleting) else pendingFlows) { p ->
                sessions.write(StoredSession(PUBKY, SECRET))
                p.client.restoreFailure = GrantException.Network()
                launch(p)
                signInOnceSignedOut(p)
                p.engine.signOut()
                runCurrent()
                if (slow) assertEquals(AccountState.Starting, p.state)
                deleting.complete(Unit)
                runCurrent()
                assertNull(saved())
                assertGoesOn(p)
            }
        }
    }

    @Test
    fun aSignInBegunTheMomentTheLaunchFindsNothingKeepsItsCallbacks() {
        val reading = CompletableDeferred<Unit>()
        val slow = object : PendingFlowStore by pendingFlows {
            override suspend fun read(): PendingFlowRead {
                reading.await()
                return pendingFlows.read()
            }
        }
        onProcess(slow) { p ->
            signInOnceSignedOut(p)
            launch(p)
            reading.complete(Unit)
            runCurrent()
            assertGoesOn(p)
        }
    }

    @Test
    fun theDeadlineEndsTheAttempt() = onProcess { p ->
        launch(p)
        signIn(p)
        advanceTimeBy(policy.attemptTimeoutMillis - 1)
        runCurrent()
        assertTrue(p.state is AccountState.WaitingForWallet)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(signedOut(SignInNotice.Expired), p.state)
        assertTrue(p.flow.cancelled)
        assertEquals(PendingFlowRead.Absent, pendingFlows.read())
    }

    @Test
    fun timeAsleepCountsWhenTheUserReturns() = onProcess { p ->
        launch(p)
        signIn(p)
        p.clock.asleep = policy.attemptTimeoutMillis
        p.engine.onForeground()
        runCurrent()
        assertEquals(signedOut(SignInNotice.Expired), p.state)
    }

    @Test
    fun anApprovalPastTheDeadlineIsRevokedEvenBeforeTheTimerNotices() = onProcess { p ->
        launch(p)
        signIn(p)
        p.clock.asleep = policy.attemptTimeoutMillis
        assertDiscarded(approve(p))
        assertEquals(signedOut(SignInNotice.Expired), p.state)
        assertNull(saved())
    }

    @Test
    fun aDeadlineThatPassesOnceTheApprovalIsInDoesNotUndoIt() = onProcess { p ->
        launch(p)
        signIn(p)
        val gate = CompletableDeferred<Unit>()
        approve(p, FakeSession().apply { exportGate = gate })
        advanceTimeBy(policy.attemptTimeoutMillis + 1)
        p.engine.onForeground()
        gate.complete(Unit)
        runCurrent()
        assertTrue(p.state is AccountState.SignedIn)
    }

    // Callbacks

    @Test
    fun aSuccessCallbackOnlySaysTheSignInIsFinishing() = onProcess { p ->
        launch(p)
        val waiting = signIn(p)
        callback(p, AuthCallback.Success(waiting.attempt))
        assertEquals(waiting.copy(finishing = true), p.state)
        assertNull(saved())
        approve(p)
        val signedIn = p.state
        assertTrue(signedIn is AccountState.SignedIn)
        callback(p, AuthCallback.Cancel(waiting.attempt))
        assertEquals("too late to matter", signedIn, p.state)
    }

    @Test
    fun ringsCancelAndErrorEndTheAttempt() = onProcess { p ->
        launch(p)
        callback(p, AuthCallback.Cancel(signIn(p).attempt))
        assertEquals(signedOut(SignInNotice.Cancelled), p.state)
        assertTrue(p.flow.cancelled)

        callback(p, AuthCallback.Error(signIn(p).attempt, RingErrorCode.AUTH_FAILED))
        assertEquals(signedOut(SignInNotice.WalletDeclined(RingErrorCode.AUTH_FAILED)), p.state)
        assertTrue(p.flow.cancelled)
    }

    @Test
    fun aCallbackForAnotherAttemptIsIgnoredWhileWaitingAndNoticedWhenSignedOut() = onProcess { p ->
        launch(p)
        val waiting = signIn(p)
        callback(p, AuthCallback.Cancel(UUID.randomUUID()))
        assertEquals(waiting, p.state)
        p.engine.cancelSignIn()
        runCurrent()
        callback(p, AuthCallback.Success(waiting.attempt))
        assertEquals(signedOut(SignInNotice.StaleCallback), p.state)
    }

    @Test
    fun returningByHandIsFinishingForRingOnly() = onProcess { p ->
        launch(p)
        val ring = signIn(p)
        p.engine.onForeground()
        runCurrent()
        assertEquals(ring.copy(finishing = true), p.state)
        p.engine.cancelSignIn()
        runCurrent()

        val bitkit = signIn(p, AuthSigner.BITKIT)
        p.engine.onForeground()
        runCurrent()
        assertEquals(bitkit, p.state)
    }

    // Killed during a sign-in

    /** Signs in on a process that is killed while the wallet is open, and gives the attempt. */
    private fun TestScope.killedDuringSignIn(): UUID {
        val first = Process(this)
        launch(first)
        val attempt = signIn(first).attempt
        first.kill()
        runCurrent()
        return attempt
    }

    @Test
    fun aSignInTheAppWasKilledDuringGoesOnWithTheTimeItHadLeft() = runTest {
        val attempt = killedDuringSignIn()
        advanceTimeBy(60_000)
        val p = Process(this)
        assertEquals(AccountState.WaitingForWallet(attempt, signer = null, finishing = true), launch(p))
        assertEquals(listOf("$SECRET-flow"), p.client.restoredFlowStates)
        assertTrue("no wallet is opened again", p.wallets.opened.isEmpty())

        advanceTimeBy(policy.resumeWindowMillis - 60_000 - 1)
        runCurrent()
        assertTrue(p.state is AccountState.WaitingForWallet)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(signedOut(SignInNotice.Expired), p.state)
        p.kill()
    }

    @Test
    fun aResumedSignInIsApprovedAndSurvivesTheNextLaunch() = runTest {
        killedDuringSignIn()
        val second = Process(this)
        launch(second)
        approve(second)
        assertTrue(second.state is AccountState.SignedIn)
        second.kill()

        val third = Process(this)
        assertTrue(launch(third) is AccountState.SignedIn)
        assertEquals(listOf("$SECRET-session"), third.client.restoredSecrets)
        third.kill()
    }

    @Test
    fun aCancelThatStartsTheAppWaitsForTheLaunchAndEndsTheResumedAttempt() = runTest {
        val attempt = killedDuringSignIn()
        val p = Process(this)
        p.inbox.offer(AuthCallback.Cancel(attempt))
        repeat(20) { p.inbox.offer(AuthCallback.Success(UUID.randomUUID())) }
        assertEquals(signedOut(SignInNotice.Cancelled), launch(p))
        assertTrue(p.flow.cancelled && p.flow.closed)
        assertEquals(PendingFlowRead.Absent, pendingFlows.read())
        p.kill()
    }

    @Test
    fun aCallbackThatStartsTheAppWithNothingPendingIsStale() = onProcess { p ->
        p.inbox.offer(AuthCallback.Success(UUID.randomUUID()))
        assertEquals(signedOut(SignInNotice.StaleCallback), launch(p))
    }

    @Test
    fun aRecordThatIsTooOldFromTheFutureOrForAnotherEnvironmentIsDeleted() = runTest {
        killedDuringSignIn()
        val good = (pendingFlows.read() as PendingFlowRead.Found).record
        val bad: List<PendingFlowRecord> = listOf(
            good.copy(createdAt = good.createdAt - policy.resumeWindowMillis),
            good.copy(createdAt = good.createdAt + 1),
            good.copy(clientId = "staging.pubky.app"),
            good.copy(homeserver = "another"),
            good.copy(relay = "https://relay.invalid/inbox"),
            good.copy(isSignUp = true, inviteCodeHash = "hash"),
        )
        for (record in bad) {
            pendingFlows.write(record)
            val p = Process(this)
            assertEquals(signedOut(), launch(p))
            assertTrue(p.client.restoredFlowStates.isEmpty())
            assertEquals(PendingFlowRead.Absent, pendingFlows.read())
            p.kill()
        }
    }

    @Test
    fun aSavedFlowTheCrateRefusesIsDeleted() = runTest {
        killedDuringSignIn()
        val p = Process(this)
        p.client.restoreFlowFailure = GrantException.Invalid()
        assertEquals(signedOut(), launch(p))
        assertEquals(PendingFlowRead.Absent, pendingFlows.read())
        p.kill()
    }

    @Test
    fun aSavedFlowThatIsRefusedIsSignedOutOnlyOnceItsRecordIsGone() = runTest {
        killedDuringSignIn()
        val deleting = CompletableDeferred<Unit>()
        val p = Process(this, slowToDelete(deleting))
        p.client.restoreFlowFailure = GrantException.Invalid()
        assertEquals(AccountState.Restoring, launch(p))
        deleting.complete(Unit)
        runCurrent()
        assertEquals(signedOut(), p.state)
        p.kill()
    }

    @Test
    fun aSavedFlowTheNetworkFailsIsKeptWithItsCallbacksForARetry() = runTest {
        val attempt = killedDuringSignIn()
        val p = Process(this)
        p.inbox.offer(AuthCallback.Cancel(attempt))
        p.client.restoreFlowFailure = GrantException.Network()
        assertEquals(AccountState.RestoreFailed(RestoreFailure.PENDING_SIGN_IN_UNAVAILABLE), launch(p))
        assertTrue(pendingFlows.read() is PendingFlowRead.Found)

        p.client.restoreFlowFailure = null
        p.engine.retryRestore()
        runCurrent()
        assertTrue("resumed, then cancelled", p.flow.cancelled)
        assertEquals("the callback waited too", signedOut(SignInNotice.Cancelled), p.state)
        p.kill()
    }

    @Test
    fun aSavedFlowTheNetworkFailsUntilItsTimeHasPassedIsDeleted() = runTest {
        val attempt = killedDuringSignIn()
        val p = Process(this)
        p.client.restoreFlowFailure = GrantException.Network()
        launch(p)
        advanceTimeBy(policy.resumeWindowMillis - 1)
        p.engine.retryRestore()
        runCurrent()
        assertEquals(AccountState.RestoreFailed(RestoreFailure.PENDING_SIGN_IN_UNAVAILABLE), p.state)
        assertEquals(attempt, (pendingFlows.read() as PendingFlowRead.Found).record.attemptId)

        advanceTimeBy(1)
        p.engine.retryRestore()
        runCurrent()
        assertEquals(signedOut(), p.state)
        assertEquals(PendingFlowRead.Absent, pendingFlows.read())
        p.kill()
    }

    @Test
    fun aPendingSignInThatCannotBeReadNowIsKeptForARetry() = runTest {
        val attempt = killedDuringSignIn()
        val p = Process(this)
        p.inbox.offer(AuthCallback.Cancel(attempt))
        pendingFlows.nextRead = PendingFlowRead.Unavailable(failure)
        assertEquals(AccountState.RestoreFailed(RestoreFailure.PENDING_SIGN_IN_UNAVAILABLE), launch(p))
        assertTrue(pendingFlows.read() is PendingFlowRead.Found)

        p.engine.retryRestore()
        runCurrent()
        assertEquals("the callback waited too", signedOut(SignInNotice.Cancelled), p.state)
        p.kill()
    }

    @Test
    fun aPendingSignInThatIsLostForGoodIsDeleted() = runTest {
        killedDuringSignIn()
        val p = Process(this)
        pendingFlows.nextRead = PendingFlowRead.Undecryptable(RecordLoss.KEY_LOST)
        assertEquals(signedOut(), launch(p))
        assertEquals(PendingFlowRead.Absent, pendingFlows.read())
        p.kill()
    }

    // Restore

    private suspend fun save(secret: String = "$SECRET-saved") = sessions.write(StoredSession(PUBKY, secret))

    @Test
    fun aSavedSessionIsRestoredOnceAndAPendingSignInDeleted() = runTest {
        killedDuringSignIn()
        save()
        val p = Process(this)
        assertTrue(launch(p) is AccountState.SignedIn)
        p.engine.start()
        runCurrent()
        assertEquals(listOf("$SECRET-saved"), p.client.restoredSecrets)
        assertEquals(PendingFlowRead.Absent, pendingFlows.read())
        p.kill()
    }

    @Test
    fun aSecretThatChangedIsSavedAgain() = onProcess { p ->
        save()
        p.client.restored = { FakeSession(secret = "$SECRET-rotated") }
        assertTrue(launch(p) is AccountState.SignedIn)
        assertEquals("$SECRET-rotated", saved()?.sessionSecret)
    }

    @Test
    fun aRefusedGrantClearsTheRecordAndKeepsAccountData() = onProcess { p ->
        save()
        p.client.restoreFailure = GrantException.AuthRejected()
        assertEquals(signedOut(), launch(p))
        assertNull(saved())
        assertEquals(0, p.removedAccountData)
    }

    @Test
    fun anyOtherFailureKeepsTheRecordForARetry() = onProcess { p ->
        save()
        p.client.restoreFailure = GrantException.Network()
        assertEquals(AccountState.RestoreFailed(RestoreFailure.HOMESERVER_UNREACHABLE), launch(p))
        val others = listOf(
            GrantException.Unauthorized(), GrantException.Forbidden(), GrantException.NotFound(), GrantException.RateLimited(),
            GrantException.Server(503), GrantException.Invalid(), GrantException.Cancelled(),
        )
        for (error in others) {
            p.client.restoreFailure = error
            p.engine.retryRestore()
            runCurrent()
            assertEquals(AccountState.RestoreFailed(RestoreFailure.SESSION_NOT_CHECKED), p.state)
            assertNotNull(saved())
        }
        p.client.restoreFailure = null
        p.engine.retryRestore()
        runCurrent()
        assertTrue(p.state is AccountState.SignedIn)
    }

    @Test
    fun aSessionOfAnotherPubkyIsClearedAndNotUsed() = onProcess { p ->
        save()
        val other = FakeSession(pubky = "someone-else")
        p.client.restored = { other }
        assertEquals(signedOut(), launch(p))
        assertNull(saved())
        assertTrue(other.closed)
        assertTrue(p.checked.isEmpty())
    }

    @Test
    fun aGrantFromBeforeSocialV1IsClearedAndRevoked() = onProcess { p ->
        save()
        val old = FakeSession(capabilities = listOf("/pub/pubky.app/:rw"))
        p.client.restored = { old }
        assertEquals(signedOut(SignInNotice.PermissionsUpgradeRequired), launch(p))
        assertNull(saved())
        assertDiscarded(old)
        assertEquals(0, p.removedAccountData)
    }

    @Test
    fun aSessionThatCannotBeReadNowIsNeverSignedOutOrDeleted() = onProcess { p ->
        save()
        sessions.nextRead = SessionRead.Unavailable(failure)
        assertEquals(AccountState.RestoreFailed(RestoreFailure.SESSION_STORE_UNAVAILABLE), launch(p))
        assertNotNull(saved())
        p.engine.signIn(AuthSigner.RING)
        runCurrent()
        assertTrue("no sign-in over it", p.client.requests.isEmpty())
        p.engine.retryRestore()
        runCurrent()
        assertTrue(p.state is AccountState.SignedIn)
    }

    @Test
    fun aRecordThatCanNeverBeUsedIsLeftForAnExplicitSignOut() = runTest {
        val cases = listOf(
            SessionRead.Unsupported(2, "grant") to UnusableReason.UNSUPPORTED,
            SessionRead.Undecryptable(RecordLoss.KEY_LOST) to UnusableReason.KEY_LOST,
            SessionRead.Undecryptable(RecordLoss.DAMAGED) to UnusableReason.DAMAGED,
        )
        for ((read, reason) in cases) {
            save()
            val p = Process(this)
            sessions.nextRead = read
            assertEquals(AccountState.UnusableSession(reason), launch(p))
            p.engine.retryRestore()
            runCurrent()
            assertEquals(AccountState.UnusableSession(reason), p.state)
            assertNotNull(saved())

            p.engine.signOut()
            runCurrent()
            assertEquals(signedOut(), p.state)
            assertNull(saved())
            p.kill()
        }
    }

    // The eligibility gate

    @Test
    fun theCheckRunsOnTheSavedSessionBeforeItIsInstalled() = onProcess { p ->
        launch(p)
        signIn(p)
        var savedWhenChecked: StoredSession? = null
        var installedWhenChecked = true
        p.check = {
            savedWhenChecked = saved()
            installedWhenChecked = p.holder.drop() != null
            Eligibility.ELIGIBLE
        }
        val session = approve(p)
        assertEquals(StoredSession(PUBKY, session.secret), savedWhenChecked)
        assertFalse(installedWhenChecked)
        assertEquals(listOf(session), p.checked)
        assertEquals(session, p.holder.drop())
    }

    @Test
    fun anAccountThatNeedsMigrationIsSavedAndNotSignedIn() = onProcess { p ->
        launch(p)
        signIn(p)
        p.check = { Eligibility.NEEDS_MIGRATION }
        val session = approve(p)
        assertEquals(AccountState.MigrationRequired(PUBKY), p.state)
        assertNotNull(saved())
        assertTrue(session.closed)
        assertEquals("not revoked", 0, session.signOuts)
        assertNull(p.holder.drop())

        p.check = { Eligibility.ELIGIBLE }
        p.engine.retryRestore()
        runCurrent()
        assertTrue(p.state is AccountState.SignedIn)
    }

    @Test
    fun anInconclusiveCheckIsRetriedAndNeverPasses() = onProcess { p ->
        launch(p)
        signIn(p)
        p.check = { Eligibility.INCONCLUSIVE }
        approve(p)
        assertEquals(AccountState.RestoreFailed(RestoreFailure.ELIGIBILITY_NOT_CHECKED), p.state)
        p.check = { throw GrantException.Network() }
        p.engine.retryRestore()
        runCurrent()
        assertEquals(AccountState.RestoreFailed(RestoreFailure.ELIGIBILITY_NOT_CHECKED), p.state)
        assertNull(p.holder.drop())
        assertNotNull(saved())
    }

    @Test
    fun aGrantRefusedDuringTheCheckIsCleared() = onProcess { p ->
        launch(p)
        signIn(p)
        p.check = { throw GrantException.AuthRejected() }
        val session = approve(p)
        assertEquals(signedOut(SignInNotice.InsufficientPermissions), p.state)
        assertNull(saved())
        assertDiscarded(session)
    }

    // Signed in and out

    private fun TestScope.signedIn(p: Process): Pair<AccountState.SignedIn, FakeSession> {
        launch(p)
        signIn(p)
        val session = approve(p)
        return p.state as AccountState.SignedIn to session
    }

    @Test
    fun signingOutClearsEverythingLocalWithoutWaitingForTheNetwork() = onProcess { p ->
        val (_, session) = signedIn(p)
        val network = CompletableDeferred<Unit>()
        session.signOutGate = network
        p.engine.signOut()
        runCurrent()
        assertEquals(signedOut(), p.state)
        assertNull(saved())
        assertNull(p.holder.drop())
        assertEquals(1, p.removedAccountData)
        assertEquals("revocation is under way", 1, session.signOuts)
        assertFalse(session.closed)

        signIn(p)
        approve(p)
        assertTrue("the next sign-in does not wait either", p.state is AccountState.SignedIn)
        session.signOutFailure = GrantException.Network()
        network.complete(Unit)
        runCurrent()
        assertTrue(session.closed)
        assertTrue(p.state is AccountState.SignedIn)
        assertNotNull(saved())
    }

    @Test
    fun signingOutRevokesEvenWhenRemovingAccountDataThrows() = runTest {
        // As under any ordinary parent, one failure would cancel everything the engine runs.
        val p = Process(this, parent = Job())
        val (_, session) = signedIn(p)
        p.removeAccountData = { throw IllegalStateException("Fake") }
        p.engine.signOut()
        runCurrent()
        assertDiscarded(session)
        assertNull(saved())
        assertEquals(signedOut(), p.state)

        signIn(p)
        approve(p)
        assertTrue("the engine goes on", p.state is AccountState.SignedIn)
        p.kill()
    }

    @Test
    fun signingOutWhileBusyDoesNothing() = onProcess { p ->
        launch(p)
        val starting = CompletableDeferred<Unit>()
        p.client.startGate = starting
        p.engine.signIn(AuthSigner.RING)
        p.engine.signOut()
        runCurrent()
        assertEquals(AccountState.Starting, p.state)
        starting.complete(Unit)
        runCurrent()
        val waiting = p.state as AccountState.WaitingForWallet
        assertEquals("the same attempt", AuthCallbackLinks.link(AuthCallbackKind.CANCEL, waiting.attempt), p.client.requests.single().cancelLink)
        assertEquals(1, p.wallets.opened.size)

        p.engine.signOut()
        runCurrent()
        assertEquals(waiting, p.state)
        assertTrue(pendingFlows.read() is PendingFlowRead.Found)

        val checking = CompletableDeferred<Eligibility>()
        p.check = { checking.await() }
        approve(p)
        p.engine.signOut()
        runCurrent()
        assertEquals(AccountState.Restoring, p.state)
        checking.complete(Eligibility.INCONCLUSIVE)
        runCurrent()
        assertNotNull(saved())

        val restoring = CompletableDeferred<Unit>()
        p.client.restoreGate = restoring
        p.check = { Eligibility.ELIGIBLE }
        p.engine.retryRestore()
        p.engine.signOut()
        runCurrent()
        assertEquals(AccountState.Restoring, p.state)
        restoring.complete(Unit)
        runCurrent()
        assertTrue(p.state is AccountState.SignedIn)
        assertNotNull(saved())
        assertEquals(0, p.removedAccountData)
    }

    @Test
    fun signingOutAfterAFailedRestoreRevokesFromTheSavedSecret() = onProcess { p ->
        save()
        p.client.restoreFailure = GrantException.Network()
        launch(p)
        p.client.restoreFailure = null
        val session = FakeSession()
        p.client.restored = { session }
        p.engine.signOut()
        runCurrent()
        assertEquals(signedOut(), p.state)
        assertNull(saved())
        assertDiscarded(session)
        assertEquals(1, p.removedAccountData)
    }

    @Test
    fun signingOutDuringACallLetsItEndAndRefusesTheNext() = onProcess { p ->
        val (state, session) = signedIn(p)
        val gate = CompletableDeferred<Unit>()
        val call = async { runCatching { p.holder.perform(state.login) { gate.await(); throw GrantException.AuthRejected() } } }
        runCurrent()
        p.engine.signOut()
        runCurrent()
        signIn(p)
        approve(p)
        val next = p.state as AccountState.SignedIn

        gate.complete(Unit)
        runCurrent()
        assertTrue(call.await().isFailure)
        assertEquals("the old login's refusal is not the new one's", next, p.state)
        assertNotNull(saved())
        assertTrue(runCatching { p.holder.perform(state.login) { } }.exceptionOrNull() is NotSignedInException)
        assertDiscarded(session)
    }

    @Test
    fun aRefusedGrantOnACallSignsOutAndKeepsAccountData() = onProcess { p ->
        val (state, _) = signedIn(p)
        assertTrue(runCatching { p.holder.perform(state.login) { throw GrantException.AuthRejected() } }.isFailure)
        runCurrent()
        assertEquals(signedOut(), p.state)
        assertNull(saved())
        assertEquals(0, p.removedAccountData)
    }

    @Test
    fun aRetryableFailureOnACallStaysSignedIn() = onProcess { p ->
        val (state, _) = signedIn(p)
        for (error in listOf(GrantException.Unauthorized(), GrantException.Network(), GrantException.Server(500), GrantException.Forbidden(), GrantException.RateLimited())) {
            assertTrue(runCatching { p.holder.perform(state.login) { throw error } }.isFailure)
            runCurrent()
            assertEquals(state, p.state)
        }
        assertNotNull(saved())
    }

    @Test
    fun aDeletionStillRunningNeverTakesTheNextAttemptsRecord() {
        val deleting = CompletableDeferred<Unit>()
        onProcess(slowToDelete(deleting)) { p ->
            signedIn(p)
            p.engine.signOut()
            runCurrent()
            assertEquals("signed out at once", signedOut(), p.state)
            p.engine.signIn(AuthSigner.RING)
            runCurrent()
            assertEquals(AccountState.Starting, p.state)
            assertEquals(1, p.client.flows.size)

            deleting.complete(Unit)
            runCurrent()
            val waiting = p.state as AccountState.WaitingForWallet
            assertEquals(waiting.attempt, (pendingFlows.read() as PendingFlowRead.Found).record.attemptId)
        }
    }

    // Redaction

    @Test
    fun noStateHoldsASecret() = onProcess { p ->
        val (state, _) = signedIn(p)
        p.engine.signOut()
        runCurrent()
        signIn(p, AuthSigner.BITKIT)
        p.engine.cancelSignIn()
        runCurrent()
        val text = (p.seen + state + p.client.requests).joinToString()
        assertFalse(text, SECRET in text)
        assertTrue("the waiting state was seen", "WaitingForWallet" in text)
    }

    companion object {
        private const val QUEUED = "queued"

        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun dispatching() = listOf(QUEUED, "immediate")
    }
}
