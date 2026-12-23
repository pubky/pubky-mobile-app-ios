package app.pubky.account

import app.pubky.auth.AttemptClock
import app.pubky.auth.WalletPlatform
import app.pubky.rustadapter.GrantClient
import app.pubky.rustadapter.GrantException
import app.pubky.rustadapter.GrantFlow
import app.pubky.rustadapter.GrantSession
import app.pubky.rustadapter.SignInRequest
import app.pubky.session.FakeSession
import app.pubky.session.REVISION
import app.pubky.session.SECRET
import kotlinx.coroutines.CompletableDeferred

/** Stands in for the crate. Everything runs on the test's one thread. */
internal class FakeGrantClient : GrantClient {
    var startFailure: GrantException? = null

    /** Holds [startSignIn] until completed. */
    var startGate: CompletableDeferred<Unit>? = null
    var restoreFlowFailure: GrantException? = null
    var restoreFailure: GrantException? = null

    /** Holds [restoreSession] until completed. */
    var restoreGate: CompletableDeferred<Unit>? = null

    /** Applied to each flow as it is made. */
    var configureFlow: (FakeFlow) -> Unit = {}

    /** Answers [restoreSession]; a new one per call by default. */
    var restored: (String) -> FakeSession = { FakeSession(secret = it) }

    val requests = mutableListOf<SignInRequest>()
    val flows = mutableListOf<FakeFlow>()
    val restoredFlowStates = mutableListOf<String>()
    val restoredSecrets = mutableListOf<String>()

    override suspend fun startSignIn(request: SignInRequest): GrantFlow {
        startGate?.await()
        startFailure?.let { throw it }
        requests += request
        val link = request.signUp?.let { "pubkyauth://signup_grant?secret=$SECRET&hs=${it.homeserver}&st=${it.inviteCode}" }
        return (if (link == null) FakeFlow() else FakeFlow(link)).also(configureFlow).also(flows::add)
    }

    override suspend fun restoreFlow(state: String): GrantFlow {
        restoredFlowStates += state
        restoreFlowFailure?.let { throw it }
        return FakeFlow().also(configureFlow).also(flows::add)
    }

    override suspend fun restoreSession(secret: String): GrantSession {
        restoredSecrets += secret
        restoreGate?.await()
        restoreFailure?.let { throw it }
        return restored(secret)
    }

    override fun covers(granted: List<String>, required: String): Boolean = granted.containsAll(required.split(','))

    override fun migrationRevision(): Long = REVISION
}

internal class FakeFlow(private val link: String = "pubkyauth://signin_grant?secret=$SECRET") : GrantFlow {
    private val answer = CompletableDeferred<Result<GrantSession>>()
    var saveFailure: GrantException? = null

    /** The approval has already left the relay: [cancel] comes too late to stop it. */
    var cancelComesTooLate = false
    var cancelled = false
        private set
    var closed = false
        private set

    fun approveWith(session: GrantSession) {
        answer.complete(Result.success(session))
    }

    fun failWith(error: GrantException) {
        answer.complete(Result.failure(error))
    }

    override suspend fun authorizationLink(): String = link

    override suspend fun save(): String {
        saveFailure?.let { throw it }
        return "$SECRET-flow"
    }

    override suspend fun approve(): GrantSession = answer.await().getOrThrow()

    override suspend fun cancel() {
        if (closed) throw GrantException.Closed()
        cancelled = true
        if (!cancelComesTooLate) answer.complete(Result.failure(GrantException.Cancelled()))
    }

    override fun close() {
        closed = true
    }
}

/** Both wallets installed and willing, unless told otherwise. */
internal class FakeWallets : WalletPlatform {
    var installed = true
    var handles = true
    var opens = true

    /** Runs as the wallet opens. */
    var onOpen: () -> Unit = {}
    val opened = mutableListOf<String>()

    /** Which app each of [opened] went to. */
    val packages = mutableListOf<String?>()

    override fun isInstalled(packageName: String) = installed
    override fun handles(packageName: String, link: String) = handles
    override fun open(link: String, packageName: String?): Boolean {
        if (!opens) return false
        onOpen()
        opened += link
        packages += packageName
        return true
    }
}

/** Follows the test's virtual time, plus the time the device was asleep, which `delay` does not see. */
internal class FakeClock(private val virtualTime: () -> Long) : AttemptClock {
    var asleep = 0L
    override fun elapsedMillis() = 1_000_000 + virtualTime() + asleep
    override fun wallMillis() = 1_790_000_000_000 + virtualTime() + asleep
}
