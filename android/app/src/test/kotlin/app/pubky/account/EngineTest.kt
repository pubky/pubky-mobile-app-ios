package app.pubky.account

import app.pubky.auth.AuthCallback
import app.pubky.auth.AuthCallbackInbox
import app.pubky.auth.AuthSigner
import app.pubky.auth.SignInPolicy
import app.pubky.auth.WalletOpener
import app.pubky.migration.MigrationRecordStore
import app.pubky.session.FakeSession
import app.pubky.session.InMemoryPendingFlowStore
import app.pubky.session.InMemorySessionStore
import app.pubky.session.PUBKY
import app.pubky.session.PendingFlowStore
import app.pubky.session.SECRET
import app.pubky.session.SessionHolder
import app.pubky.session.SessionRead
import app.pubky.session.SessionStore
import app.pubky.session.StoreFailure
import app.pubky.session.StoredSession
import app.pubky.signup.InMemoryPendingInviteStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.io.File

/**
 * The engine over fakes and virtual time. Every test runs twice: with each resumption queued, and with each run at once
 * where it happens ([MainLikeDispatcher]).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(Parameterized::class)
abstract class EngineTest(private val dispatching: String) {
    internal val failure = StoreFailure(StoreFailure.Source.KEYSTORE, "Fake")
    internal val policy = SignInPolicy()

    /** What outlives a process: the migration's records on disk, and the two others. A [Process] is one run over them. */
    @get:Rule
    val disk = TemporaryFolder()
    internal val sessions = InMemorySessionStore()
    internal val pendingFlows = InMemoryPendingFlowStore()
    internal val invites = InMemoryPendingInviteStore()

    internal inner class Process(
        test: TestScope,
        pending: PendingFlowStore = pendingFlows,
        sessionStore: SessionStore = sessions,
        parent: Job = SupervisorJob(),
        recordsDirectory: File = disk.root.resolve("migration"),
    ) {
        private val dispatcher: CoroutineDispatcher =
            StandardTestDispatcher(test.testScheduler).let { if (dispatching == QUEUED) it else MainLikeDispatcher(it) }
        val scope = CoroutineScope(parent + dispatcher)
        val clock = FakeClock { test.currentTime }
        val client = FakeGrantClient()
        val wallets = FakeWallets()
        val inbox = AuthCallbackInbox()
        val holder = SessionHolder()
        val activated = mutableListOf<String>()
        var activateAccountData: suspend () -> Unit = {}

        /** The profile reads begun, by URL, and what answers each: a profile unless told otherwise. */
        val profileReads = mutableListOf<String>()
        var profile: suspend () -> String = { "{}" }
        val marks = ProfileMarkStore(disk.root.resolve("profile-exists"), StandardTestDispatcher(test.testScheduler))
        var removedAccountData = 0
        var removeAccountData: suspend () -> Unit = {}
        val records = MigrationRecordStore(recordsDirectory, StandardTestDispatcher(test.testScheduler))
        val seen = mutableListOf<AccountState>()

        /** Runs as the screen would, inside the change of state when resumptions run in place. */
        var onState: (AccountState) -> Unit = {}
        val engine = AccountEngine(
            scope = scope,
            client = client,
            sessions = sessionStore,
            pendingFlows = pending,
            invites = invites,
            holder = holder,
            wallets = WalletOpener(wallets),
            inbox = inbox,
            migrationRecords = records,
            profiles = ProfileReader {
                profileReads += it
                profile()
            },
            profileMarks = marks,
            accountData = object : AccountData {
                override suspend fun activate(pubky: String) {
                    activated += pubky
                    activateAccountData()
                }

                override suspend fun removeAll() {
                    removedAccountData += 1
                    removeAccountData()
                }
            },
            policy = policy,
            clock = clock,
        )
        val state get() = engine.state.value
        val flow get() = client.flows.last()

        init {
            scope.launch {
                engine.state.collect {
                    seen += it
                    onState(it)
                }
            }
        }

        /** The process is gone; what it was doing never finishes. */
        fun kill() = scope.cancel()
    }

    /** Runs [body] on one process and ends it, whose timers would otherwise be waited for. */
    internal fun onProcess(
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

    internal fun TestScope.launch(process: Process): AccountState {
        process.engine.start()
        runCurrent()
        return process.state
    }

    internal fun TestScope.signIn(process: Process, signer: AuthSigner = AuthSigner.RING): AccountState.WaitingForWallet {
        process.engine.signIn(signer)
        runCurrent()
        return process.state as AccountState.WaitingForWallet
    }

    internal fun TestScope.approve(process: Process, session: FakeSession = FakeSession()): FakeSession {
        process.flow.approveWith(session)
        runCurrent()
        return session
    }

    internal fun TestScope.callback(process: Process, callback: AuthCallback) {
        process.inbox.offer(callback)
        runCurrent()
    }

    internal suspend fun saved(): StoredSession? = (sessions.read() as? SessionRead.Supported)?.session

    internal fun signedOut(notice: SignInNotice? = null) = AccountState.SignedOut(notice)

    internal fun assertDiscarded(session: FakeSession) {
        assertEquals("revoked", 1, session.signOuts)
        assertTrue(session.closed)
    }

    internal suspend fun save(secret: String = "$SECRET-saved") = sessions.write(StoredSession(PUBKY, secret))

    companion object {
        private const val QUEUED = "queued"

        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun dispatching() = listOf(QUEUED, "immediate")
    }
}
