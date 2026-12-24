package app.pubky.debug

import android.content.Context
import androidx.compose.runtime.Composable
import app.pubky.account.AccountData
import app.pubky.account.AccountEngine
import app.pubky.account.AccountFeed
import app.pubky.account.AccountRoute
import app.pubky.account.ProfileMarkStore
import app.pubky.account.ProfileReader
import app.pubky.attachments.AttachmentScratch
import app.pubky.attachments.AttachmentTools
import app.pubky.auth.AttemptClock
import app.pubky.auth.AuthCallback
import app.pubky.auth.AuthCallbackInbox
import app.pubky.auth.AuthSigner
import app.pubky.auth.SignInPolicy
import app.pubky.auth.SystemAttemptClock
import app.pubky.auth.WalletOpener
import app.pubky.auth.WalletPlatform
import app.pubky.compose.ComposerDraftStore
import app.pubky.compose.Composers
import app.pubky.compose.PostWriteService
import app.pubky.migration.MigrationRecordStore
import app.pubky.preferences.ViewerPreferencesState
import app.pubky.profile.DeviceAvatarTools
import app.pubky.profile.ProfileWriteService
import app.pubky.rustadapter.GrantClient
import app.pubky.rustadapter.GrantException
import app.pubky.rustadapter.GrantFlow
import app.pubky.rustadapter.GrantSession
import app.pubky.rustadapter.MediaFiles
import app.pubky.rustadapter.MigrationOutcome
import app.pubky.rustadapter.MigrationProgress
import app.pubky.rustadapter.MigrationReport
import app.pubky.rustadapter.MigrationStep
import app.pubky.rustadapter.PublicReadException
import app.pubky.rustadapter.SignInRequest
import app.pubky.rustadapter.SocialObjects
import app.pubky.session.AndroidKeystoreKeys
import app.pubky.session.EncryptedPendingFlowStore
import app.pubky.session.EncryptedRecordFile
import app.pubky.session.EncryptedSessionStore
import app.pubky.session.KeyError
import app.pubky.session.KeySource
import app.pubky.session.PendingFlowRead
import app.pubky.session.PendingFlowStore
import app.pubky.session.RecordLoss
import app.pubky.session.RecordPurpose
import app.pubky.session.SessionHolder
import app.pubky.session.SessionRead
import app.pubky.session.SessionStore
import app.pubky.session.StoreFailure
import app.pubky.session.StoredSession
import app.pubky.signup.EncryptedPendingInviteStore
import app.pubky.signup.HomegateService
import app.pubky.signup.PendingInviteStore
import app.pubky.signup.Signup
import app.pubky.social.SocialWriteService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import javax.crypto.SecretKey
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A made-up account for looking at the account's screens: the real [AccountEngine] and [Signup] over a grant client,
 * wallets, a Homegate and a profile read that play [script]. Nothing here reaches a network, a wallet app, the Play Store or a phone. Its records are files of their
 * own under [directory], never the ones a real account will use. What the account stores goes to a [ScriptedHomeserver] there. The debug build shows it only when asked to
 * ([AccountScript.EXTRA]); the minified and release builds contain none of it.
 *
 * [pace] is how long each scripted call takes. Main thread only, as the engine.
 */
class ScriptedAccount(
    private val script: AccountScript,
    private val scope: CoroutineScope,
    private val directory: File,
    sessionStore: SessionStore,
    pendingFlowStore: PendingFlowStore,
    private val inviteStore: PendingInviteStore,
    clock: AttemptClock = SystemAttemptClock,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    var pace: Duration = 600.milliseconds,
) {
    private val policy = SignInPolicy()
    private val used = mutableSetOf<String>()
    private val savedSessions = sessionStore
    private val savedFlows = pendingFlowStore
    private val inbox = AuthCallbackInbox()
    private val grants = Grants()
    private val wallets = WalletOpener(Wallets())
    private val migrationRecords = MigrationRecordStore(File(directory, "migration"), ioDispatcher)

    /** There while Bitkit has the request, which the saved sign-in does not say. */
    private val bitkitMark = File(directory, "in-bitkit")
    private val profileMarks = ProfileMarkStore(File(directory, "profile-exists"), ioDispatcher)
    private val drafts = ComposerDraftStore(File(directory, "drafts"), ioDispatcher)
    private val holder = SessionHolder()

    /** What the signed-in account has stored. */
    val homeserver = ScriptedHomeserver(File(directory, "homeserver.json"), script.onboarding, ioDispatcher)

    /**
     * For a script whose account has no profile: what its onboarding, and then its shell, are shown over. Set before [start] or not at all;
     * without it [Route] takes any shell.
     */
    var feed: AccountFeed? = null

    /** Always known, for whichever account is let in: the synthetic feed brings a policy of its own. */
    private val preferences = MutableStateFlow(preferencesOf(EXISTING_PUBKY))

    private fun preferencesOf(pubky: String) =
        ViewerPreferencesState.Known(pubky, blursModerated = true, mutedAuthors = emptySet(), isFresh = true)

    /** What was opened in place of a wallet or a store page: a package, or the page's address. Never a sign-in's link. */
    val opened = mutableListOf<String>()

    val engine = AccountEngine(
        scope = scope,
        client = grants,
        sessions = object : SessionStore by savedSessions {
            override suspend fun read(): SessionRead = when {
                script.record == ScriptedRecord.UNREADABLE_ONCE && first("session") -> SessionRead.Unavailable(failure)
                script.record == ScriptedRecord.KEY_LOST && first("session") -> SessionRead.Undecryptable(RecordLoss.KEY_LOST)
                else -> savedSessions.read()
            }
        },
        pendingFlows = object : PendingFlowStore by savedFlows {
            override suspend fun read(): PendingFlowRead =
                if (script.record == ScriptedRecord.UNREADABLE_SIGN_IN_ONCE && first("flow")) {
                    PendingFlowRead.Unavailable(failure)
                } else {
                    savedFlows.read()
                }
        },
        invites = inviteStore,
        holder = holder,
        wallets = wallets,
        inbox = inbox,
        feedData = { feed },
        migrationRecords = migrationRecords,
        profiles = ProfileReader(::readProfile),
        profileMarks = profileMarks,
        accountData = object : AccountData {
            override suspend fun activate(pubky: String) {
                preferences.value = preferencesOf(pubky)
            }

            override suspend fun removeAll() = Unit
        },
        policy = policy,
        clock = clock,
    )

    val homegate = ScriptedHomegateTransport(script.homegate) { pace }
    val signup = Signup(
        scope = scope,
        homegate = HomegateService(homegate),
        invites = inviteStore,
        homeserver = policy.homeserver,
        clock = clock,
        account = engine.state,
        dismissNotice = engine::dismissNotice,
        signUp = engine::signUp,
    )

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) { engine.state.collect { followWithFeed() } }
        scope.launch(start = CoroutineStart.UNDISPATCHED) { preferences.collect { followWithFeed() } }
    }

    private fun followWithFeed() {
        feed?.follow(engine.state.value, preferences.value, SyntheticViewerPolicy, finishOnboarding = engine::finishOnboarding)
    }

    /** What writes to [homeserver] as the signed-in account, as [app.pubky.account.AccountGraph.composers] does to a real one. */
    fun composers(objects: SocialObjects, files: MediaFiles, scratch: AttachmentScratch?) = Composers.Factory { reader, ownPosts, login ->
        val posts = PostWriteService(holder, login, objects)
        val tools = scratch?.let { AttachmentTools.of(holder, login, posts, files, it) }
        Composers(
            posts, reader, ownPosts, drafts, scope,
            SocialWriteService(holder, login, objects), ProfileWriteService(holder, login, objects), tools,
            tools?.let { DeviceAvatarTools(it.scratch, it.publisher::uploadAlone) },
            support = ScriptedSupport().service,
        )
    }

    /**
     * Starts the engine. A [fresh] launch first puts the records where the script wants them; an activity rebuilt after the
     * process was killed goes on with what that process had saved.
     */
    fun start(fresh: Boolean) {
        scope.launch {
            if (fresh) {
                savedSessions.delete()
                savedFlows.delete()
                inviteStore.remove()
                migrationRecords.removeAll()
                profileMarks.removeAll()
                drafts.removeAll()
                homeserver.clear()
                feed?.removeAll()
                when (script.record) {
                    ScriptedRecord.NONE, ScriptedRecord.UNREADABLE_SIGN_IN_ONCE -> Unit
                    ScriptedRecord.SESSION, ScriptedRecord.KEY_LOST, ScriptedRecord.UNREADABLE_ONCE ->
                        savedSessions.write(StoredSession(EXISTING_PUBKY, SESSION_SECRET))
                    ScriptedRecord.NEW_SESSION -> savedSessions.write(StoredSession(NEW_PUBKY, NEW_SESSION_SECRET))
                    ScriptedRecord.OTHER_VERSION ->
                        savedSessions.write(StoredSession(StoredSession.CURRENT_SCHEMA + 1, "later", EXISTING_PUBKY, SESSION_SECRET))
                }
            }
            engine.start()
        }
    }

    /** The wallet approves now: for [ScriptedWallet.SILENT]. */
    fun approve() = grants.approve()

    fun close() {
        scope.cancel()
        feed?.end()
    }

    fun openPlayPage(signer: AuthSigner): Boolean = wallets.openPlayPage(signer)

    @Composable
    fun Route(shell: @Composable () -> Unit) = AccountRoute(
        engine = engine,
        signup = signup,
        preferences = preferences,
        openPlayPage = ::openPlayPage,
        onReturn = engine::onForeground,
        retry = engine::retryRestore,
        shell = shell,
    )

    private fun first(what: String): Boolean = used.add(what)

    private suspend fun answer(what: String, how: ScriptedAnswer) {
        delay(pace)
        when (how) {
            ScriptedAnswer.WORKS -> Unit
            ScriptedAnswer.NEVER -> awaitCancellation()
            ScriptedAnswer.OFFLINE_ONCE -> if (first(what)) throw GrantException.Network()
            ScriptedAnswer.REFUSED_ONCE -> if (first(what)) throw GrantException.Server(503)
        }
    }

    private suspend fun readProfile(url: String): String {
        delay(pace)
        when (script.profile) {
            ScriptedProfile.EXISTS -> Unit
            ScriptedProfile.MISSING -> return homeserver.read(url) ?: throw PublicReadException.NotFound()
            ScriptedProfile.OFFLINE_ONCE -> if (first("profile")) throw PublicReadException.Unreachable()
            ScriptedProfile.LATE -> delay(AccountEngine.PROFILE_CHECK_TIMEOUT + 3.seconds)
        }
        return "{}"
    }

    private inner class Grants : GrantClient {
        private var flow: Flow? = null
        private var request: SignInRequest? = null

        fun approve() {
            flow?.approveNow()
        }

        /** Ring coming back to the app, which it does through the link the request gave it. */
        fun callBack(link: (SignInRequest) -> String) {
            val callback = request?.let(link)?.let(AuthCallback::parse) ?: return
            scope.launch {
                delay(pace)
                inbox.offer(callback)
            }
        }

        override suspend fun startSignIn(request: SignInRequest): GrantFlow {
            answer("start", script.start)
            this.request = request
            withContext(ioDispatcher) { bitkitMark.delete() }
            return Flow(isSignUp = request.signUp != null).also { flow = it }
        }

        override suspend fun restoreFlow(state: String): GrantFlow {
            val wasInBitkit = withContext(ioDispatcher) { bitkitMark.exists() }
            return Flow(isSignUp = state == SIGN_UP_FLOW).also {
                it.isInBitkit = wasInBitkit
                flow = it
            }
        }

        fun openedIn(packageName: String?) {
            if (packageName !in AuthSigner.BITKIT.packages) return
            flow?.isInBitkit = true
            // At once: the app may be killed as soon as the wallet is in front.
            directory.mkdirs()
            bitkitMark.createNewFile()
        }

        override suspend fun restoreSession(secret: String): GrantSession {
            answer("restore", script.restore)
            return Session(policy.capabilities.split(','), isNew = secret == NEW_SESSION_SECRET)
        }

        override fun covers(granted: List<String>, required: String): Boolean = granted.containsAll(required.split(','))

        override fun migrationRevision(): Long = REVISION
    }

    private inner class Flow(private val isSignUp: Boolean) : GrantFlow {
        var isInBitkit = false

        /** False when the flow was cancelled. */
        private val approved = CompletableDeferred<Boolean>()

        fun approveNow() {
            approved.complete(true)
        }

        override suspend fun authorizationLink(): String = "pubkyauth://synthetic"
        override suspend fun save(): String = if (isSignUp) SIGN_UP_FLOW else "synthetic-flow"

        override suspend fun approve(): GrantSession {
            val isApproved = when (script.wallet) {
                ScriptedWallet.APPROVES, ScriptedWallet.NO_BITKIT_KEY -> withTimeoutOrNull(pace * 5) { approved.await() } ?: true
                else -> approved.await()
            }
            if (!isApproved) throw GrantException.Cancelled()
            val asked = policy.capabilities.split(',')
            val isNew = isSignUp && !(isInBitkit && script.bitkitHasPubky)
            return Session(if (script.approvesEverything) asked else asked.take(1), isNew)
        }

        override suspend fun cancel() {
            approved.complete(false)
        }

        override fun close() = Unit
    }

    private inner class Session(override val capabilities: List<String>, private val isNew: Boolean) : GrantSession {
        override val pubky: String = if (isNew) NEW_PUBKY else EXISTING_PUBKY
        override suspend fun exportSecret(): String = if (isNew) NEW_SESSION_SECRET else SESSION_SECRET
        override suspend fun signOut() = delay(pace)

        override suspend fun getText(url: String): String? {
            delay(pace)
            return homeserver.read(url)
        }

        override suspend fun listAll(url: String): List<String> = homeserver.list(url)

        override suspend fun exists(url: String): Boolean = getText(url) != null

        override suspend fun putText(url: String, text: String) {
            delay(pace)
            homeserver.write(url, text)
        }

        /** Its bytes are not kept: the device's copy is what is shown. */
        override suspend fun putFile(url: String, filePath: String) = putText(url, "")

        override suspend fun delete(url: String) {
            delay(pace)
            homeserver.delete(url)
        }

        override suspend fun readMigrationFlag(): Long? {
            answer("flag", script.flag)
            return if (script.needsMigration) null else REVISION
        }

        override suspend fun hasLegacySocialData(): Boolean = script.needsMigration

        override suspend fun runSocialV1Migration(
            stopOnLegacyData: Boolean,
            onProgress: (MigrationProgress) -> Unit,
        ): MigrationReport {
            for (done in 1..ITEMS) {
                delay(pace)
                onProgress(MigrationProgress(MigrationStep.POSTS, done, ITEMS))
            }
            return MigrationReport(MigrationOutcome.Migrated, REVISION, ITEMS, ITEMS, 1, 0, 0)
        }

        override fun close() = Unit
    }

    private inner class Wallets : WalletPlatform {
        override fun isInstalled(packageName: String): Boolean = script.wallet != ScriptedWallet.MISSING

        override fun handles(packageName: String, link: String): Boolean =
            script.wallet != ScriptedWallet.NO_BITKIT_KEY || packageName !in AuthSigner.BITKIT.packages

        override fun open(link: String, packageName: String?): Boolean {
            val isWallet = AuthSigner.entries.any { packageName in it.packages }
            if (isWallet && script.wallet == ScriptedWallet.BROKEN) return false
            if (isWallet) grants.openedIn(packageName)
            opened += if (isWallet) packageName.orEmpty() else link
            // Only Ring calls back.
            if (packageName in AuthSigner.RING.packages) {
                when (script.wallet) {
                    ScriptedWallet.CANCELS -> grants.callBack { it.cancelLink }
                    ScriptedWallet.DECLINES -> grants.callBack { "${it.errorLink}&errorCode=AUTH_FAILED&errorMessage=synthetic" }
                    else -> Unit
                }
            }
            return true
        }
    }

    companion object {
        /** Under `noBackupFilesDir`. Named in app/build.gradle.kts's check that no other build has it. */
        const val DIRECTORY = "account-synthetic"
        private const val SESSION_SECRET = "synthetic-account-secret"
        private const val NEW_SESSION_SECRET = "synthetic-account-secret-new"
        private const val SIGN_UP_FLOW = "synthetic-sign-up-flow"
        private const val REVISION = 1L
        private const val ITEMS = 5L

        /** What the wallets have before any sign-up: the synthetic feed's viewer, whose Home the shell shows, whoever is signed in. */
        val EXISTING_PUBKY = SyntheticNexus.VIEWER.id

        /** What a sign-up makes. */
        val NEW_PUBKY = EXISTING_PUBKY.dropLast(4) + "newy"
        private val failure = StoreFailure(StoreFailure.Source.KEYSTORE, "Synthetic")

        /** On the device, over real encrypted files and Keystore keys of its own. */
        fun on(context: Context, script: AccountScript): ScriptedAccount = under(
            context.noBackupFilesDir,
            AndroidKeystoreKeys(),
            script,
            CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
        )

        /** Its records in a directory of their own under [root], which a real account's share, and so do their [keys]. */
        internal fun under(
            root: File,
            keys: KeySource,
            script: AccountScript,
            scope: CoroutineScope,
            clock: AttemptClock = SystemAttemptClock,
            ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        ): ScriptedAccount {
            val directory = File(root, DIRECTORY)
            val ownKeys = PrefixedKeys("$DIRECTORY.", keys)
            fun record(purpose: RecordPurpose) = EncryptedRecordFile(directory, purpose, ownKeys, ioDispatcher)
            return ScriptedAccount(
                script = script,
                scope = scope,
                directory = directory,
                sessionStore = EncryptedSessionStore(record(RecordPurpose.SESSION)),
                pendingFlowStore = EncryptedPendingFlowStore(record(RecordPurpose.PENDING_FLOW)),
                inviteStore = EncryptedPendingInviteStore(record(RecordPurpose.PENDING_INVITE)),
                clock = clock,
                ioDispatcher = ioDispatcher,
            )
        }
    }
}

/** Keeps the keys apart from the real records': deleting a record deletes every key its names begin with. */
private class PrefixedKeys(private val prefix: String, private val keys: KeySource) : KeySource {
    override fun load(name: String): SecretKey? = keys.load(prefix + name)
    override fun create(name: String): SecretKey = keys.create(prefix + name)
    override fun delete(name: String) = keys.delete(prefix + name)
    override fun deleteAll(prefix: String) = keys.deleteAll(this.prefix + prefix)
    override fun describe(error: Throwable): KeyError = keys.describe(error)
}
