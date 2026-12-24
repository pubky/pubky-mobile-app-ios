package app.pubky.account

import android.content.Context
import app.pubky.attachments.AttachmentScratch
import app.pubky.attachments.AttachmentTools
import app.pubky.attachments.LegacyFileDeletion
import app.pubky.auth.AndroidWalletPlatform
import app.pubky.auth.AttemptClock
import app.pubky.auth.AuthCallbackInbox
import app.pubky.auth.SignInPolicy
import app.pubky.auth.SystemAttemptClock
import app.pubky.auth.WalletOpener
import app.pubky.bookmarks.BookmarkService
import app.pubky.compose.ComposerDraftStore
import app.pubky.collections.CollectionWriteService
import app.pubky.compose.Composers
import app.pubky.compose.PostWriteService
import app.pubky.deletion.AccountDeletion
import app.pubky.deletion.AccountDeletionService
import app.pubky.feeds.SavedFeeds
import app.pubky.feeds.SavedFeedsService
import app.pubky.migration.MigrationRecordStore
import app.pubky.moderation.ViewerPolicy
import app.pubky.notifications.LastReadService
import app.pubky.notifications.LastReadStore
import app.pubky.notifications.Notifications
import app.pubky.preferences.PreferencesPolicy
import app.pubky.preferences.ViewerPreferences
import app.pubky.preferences.ViewerPreferencesReader
import app.pubky.preferences.ViewerPreferencesStore
import app.pubky.preferences.ViewerPreferencesWriter
import app.pubky.profile.DeviceAvatarTools
import app.pubky.profile.ProfileWriteService
import app.pubky.rustadapter.GrantClient
import app.pubky.rustadapter.LegacyFileAddresses
import app.pubky.rustadapter.MediaFiles
import app.pubky.rustadapter.PublicReads
import app.pubky.rustadapter.RustGrantClient
import app.pubky.rustadapter.RustLegacyFileAddresses
import app.pubky.rustadapter.RustMediaFiles
import app.pubky.rustadapter.RustSocialObjects
import app.pubky.rustadapter.SocialObjects
import app.pubky.search.RecentSearchStore
import app.pubky.session.EncryptedPendingFlowStore
import app.pubky.session.EncryptedSessionStore
import app.pubky.session.PendingFlowStore
import app.pubky.session.SessionHolder
import app.pubky.session.SessionLogin
import app.pubky.session.SessionStore
import app.pubky.signup.EncryptedPendingInviteStore
import app.pubky.signup.HomegateService
import app.pubky.signup.OkHttpHomegateTransport
import app.pubky.signup.PendingInviteStore
import app.pubky.signup.Signup
import app.pubky.social.SocialWriteService
import app.pubky.support.SupportService
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The account's parts joined: [engine], and as its data [preferences], read whenever an account is signed in, the drafts, and the
 * files picked for them.
 * One per process, on the main thread, and it lives as long as [scope]: its stores order their work within one instance.
 *
 * Only the debug build constructs one, when asked to. It is not in [app.pubky.AppContainer], which every build has: the
 * minified and release builds must not contain the engine yet (`check<Variant>SyntheticFeed` in app/build.gradle.kts).
 */
class AccountGraph(
    private val scope: CoroutineScope,
    client: GrantClient,
    sessions: SessionStore,
    pendingFlows: PendingFlowStore,
    invites: PendingInviteStore,
    homegate: HomegateService,
    val wallets: WalletOpener,
    inbox: AuthCallbackInbox,
    migrationRecords: MigrationRecordStore,
    profileMarks: ProfileMarkStore,
    preferencesStore: ViewerPreferencesStore,
    private val drafts: ComposerDraftStore,
    /** The process's one, which others of its parts may hold too. */
    private val attachments: AttachmentScratch,
    /** [PublicReads.get], or a test's stand-in for it. */
    private val getPublic: suspend (url: String) -> String,
    /** What each account searched for; null where nothing is remembered. */
    val recentSearches: RecentSearchStore? = null,
    /** Until when each account has read its notifications; null shows none. */
    private val lastReads: LastReadStore? = null,
    clock: AttemptClock = SystemAttemptClock,
    policy: SignInPolicy = SignInPolicy(),
    /** Where the [attachments] are deleted. */
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    /** Builds the viewer's mutes. */
    objects: SocialObjects = RustSocialObjects,
) {
    private val holder = SessionHolder()

    val preferences = ViewerPreferences(
        scope, holder, ViewerPreferencesReader(holder, getPublic), ViewerPreferencesWriter(holder, objects), preferencesStore,
    )

    /** For the signed-in account's feed, and only once [preferences] are known. */
    val viewerPolicy: ViewerPolicy = PreferencesPolicy(preferences.state, scope)

    /** Shown to the account once signed in with its preferences known; set before [engine] starts, or not at all. */
    var feed: AccountFeed? = null

    val engine = AccountEngine(
        scope = scope,
        client = client,
        sessions = sessions,
        pendingFlows = pendingFlows,
        invites = invites,
        holder = holder,
        wallets = wallets,
        inbox = inbox,
        feedData = { feed },
        migrationRecords = migrationRecords,
        profiles = ProfileReader(getPublic),
        profileMarks = profileMarks,
        accountData = PreferencesAndDrafts(),
        policy = policy,
        clock = clock,
    )

    /** "New here?". It asks Homegate for nothing until it is opened. */
    val signup = Signup(
        scope = scope,
        homegate = homegate,
        invites = invites,
        homeserver = policy.homeserver,
        clock = clock,
        account = engine.state,
        dismissNotice = engine::dismissNotice,
        signUp = engine::signUp,
    )

    /**
     * What the engine keeps and removes beside the feed's: a login that ended by itself leaves the preferences and the drafts for
     * the same account, and only a sign-out removes the searches, everybody's, as on iOS. The attachments are no draft's by then: each
     * composer deletes its own when its login ends.
     */
    private inner class PreferencesAndDrafts : AccountData {
        override suspend fun activate(pubky: String) {
            preferences.activate(pubky)
            drafts.removeOthers(pubky)
        }

        override suspend fun removeAll() {
            try {
                preferences.removeAll()
            } finally {
                try {
                    drafts.removeAll()
                } finally {
                    try {
                        recentSearches?.removeAll()
                    } finally {
                        withContext(ioDispatcher) { attachments.purge() }
                    }
                }
            }
        }
    }

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) { engine.state.collect(::followAccount) }
        scope.launch(start = CoroutineStart.UNDISPATCHED) { preferences.state.collect { followWithFeed() } }
    }

    /**
     * What writes as the signed-in account, for the feeds of [feed]. Each belongs to the login of its feed, which is there only once that
     * account was let in (migration, profile and preferences), and every write goes through [holder] as that login, so none is sent after it.
     * The drafts are the ones a sign-out and another account remove.
     */
    fun composers(
        objects: SocialObjects,
        files: MediaFiles = RustMediaFiles,
        legacyFiles: LegacyFileAddresses = RustLegacyFileAddresses,
        /** Where messages to Pubky's support desk go. Null, as for every test, sends none. */
        support: SupportService? = null,
    ) = Composers.Factory { reader, ownPosts, login ->
        val posts = PostWriteService(holder, login, objects)
        val tools = AttachmentTools.of(holder, login, posts, files, attachments)
        val profile = ProfileWriteService(holder, login, objects)
        val deletion = AccountDeletionService(holder, login)
        val collections = CollectionWriteService(holder, login, objects, tools.publisher::uploadAlone)
        Composers(
            posts, reader, ownPosts, drafts, scope,
            SocialWriteService(holder, login, objects), profile, tools,
            DeviceAvatarTools(attachments, tools.publisher::uploadAlone), LegacyFileDeletion(holder, login, reader, legacyFiles, getPublic),
            BookmarkService(holder, login, objects), collections, support,
            AccountDeletion(
                deletion::deleteAll,
                withoutOtherWrites = { delete ->
                    deletion.withoutOtherWrites(listOfNotNull(profile.oneAtATime, collections.oneAtATime, preferences.settingsTurn(login)), delete)
                },
                signOut = { signOut(login) },
                scope,
            ),
        )
    }

    /** The user's sign-out, unless [login] has ended already: another's is left alone. Returns once it has ended. */
    private suspend fun signOut(login: SessionLogin) {
        fun AccountState.isOf(login: SessionLogin) = this is AccountState.SignedIn && this.login == login
        if (engine.state.value.isOf(login)) engine.signOut()
        engine.state.first { !it.isOf(login) }
    }

    /** The notifications of the feeds of [feed], each of its feed's login as [composers] are. */
    fun notifications(): Notifications.Factory? = lastReads?.let { store ->
        Notifications.Factory { reader, login -> Notifications(reader, LastReadService(holder, login, getPublic), store.of(login.owner), scope) }
    }

    /** The saved feeds of the feeds of [feed], likewise. */
    fun savedFeeds(objects: SocialObjects) = SavedFeeds.Factory { reader, login -> SavedFeeds(SavedFeedsService(holder, login, objects), reader, scope) }

    /** The app is in front again after the user was elsewhere: iOS's `scenePhase` becoming active. */
    fun onReturn() {
        engine.onForeground()
        followAccount(engine.state.value)
    }

    /** The Retry of whichever screen offers one. */
    fun retry() {
        if (engine.state.value is AccountState.SignedIn) preferences.retry() else engine.retryRestore()
    }

    /** Also ends the policy's answers with the login, however that ended. */
    private fun followAccount(state: AccountState) {
        if (state is AccountState.SignedIn) preferences.load(state.login) else preferences.forget()
        followWithFeed()
        // iOS's rule for them: gone with the session, whether it was signed out of, refused or not there at the start. The homeserver has the mark.
        if (state is AccountState.SignedOut) scope.launch(start = CoroutineStart.UNDISPATCHED) { lastReads?.removeAll() }
    }

    private fun followWithFeed() {
        feed?.follow(engine.state.value, preferences.state.value, viewerPolicy, preferences, engine::finishOnboarding)
    }

    companion object {
        /**
         * The real one: the crate, the wallets on this device, and every record in its own place. It makes no request until
         * its engine is started and finds something saved, or the user signs in. [inbox] is the one the activity fills.
         * Only a test against another relay than the public one passes [wallets], [policy] and [client], which watches the crate's.
         */
        fun on(
            context: Context,
            scope: CoroutineScope,
            inbox: AuthCallbackInbox,
            publicReads: PublicReads,
            wallets: WalletOpener = WalletOpener(AndroidWalletPlatform(context)),
            policy: SignInPolicy = SignInPolicy(),
            client: GrantClient = RustGrantClient(),
        ) = AccountGraph(
            scope = scope,
            client = client,
            sessions = EncryptedSessionStore(context),
            pendingFlows = EncryptedPendingFlowStore(context),
            invites = EncryptedPendingInviteStore(context),
            homegate = HomegateService(OkHttpHomegateTransport()),
            wallets = wallets,
            inbox = inbox,
            migrationRecords = MigrationRecordStore(context),
            profileMarks = ProfileMarkStore(context),
            preferencesStore = ViewerPreferencesStore(context),
            drafts = ComposerDraftStore(context),
            attachments = AttachmentScratch.of(context),
            getPublic = publicReads::get,
            recentSearches = RecentSearchStore(context),
            lastReads = LastReadStore(context),
            policy = policy,
        )
    }
}
