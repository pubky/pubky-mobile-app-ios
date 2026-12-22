package app.pubky.account

import app.pubky.auth.AttemptClock
import app.pubky.auth.AuthCallback
import app.pubky.auth.AuthCallbackInbox
import app.pubky.auth.AuthCallbackKind
import app.pubky.auth.AuthCallbackLinks
import app.pubky.auth.AuthSigner
import app.pubky.auth.SignInPolicy
import app.pubky.auth.SystemAttemptClock
import app.pubky.auth.WalletOpenOutcome
import app.pubky.auth.WalletOpener
import app.pubky.rustadapter.GrantClient
import app.pubky.rustadapter.GrantException
import app.pubky.rustadapter.GrantFlow
import app.pubky.rustadapter.GrantSession
import app.pubky.rustadapter.SignInRequest
import app.pubky.session.PendingFlowRead
import app.pubky.session.PendingFlowRecord
import app.pubky.session.PendingFlowStore
import app.pubky.session.RecordLoss
import app.pubky.session.SessionHolder
import app.pubky.session.SessionLogin
import app.pubky.session.SessionRead
import app.pubky.session.SessionStore
import app.pubky.session.SessionStoreException
import app.pubky.session.StoredSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.UUID

/** Whether an account may be used on social v1. */
enum class Eligibility {
    ELIGIBLE,
    NEEDS_MIGRATION,

    /** It could not be found out. The session stays saved, and the check runs again on a retry or the next launch. */
    INCONCLUSIVE,
}

/**
 * The blocking social v1 check. It is given a saved session that nothing else can use yet, and must neither keep nor close
 * it. A [GrantException.AuthRejected] it throws ends the session; any other [GrantException] is
 * [Eligibility.INCONCLUSIVE].
 */
fun interface EligibilityCheck {
    suspend fun check(session: GrantSession): Eligibility
}

/** Data the app keeps for accounts beside the session. None exists yet. */
fun interface AccountData {
    /**
     * Removes every account's. Called for an explicit sign-out and nothing else; local work only. An implementation handles
     * its own failures and must not throw: the sign-out goes on past an exception and nothing reports it, so that account's
     * data may be left behind.
     */
    suspend fun removeAll()
}

/**
 * Sign-in, restore and sign-out: iOS `AppSessionModel` and `PubkyAuthService`. One per process; a screen draws [state] and
 * calls the actions, which return at once and do nothing in a state they do not apply to.
 *
 * Every step runs in [scope], whose dispatcher must run one thing at a time (the main thread): between two suspensions
 * nothing else changes the state. [AuthCallbackInbox.setPending] may deliver a waiting callback before it returns, so it
 * comes after the state that callback is judged by. Whatever follows a suspension checks that its attempt is still [live].
 *
 * Only the relay's approval ([GrantFlow.approve]) signs in. A callback only moves or ends the attempt it names.
 */
class AccountEngine(
    private val scope: CoroutineScope,
    private val client: GrantClient,
    private val sessions: SessionStore,
    private val pendingFlows: PendingFlowStore,
    private val holder: SessionHolder,
    private val wallets: WalletOpener,
    private val inbox: AuthCallbackInbox,
    private val eligibility: EligibilityCheck,
    private val accountData: AccountData,
    private val policy: SignInPolicy = SignInPolicy(),
    private val clock: AttemptClock = SystemAttemptClock,
) {
    private class Attempt(val id: UUID, val flow: GrantFlow, val deadline: Long) {
        var timer: Job? = null

        /** The relay's approval is in: the deadline and callbacks no longer matter, the user's cancel still does. */
        var approved = false
    }

    private val _state = MutableStateFlow<AccountState>(AccountState.Launching)
    val state: StateFlow<AccountState> = _state.asStateFlow()

    /** The attempt whose approval would be accepted. Null as soon as it ends or its session starts being saved. */
    private var live: Attempt? = null

    /** The last deletion begun, which waits for the ones before it. A new sign-in waits for it, so none hits its records. */
    private var cleanUp: Job? = null

    init {
        holder.onRejected = { login -> scope.launch { rejected(login) } }
    }

    // Launch and restore

    /** Once per process, whatever starts it: a callback that started the app waits in the inbox until this has decided. */
    fun start() = act {
        if (_state.value != AccountState.Launching) return@act
        scope.launch { inbox.callbacks.collect(::receive) }
        restore()
    }

    fun retryRestore() = act {
        when (_state.value) {
            is AccountState.RestoreFailed, is AccountState.MigrationRequired -> restore()
            else -> Unit
        }
    }

    private suspend fun restore() {
        _state.value = AccountState.Restoring
        when (val read = sessions.read()) {
            SessionRead.Absent -> resumePendingSignIn()
            is SessionRead.Supported -> restoreSession(read.session)
            is SessionRead.Unsupported -> _state.value = AccountState.UnusableSession(UnusableReason.UNSUPPORTED)
            is SessionRead.Undecryptable -> _state.value = AccountState.UnusableSession(
                when (read.loss) {
                    RecordLoss.KEY_LOST -> UnusableReason.KEY_LOST
                    RecordLoss.DAMAGED -> UnusableReason.DAMAGED
                },
            )
            is SessionRead.Unavailable ->
                _state.value = AccountState.RestoreFailed(RestoreFailure.SESSION_STORE_UNAVAILABLE)
        }
    }

    private suspend fun restoreSession(stored: StoredSession) {
        inbox.setPending(null)
        forgetPendingSignIn()
        val session = try {
            client.restoreSession(stored.sessionSecret)
        } catch (error: GrantException) {
            _state.value = when (error) {
                is GrantException.AuthRejected -> {
                    forgetSession()
                    AccountState.SignedOut()
                }
                is GrantException.Network -> AccountState.RestoreFailed(RestoreFailure.HOMESERVER_UNREACHABLE)
                else -> AccountState.RestoreFailed(RestoreFailure.SESSION_NOT_CHECKED)
            }
            return
        }
        if (session.pubky != stored.pubky) {
            forgetSession()
            session.close()
            _state.value = AccountState.SignedOut()
        } else if (!client.covers(session.capabilities, policy.capabilities)) {
            forgetSession()
            _state.value = AccountState.SignedOut(SignInNotice.PermissionsUpgradeRequired)
            revoke(session)
        } else {
            checkAndInstall(session, stored.sessionSecret, refused = SignInNotice.PermissionsUpgradeRequired)
        }
    }

    /** No session: a sign-in the app was killed during goes on, with the time it had left. */
    private suspend fun resumePendingSignIn() {
        val record = when (val read = pendingFlows.read()) {
            is PendingFlowRead.Found -> read.record
            PendingFlowRead.Absent -> return cleaningUp { noPendingSignIn() }
            is PendingFlowRead.Undecryptable -> return forgetPendingThenSignedOut()
            is PendingFlowRead.Unavailable -> return pendingSignInUnavailable()
        }
        val age = clock.wallMillis() - record.createdAt
        val deadline = clock.elapsedMillis() + policy.resumeWindowMillis - age
        val flow = if (age in 0 until policy.resumeWindowMillis && isForThisEnvironment(record)) {
            try {
                client.restoreFlow(record.flowState)
            } catch (_: GrantException.Network) {
                // The crate sets up its HTTP client before it looks at the saved flow, so this says nothing about the flow.
                return pendingSignInUnavailable()
            } catch (_: GrantException) {
                null
            }
        } else {
            null
        }
        if (flow == null) return forgetPendingThenSignedOut()
        begin(Attempt(record.attemptId, flow, deadline), signer = null, finishing = true)
    }

    /**
     * Only as part of [cleaningUp]: a screen may sign in from inside the change of state, and that sign-in must wait until
     * the inbox has been told, or the inbox would not be kept for its callbacks.
     */
    private fun noPendingSignIn(notice: SignInNotice? = null) {
        _state.value = AccountState.SignedOut(notice)
        inbox.setPending(null)
    }

    /** Still undecided: the record stays, and callbacks go on waiting for a retry. */
    private fun pendingSignInUnavailable() {
        _state.value = AccountState.RestoreFailed(RestoreFailure.PENDING_SIGN_IN_UNAVAILABLE)
    }

    /** No Android build saves a sign-up yet, so one is not this build's either. */
    private fun isForThisEnvironment(record: PendingFlowRecord): Boolean =
        !record.isSignUp &&
            record.clientId == policy.clientId &&
            record.homeserver == policy.homeserver &&
            record.relay == policy.relay

    // Sign-in

    /** From [AccountState.SignedOut] only, so a second start while one runs does nothing. */
    fun signIn(signer: AuthSigner) = act {
        if (_state.value !is AccountState.SignedOut) return@act
        _state.value = AccountState.Starting
        cleanUp?.join()

        val id = UUID.randomUUID()
        val flow = try {
            client.startSignIn(request(id))
        } catch (_: GrantException) {
            _state.value = AccountState.SignedOut(SignInNotice.Failed)
            return@act
        }
        val link: String
        try {
            link = flow.authorizationLink()
            // Before the wallet opens, or not at all: the app may be killed while the wallet is in front.
            pendingFlows.write(
                PendingFlowRecord(
                    attemptId = id,
                    isSignUp = false,
                    createdAt = clock.wallMillis(),
                    authorizationUrl = link,
                    flowState = flow.save(),
                    clientId = policy.clientId,
                    homeserver = policy.homeserver,
                    relay = policy.relay,
                    inviteCodeHash = null,
                ),
            )
        } catch (error: Exception) {
            if (error !is GrantException && error !is SessionStoreException) throw error
            cancel(flow)
            flow.close()
            // A write can fail after its file is in place.
            forgetPendingThenSignedOut(SignInNotice.Failed)
            return@act
        }

        val attempt = Attempt(id, flow, clock.elapsedMillis() + policy.attemptTimeoutMillis)
        begin(attempt, signer, finishing = false)
        val outcome = wallets.open(signer, link)
        if (outcome != WalletOpenOutcome.OPENED && live === attempt) {
            end(attempt, SignInNotice.WalletNotOpened(signer, outcome))
        }
    }

    private fun request(attempt: UUID) = SignInRequest(
        capabilities = policy.capabilities,
        clientId = policy.clientId,
        relay = policy.relay,
        source = policy.sourceName,
        successLink = AuthCallbackLinks.link(AuthCallbackKind.SUCCESS, attempt),
        errorLink = AuthCallbackLinks.link(AuthCallbackKind.ERROR, attempt),
        cancelLink = AuthCallbackLinks.link(AuthCallbackKind.CANCEL, attempt),
    )

    fun cancelSignIn() = act { live?.let { end(it, SignInNotice.Cancelled) } }

    /**
     * The app is in front again. A return from Ring by hand is taken as a sign that the approval is coming; one from
     * Bitkit, which never returns by itself, is not.
     */
    fun onForeground() = act {
        val attempt = live ?: return@act
        val waiting = _state.value as? AccountState.WaitingForWallet ?: return@act
        if (!expireIfDue(attempt) && waiting.signer == AuthSigner.RING) _state.value = waiting.copy(finishing = true)
    }

    private fun begin(attempt: Attempt, signer: AuthSigner?, finishing: Boolean) {
        live = attempt
        _state.value = AccountState.WaitingForWallet(attempt.id, signer, finishing)
        // May end the attempt at once, when its callback already waits: what follows allows for that.
        inbox.setPending(attempt.id)
        attempt.timer = scope.launch {
            // delay() may stand still while the device sleeps, so the clock decides; onForeground and the approval ask it too.
            while (!expireIfDue(attempt)) delay(attempt.deadline - clock.elapsedMillis())
        }
        scope.launch { awaitApproval(attempt) }
    }

    /** Whether [attempt] is over: ended before, or now because its deadline has passed. */
    private fun expireIfDue(attempt: Attempt): Boolean {
        if (live !== attempt) return true
        if (attempt.approved || clock.elapsedMillis() < attempt.deadline) return false
        end(attempt, SignInNotice.Expired)
        return true
    }

    /**
     * Nothing can revive [attempt] from here, and whatever it still brings is discarded ([awaitApproval]). Until the state
     * says signed out no action applies, and its callbacks are dropped.
     */
    private fun end(attempt: Attempt, notice: SignInNotice) {
        live = null
        attempt.timer?.cancel()
        scope.launch { cancel(attempt.flow) }
        forgetPendingThenSignedOut(notice)
    }

    private fun receive(callback: AuthCallback) {
        val attempt = live
        val state = _state.value
        when {
            attempt != null && !attempt.approved && attempt.id == callback.attempt -> when (callback) {
                // The approval is on its way, not here.
                is AuthCallback.Success ->
                    if (state is AccountState.WaitingForWallet) _state.value = state.copy(finishing = true)
                is AuthCallback.Cancel -> end(attempt, SignInNotice.Cancelled)
                is AuthCallback.Error -> end(attempt, SignInNotice.WalletDeclined(callback.code))
            }
            state is AccountState.SignedOut -> _state.value = AccountState.SignedOut(SignInNotice.StaleCallback)
        }
    }

    /** Runs as long as the flow does. Never cancelled itself: [end] stops the flow, so a session that slips past is revoked. */
    private suspend fun awaitApproval(attempt: Attempt) {
        val session = try {
            attempt.flow.approve()
        } catch (_: GrantException) {
            null
        } finally {
            attempt.flow.close()
        }
        if (expireIfDue(attempt)) {
            session?.let(::revoke)
            return
        }
        if (session == null) return end(attempt, SignInNotice.Failed)

        // The relay has handed its message over, so the saved flow is of no more use.
        attempt.approved = true
        attempt.timer?.cancel()
        inbox.setPending(null)
        forgetPendingSignIn()

        if (!client.covers(session.capabilities, policy.capabilities)) {
            end(attempt, SignInNotice.InsufficientPermissions)
            revoke(session)
            return
        }
        val secret = try {
            session.exportSecret()
        } catch (_: GrantException) {
            null
        }
        if (live !== attempt || secret == null) {
            if (live === attempt) end(attempt, SignInNotice.SessionNotSaved)
            revoke(session)
            return
        }
        // Committed: from here a cancel finds no attempt, so none can land between the write and its result.
        live = null
        _state.value = AccountState.Restoring
        try {
            sessions.write(StoredSession(session.pubky, secret))
        } catch (_: SessionStoreException) {
            forgetPendingThenSignedOut(SignInNotice.SessionNotSaved)
            revoke(session)
            return
        }
        checkAndInstall(session, secret, refused = SignInNotice.InsufficientPermissions)
    }

    // The gate

    /** Runs the blocking check on [session], whose record is saved, and signs in only when it passes. */
    private suspend fun checkAndInstall(session: GrantSession, storedSecret: String, refused: SignInNotice) {
        val result = try {
            eligibility.check(session)
        } catch (_: GrantException.AuthRejected) {
            forgetSession()
            _state.value = AccountState.SignedOut(refused)
            revoke(session)
            return
        } catch (_: GrantException) {
            Eligibility.INCONCLUSIVE
        }
        when (result) {
            Eligibility.ELIGIBLE -> {
                saveAgainIfChanged(session, storedSecret)
                _state.value = AccountState.SignedIn(holder.install(session))
            }
            Eligibility.NEEDS_MIGRATION -> {
                session.close()
                _state.value = AccountState.MigrationRequired(session.pubky)
            }
            Eligibility.INCONCLUSIVE -> {
                session.close()
                _state.value = AccountState.RestoreFailed(RestoreFailure.ELIGIBILITY_NOT_CHECKED)
            }
        }
    }

    /** Before the session is installed, so no refusal or sign-out can delete the record while this writes it. */
    private suspend fun saveAgainIfChanged(session: GrantSession, storedSecret: String) {
        try {
            val secret = session.exportSecret()
            if (secret != storedSecret) sessions.write(StoredSession(session.pubky, secret))
        } catch (_: GrantException) {
            // The saved record still restores.
        } catch (_: SessionStoreException) {
            // Likewise.
        }
    }

    // Sign-out

    /**
     * Signed out at once and never held up by the network: the grant is revoked, best effort, after everything local.
     *
     * As on iOS it does nothing in [AccountState.Starting], [AccountState.WaitingForWallet] (which has [cancelSignIn]) and
     * [AccountState.Restoring], nor in [AccountState.Launching] and [AccountState.SignedOut].
     */
    fun signOut() = act {
        when (_state.value) {
            is AccountState.SignedIn, is AccountState.RestoreFailed, is AccountState.UnusableSession,
            is AccountState.MigrationRequired -> Unit
            else -> return@act
        }
        val held = holder.drop()
        cleaningUp(first = { _state.value = AccountState.SignedOut() }) {
            inbox.setPending(null)
            val secret = if (held == null) (sessions.read() as? SessionRead.Supported)?.session?.sessionSecret else null
            bestEffort { sessions.delete() }
            bestEffort { pendingFlows.delete() }
            try {
                accountData.removeAll()
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // Its failure must not end [scope], and the revocation with it.
            } finally {
                if (held != null) revoke(held) else if (secret != null) revoke(secret)
            }
        }
    }

    /** The holder has dropped [login], whose grant was refused. The account's data stays. */
    private fun rejected(login: SessionLogin) {
        if (_state.value != AccountState.SignedIn(login)) return
        forgetSession()
        _state.value = AccountState.SignedOut()
    }

    private fun revoke(session: GrantSession) {
        scope.launch {
            try {
                session.signOut()
            } catch (_: GrantException) {
                // Best effort: the grant also expires on the homeserver.
            } finally {
                session.close()
            }
        }
    }

    private fun revoke(secret: String) {
        scope.launch {
            try {
                revoke(client.restoreSession(secret))
            } catch (_: GrantException) {
                // As above.
            }
        }
    }

    private suspend fun cancel(flow: GrantFlow) {
        try {
            flow.cancel()
        } catch (_: GrantException) {
            // It had already ended.
        }
    }

    private fun forgetSession() = cleaningUp { bestEffort { sessions.delete() } }

    private fun forgetPendingSignIn() = cleaningUp { bestEffort { pendingFlows.delete() } }

    /**
     * Signed out only once the deletion was attempted, as on iOS. The other way round, an app killed in between would resume
     * at its next launch a sign-in the user was told had ended.
     */
    private fun forgetPendingThenSignedOut(notice: SignInNotice? = null) = cleaningUp {
        bestEffort { pendingFlows.delete() }
        noPendingSignIn(notice)
    }

    /**
     * Runs [first] at once and [work] after the deletions before it. Both may change the state, and a screen may answer from
     * inside that change, so [cleanUp] is set before either runs: a sign-in waits for this one, and a later one stays last.
     */
    private fun cleaningUp(first: () -> Unit = {}, work: suspend () -> Unit) {
        val previous = cleanUp
        val job = scope.launch(start = CoroutineStart.LAZY) {
            previous?.join()
            work()
        }
        cleanUp = job
        first()
        job.start()
    }

    private suspend fun bestEffort(delete: suspend () -> Unit) {
        try {
            delete()
        } catch (_: SessionStoreException) {
            // As on iOS: the next launch finds the record again, and refuses or replaces it.
        }
    }

    private fun act(action: suspend () -> Unit) {
        scope.launch { action() }
    }
}
