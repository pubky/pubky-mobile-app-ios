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
import app.pubky.migration.MigrationEntry
import app.pubky.migration.MigrationGate
import app.pubky.migration.MigrationGateResult
import app.pubky.migration.MigrationRecordStore
import app.pubky.migration.MigrationStage
import app.pubky.notifications.LastReadStore
import app.pubky.rustadapter.GrantClient
import app.pubky.rustadapter.GrantException
import app.pubky.rustadapter.GrantFlow
import app.pubky.rustadapter.GrantSession
import app.pubky.rustadapter.SignInRequest
import app.pubky.rustadapter.SignUpTarget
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
import app.pubky.signup.PendingInvite
import app.pubky.signup.PendingInviteRead
import app.pubky.signup.PendingInviteStore
import app.pubky.signup.SignupInvite
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.security.MessageDigest
import java.util.UUID
import kotlin.time.Duration.Companion.seconds

/**
 * Data the app keeps for accounts beside the session, [MigrationRecordStore], [ProfileMarkStore] and [LastReadStore]: iOS `AccountScopedStore`.
 * [AccountGraph] joins the preferences and the drafts.
 */
interface AccountData {
    /**
     * [pubky] is about to become the active account: whatever is kept for another one goes. Called before anything can read
     * that data, and again by a retry; local work only. An implementation handles its own failures and must not throw. If it
     * does, the account is not let in.
     */
    suspend fun activate(pubky: String)

    /**
     * Removes every account's. Called for an explicit sign-out and nothing else; local work only. An implementation handles
     * its own failures and must not throw: the sign-out goes on past an exception and nothing reports it, so that account's
     * data may be left behind.
     */
    suspend fun removeAll()
}

/**
 * Sign-in, sign-up, restore and sign-out: iOS `AppSessionModel` and `PubkyAuthService`. One per process; a screen draws [state] and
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
    /** The code a sign-up is resumed with, removed once any session has started and at no other time. */
    private val invites: PendingInviteStore,
    private val holder: SessionHolder,
    private val wallets: WalletOpener,
    private val inbox: AuthCallbackInbox,
    private val migrationRecords: MigrationRecordStore,
    private val profiles: ProfileReader,
    private val profileMarks: ProfileMarkStore,
    private val accountData: AccountData,
    private val policy: SignInPolicy = SignInPolicy(),
    private val clock: AttemptClock = SystemAttemptClock,
    /** The cached feed's, beside [accountData]; null without one. */
    private val feedData: () -> AccountData? = { null },
    /** Until when each account has read its notifications: only a sign-out removes it, everybody's. Null keeps none. */
    private val lastReads: LastReadStore? = null,
) {
    /** [isSignUp] is saved with the pending sign-in, so it holds in a process that only finds that one. */
    private class Attempt(val id: UUID, val isSignUp: Boolean, val flow: GrantFlow, val deadline: Long) {
        var timer: Job? = null

        /** The relay's approval is in: the deadline and callbacks no longer matter, the user's cancel still does. */
        var approved = false
    }

    /** The social v1 gate of one saved session, which only the gate has until it passes. */
    private class Migration(val session: GrantSession, val gate: MigrationGate, val job: Job)

    /**
     * The session in the holder, from the moment the gate let it through until the login ends. Whatever follows a
     * suspension checks that it is still [account].
     */
    private class Account(val login: SessionLogin) {
        /**
         * The `profile.json` read, shared by every wait until its answer is used: one that has started cannot be stopped, so
         * a retry waits for it. Null again once it has failed, whoever was waiting.
         */
        var read: Deferred<ProfilePresence>? = null
    }

    private val _state = MutableStateFlow<AccountState>(AccountState.Launching)
    val state: StateFlow<AccountState> = _state.asStateFlow()

    /** The attempt whose approval would be accepted. Null as soon as it ends or its session starts being saved. */
    private var live: Attempt? = null

    /** From the moment its session is saved or restored until the gate ends or the user signs out of it. */
    private var migration: Migration? = null

    /** Only set where the migration gate has passed, so nothing about a profile can be decided before that. */
    private var account: Account? = null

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

    /**
     * From [AccountState.RestoreFailed] and [AccountState.ProfileMissing]. As on iOS a session that is already held is not
     * restored a second time: only its profile is checked again.
     */
    fun retryRestore() = act {
        if (_state.value !is AccountState.RestoreFailed && _state.value !is AccountState.ProfileMissing) return@act
        val held = account
        if (held != null) checkProfile(held) else restore()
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
                is GrantException.Network,
                is GrantException.RecordUnresolved,
                is GrantException.HomeserverUnreachable,
                -> AccountState.RestoreFailed(RestoreFailure.HOMESERVER_UNREACHABLE)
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
            passGate(session, stored.sessionSecret, MigrationEntry.RESTORE)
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
        val isUsable = age in 0 until policy.resumeWindowMillis && isForThisEnvironment(record) &&
            (!record.isSignUp || (isForTheSavedInvite(record) ?: return pendingSignInUnavailable()))
        val flow = if (isUsable) {
            try {
                client.restoreFlow(record.flowState)
            } catch (error: GrantException) {
                when (error) {
                    // The crate sets up its HTTP client before it looks at the saved flow, so this says nothing about the
                    // flow.
                    is GrantException.Network,
                    is GrantException.RecordUnresolved,
                    is GrantException.HomeserverUnreachable,
                    -> return pendingSignInUnavailable()
                    else -> null
                }
            }
        } else {
            null
        }
        if (flow == null) return forgetPendingThenSignedOut()
        begin(Attempt(record.attemptId, record.isSignUp, flow, deadline), signer = null, finishing = true)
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

    private fun isForThisEnvironment(record: PendingFlowRecord): Boolean =
        record.clientId == policy.clientId &&
            record.homeserver == policy.homeserver &&
            record.relay == policy.relay

    /** Whether the sign-up in [record] uses the code that is still saved. Null when that cannot be read right now. */
    private suspend fun isForTheSavedInvite(record: PendingFlowRecord): Boolean? = when (val read = invites.read()) {
        is PendingInviteRead.Found ->
            read.invite.isUsable(policy.homeserver, clock.wallMillis()) && record.inviteCodeHash == hashOf(read.invite.code)
        PendingInviteRead.Absent -> false
        is PendingInviteRead.Unavailable -> null
    }

    private fun hashOf(inviteCode: String): String =
        MessageDigest.getInstance("SHA-256").digest(inviteCode.encodeToByteArray()).toHexString()

    // Sign-in

    /** From [AccountState.SignedOut] only, so a second start while one runs does nothing. */
    fun signIn(signer: AuthSigner) = act { start(signer, invite = null, unsaved = null) }

    /**
     * As [signIn], and [signer] makes a pubky and signs it up with [invite] first. However it ends, the saved code stays until a
     * session starts: the wallet may not have used it. [unsaved] is the code's record while it is not known to be saved: it is
     * written before anything else, or no wallet opens.
     */
    fun signUp(signer: AuthSigner, invite: SignupInvite, unsaved: PendingInvite?) = act { start(signer, invite, unsaved) }

    private suspend fun start(signer: AuthSigner, invite: SignupInvite?, unsaved: PendingInvite?) {
        if (_state.value !is AccountState.SignedOut) return
        _state.value = AccountState.Starting
        cleanUp?.join()

        try {
            // As the flow's record below: without its code, a sign-up the app was killed during is dropped, and the code lost.
            unsaved?.let { invites.write(it) }
        } catch (_: SessionStoreException) {
            _state.value = AccountState.SignedOut(SignInNotice.Failed)
            return
        }

        val id = UUID.randomUUID()
        val flow = try {
            client.startSignIn(request(id, invite))
        } catch (_: GrantException) {
            _state.value = AccountState.SignedOut(SignInNotice.Failed)
            return
        }
        val link: String
        try {
            link = flow.authorizationLink()
            // Before the wallet opens, or not at all: the app may be killed while the wallet is in front.
            pendingFlows.write(
                PendingFlowRecord(
                    attemptId = id,
                    isSignUp = invite != null,
                    createdAt = clock.wallMillis(),
                    authorizationUrl = link,
                    flowState = flow.save(),
                    clientId = policy.clientId,
                    homeserver = policy.homeserver,
                    relay = policy.relay,
                    inviteCodeHash = invite?.let { hashOf(it.code) },
                ),
            )
        } catch (error: Exception) {
            if (error !is GrantException && error !is SessionStoreException) throw error
            cancel(flow)
            flow.close()
            // A write can fail after its file is in place.
            forgetPendingThenSignedOut(SignInNotice.Failed)
            return
        }

        val attempt = Attempt(id, invite != null, flow, clock.elapsedMillis() + policy.attemptTimeoutMillis)
        begin(attempt, signer, finishing = false)
        val outcome = wallets.open(signer, link)
        if (outcome != WalletOpenOutcome.OPENED && live === attempt) {
            end(attempt, SignInNotice.WalletNotOpened(signer, outcome))
        }
    }

    private fun request(attempt: UUID, invite: SignupInvite?) = SignInRequest(
        capabilities = policy.capabilities,
        clientId = policy.clientId,
        relay = policy.relay,
        source = policy.sourceName,
        successLink = AuthCallbackLinks.link(AuthCallbackKind.SUCCESS, attempt),
        errorLink = AuthCallbackLinks.link(AuthCallbackKind.ERROR, attempt),
        cancelLink = AuthCallbackLinks.link(AuthCallbackKind.CANCEL, attempt),
        signUp = invite?.let { SignUpTarget(it.homeserver, it.code) },
    )

    /** The user has gone on to something else, and what the last attempt left to say no longer applies. */
    fun dismissNotice() = act { if (_state.value is AccountState.SignedOut) _state.value = AccountState.SignedOut() }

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
        _state.value = AccountState.WaitingForWallet(attempt.id, signer, finishing, attempt.isSignUp)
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
        passGate(session, secret, if (attempt.isSignUp) MigrationEntry.SIGN_UP else MigrationEntry.SIGN_IN)
    }

    // The migration gate

    /**
     * Starts the blocking social v1 gate on [session], whose record is saved, and goes on only once it passes. The state
     * stays [AccountState.Restoring] unless the gate has something to show.
     */
    private fun passGate(session: GrantSession, storedSecret: String, entry: MigrationEntry) {
        lateinit var started: Migration
        val gate = MigrationGate(session, entry, migrationRecords, client.migrationRevision()) { stage ->
            // A gate the user signed out of may still be winding down.
            if (migration === started) _state.value = AccountState.Migrating(session.pubky, stage)
        }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val result = gate.run()
            ensureActive()
            // From here there is no gate to sign out of.
            migration = null
            when (result) {
                MigrationGateResult.Passed -> {
                    _state.value = AccountState.Restoring
                    saveAgainIfChanged(session, storedSecret)
                    checkProfile(Account(holder.install(session)).also { account = it })
                }
                is MigrationGateResult.Refused -> {
                    forgetSession()
                    _state.value = AccountState.SignedOut(result.notice)
                    revoke(session)
                }
                MigrationGateResult.NotChecked -> {
                    session.close()
                    _state.value = AccountState.RestoreFailed(RestoreFailure.MIGRATION_NOT_CHECKED)
                }
            }
        }
        started = Migration(session, gate, job)
        migration = started
        job.start()
    }

    /** The user agrees to the update, at [MigrationStage.Confirm]. */
    fun startMigration() = act { migration?.gate?.startUpdate() }

    /** At [MigrationStage.Blocked]. */
    fun retryMigration() = act { migration?.gate?.retry() }

    /** At [MigrationStage.Summary]. */
    fun acknowledgeMigrationSummary() = act { migration?.gate?.acknowledgeSummary() }

    /**
     * The gate's own sign-out, while it is on screen: iOS `signOutFromMigration`. As [signOut], and it does not wait for
     * the run either: that one is told to stop, records nothing more, and its session is freed only once it has stopped.
     */
    fun signOutFromMigration() = act {
        val leaving = migration ?: return@act
        if (_state.value !is AccountState.Migrating) return@act
        migration = null
        leaving.job.cancel()
        endSession(leaving.session)
    }

    /** iOS saves it after installing. Here it is before the session is installed, so no refusal or sign-out can delete the record while this writes it. */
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

    // The profile check

    /**
     * Signs [checked] in once its profile is known to exist: iOS `becomeAuthenticated`. The state stays
     * [AccountState.Restoring] meanwhile, in which only a refused grant can end the login.
     */
    private suspend fun checkProfile(checked: Account) {
        val pubky = checked.login.owner
        _state.value = AccountState.Restoring
        val activated = try {
            accountData.activate(pubky)
            feedData()?.activate(pubky)
            true
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // Another account's data may still be there.
            false
        }
        if (account !== checked) return
        if (!activated) {
            _state.value = AccountState.RestoreFailed(RestoreFailure.PROFILE_NOT_CHECKED)
            return
        }
        val marked = profileMarks.isMarked(pubky)
        if (account !== checked) return
        if (!marked) {
            val presence = withTimeoutOrNull(PROFILE_CHECK_TIMEOUT) { read(checked).await() }
            if (account !== checked) return
            // An answer that comes later is kept for the next retry.
            if (presence != null) checked.read = null
            when (presence) {
                ProfilePresence.EXISTS -> profileMarks.mark(pubky)
                ProfilePresence.MISSING -> {
                    bestEffort { invites.remove() }
                    if (account === checked) _state.value = AccountState.ProfileMissing(checked.login)
                }
                ProfilePresence.UNKNOWN ->
                    _state.value = AccountState.RestoreFailed(RestoreFailure.PROFILE_NOT_CHECKED)
                null -> _state.value = AccountState.RestoreFailed(RestoreFailure.PROFILE_CHECK_TIMED_OUT)
            }
            if (account !== checked || presence != ProfilePresence.EXISTS) return
        }
        bestEffort { invites.remove() }
        if (account === checked) _state.value = AccountState.SignedIn(checked.login)
    }

    /** The onboarding of [login] is done, so there is a profile: iOS `finishOnboarding`. Only from [AccountState.ProfileMissing], for that very login. */
    fun finishOnboarding(login: SessionLogin) = act {
        val finished = account?.takeIf { it.login == login } ?: return@act
        if (_state.value != AccountState.ProfileMissing(login)) return@act
        profileMarks.mark(login.owner)
        if (account === finished && _state.value == AccountState.ProfileMissing(login)) _state.value = AccountState.SignedIn(login)
    }

    private fun read(of: Account): Deferred<ProfilePresence> {
        of.read?.let { return it }
        // Lazy, so that it is known before it can end.
        val read = scope.async(start = CoroutineStart.LAZY) {
            profiles.presence(of.login.owner).also { if (it == ProfilePresence.UNKNOWN) of.read = null }
        }
        of.read = read
        read.start()
        return read
    }

    // Sign-out

    /**
     * Signed out at once and never held up by the network: the grant is revoked, best effort, after everything local.
     *
     * As on iOS it does nothing in [AccountState.Starting], [AccountState.WaitingForWallet] (which has [cancelSignIn]),
     * [AccountState.Restoring] and [AccountState.Migrating] (which has [signOutFromMigration]), nor in
     * [AccountState.Launching] and [AccountState.SignedOut].
     */
    fun signOut() = act {
        when (_state.value) {
            is AccountState.SignedIn, is AccountState.RestoreFailed, is AccountState.UnusableSession,
            is AccountState.ProfileMissing,
            -> Unit
            else -> return@act
        }
        endSession(holder.drop())
    }

    /** An explicit sign-out of [held], or without it of the session the record holds. */
    private fun endSession(held: GrantSession?) {
        account = null
        cleaningUp(
            first = { _state.value = AccountState.SignedOut() },
            // Before the session's record, as on iOS: whatever an app killed from here on leaves, it is no agreement to
            // migrate.
            beforeWaiting = {
                removing { migrationRecords.removeAll() }
                removing { profileMarks.removeAll() }
                removing { lastReads?.removeAll() }
            },
        ) {
            inbox.setPending(null)
            val secret = if (held == null) (sessions.read() as? SessionRead.Supported)?.session?.sessionSecret else null
            bestEffort { sessions.delete() }
            bestEffort { pendingFlows.delete() }
            try {
                // The failure of one must not keep the other, end [scope], or take the revocation with it.
                removing { accountData.removeAll() }
                removing { feedData()?.removeAll() }
            } finally {
                if (held != null) revoke(held) else if (secret != null) revoke(secret)
            }
        }
    }

    private suspend fun removing(removeAll: suspend () -> Unit) {
        try {
            removeAll()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // The rest of the sign-out matters more, and the revocation with it.
        }
    }

    /**
     * The holder has dropped [login], whose grant was refused, signed in or while its profile is checked, could not be
     * checked or is missing: iOS `sessionRejected`. The account's data and the marks of its profile and its
     * notifications stay.
     */
    private fun rejected(login: SessionLogin) {
        if (account?.login != login) return
        account = null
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
     *
     * [beforeWaiting] does not wait for the deletions before it, which may be slow.
     */
    private fun cleaningUp(
        first: () -> Unit = {},
        beforeWaiting: suspend () -> Unit = {},
        work: suspend () -> Unit,
    ) {
        val previous = cleanUp
        val job = scope.launch(start = CoroutineStart.LAZY) {
            beforeWaiting()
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

    companion object {
        /** How long a screen waits for the profile's read: iOS and web, 12 seconds. */
        val PROFILE_CHECK_TIMEOUT = 12.seconds
    }
}
