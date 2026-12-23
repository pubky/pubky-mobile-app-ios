package app.pubky.account

import app.pubky.Feed
import app.pubky.compose.Composers
import app.pubky.feeds.SavedFeeds
import app.pubky.moderation.ModerationRules
import app.pubky.moderation.Protections
import app.pubky.moderation.ViewerPolicy
import app.pubky.nexus.NexusReader
import app.pubky.nexus.NexusRepository
import app.pubky.notifications.Notifications
import app.pubky.onboarding.Onboarding
import app.pubky.onboarding.OnboardingSnapshot
import app.pubky.pictures.PictureStore
import app.pubky.pictures.Pictures
import app.pubky.preferences.ViewerPreferences
import app.pubky.preferences.ViewerPreferencesState
import app.pubky.search.RecentSearchStore
import app.pubky.session.SessionLogin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

/**
 * The signed-in account's feed over the one [repository] (and the one cache and [pictures]) of the process.
 *
 * A [Feed] belongs to one login. It is there once that login's preferences are known and its [Onboarding], if it needs one, is done, and gone as soon as the login has ended,
 * however it did: its reader is closed and the cache's epoch moves on ([app.pubky.nexus.NexusCache.endReads]), so an answer of
 * Nexus still out is neither shown nor stored. The next login, of the same account too, gets another reader and other protections. Nothing
 * asks Nexus before there is a feed.
 *
 * What stays on the device is iOS's rule for its cache: an explicit sign-out removes it ([removeAll]), a refused grant leaves it for
 * the same account, and another account's activation removes it first ([activate]). The pictures go with it, where iOS keeps them.
 *
 * On the main thread, as [AccountGraph], which has one.
 */
class AccountFeed(
    private val repository: NexusRepository,
    private val rules: ModerationRules,
    private val pictures: Pictures?,
    /** What is kept of [pictures]; a test, which cannot build them, brings its own. */
    private val stored: PictureStore? = pictures,
    /** What writes for it ([AccountGraph.composers]), which only the debug build passes; null shows no way to write. */
    private val composers: Composers.Factory? = null,
    /** The one [AccountGraph] empties at a sign-out. */
    private val recentSearches: RecentSearchStore? = null,
    /** [AccountGraph.notifications]; null shows none. */
    private val notifications: Notifications.Factory? = null,
    /** [AccountGraph.savedFeeds]; null shows none. */
    private val savedFeeds: SavedFeeds.Factory? = null,
) : AccountData {
    /**
     * [feed] is null while no account may be shown. [isContinued] as long as every login so far was one this process found saved: its
     * screens go on where the process before left them. After a sign-in or a login's end they start anew. [onboarding] is there from the moment
     * the account is known to have no profile until its feed is, and [behind] with it: that feed, whose pictures, protections and follows
     * the onboarding shows people with.
     */
    data class State(val feed: Feed? = null, val isContinued: Boolean = true, val onboarding: Onboarding? = null, val behind: Feed? = null)

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    /** Whose [current] is. */
    private var login: SessionLogin? = null

    /** The login's feed, which is [State.feed] once its onboarding, if it has one, is done and its preferences are known. */
    private var current: Feed? = null

    /** Left by the process before, for the first login of this one. */
    private var interrupted: OnboardingSnapshot? = null

    /** Tells an onboarding of this feed, which goes on by itself, from one a process before was at. */
    private val process = UUID.randomUUID().toString()

    /** Whether [login] is signed in: until then its account has no profile. */
    private var isSignedIn = false
    private var signIn: (SessionLogin) -> Unit = {}

    /**
     * The account's state, or what is known of its preferences, is another. [policy] answers for the account signed in, which changes
     * [editable]. [finishOnboarding] signs a login in whose onboarding is done.
     */
    internal fun follow(
        account: AccountState,
        preferences: ViewerPreferencesState,
        policy: ViewerPolicy,
        editable: ViewerPreferences? = null,
        finishOnboarding: (SessionLogin) -> Unit = {},
    ) {
        val signedIn = (account as? AccountState.SignedIn)?.login
        val next = signedIn ?: (account as? AccountState.ProfileMissing)?.login
        if (login != null && login != next) end()
        when (account) {
            is AccountState.SignedOut, AccountState.Starting, is AccountState.WaitingForWallet -> {
                interrupted = null
                if (_state.value.isContinued) _state.value = State(isContinued = false)
            }
            else -> Unit
        }
        if (next == null) return
        val isKnown = preferences is ViewerPreferencesState.Known && preferences.pubky == next.owner
        signIn = finishOnboarding
        if (login == null) {
            // Without a profile only the onboarding writes, and that needs no preferences.
            if (signedIn != null && !isKnown) return
            login = next
            val protections = Protections(rules, policy, repository.moderatedUsers)
            current = Feed(NexusReader(next.owner, repository), protections, pictures, next, composers, recentSearches, editable, notifications, savedFeeds)
            isSignedIn = signedIn != null
            onboard()
        }
        isSignedIn = signedIn != null
        val isOnboarding = _state.value.onboarding?.isFinishing == false
        if (isSignedIn && isKnown && !isOnboarding) publish()
    }

    /** Begins the login's onboarding when its account has no profile, and goes on with the one the process before was at. */
    private fun onboard() {
        val feed = current ?: return
        val saved = interrupted?.takeIf { it.pubky == feed.reader.viewer }
        interrupted = null
        if (isSignedIn && saved == null) return
        val onboarding = feed.composers?.onboarding(feed.arrival, saved, isSignedIn, ::onboarded) ?: return
        _state.value = _state.value.copy(feed = null, onboarding = onboarding, behind = feed)
    }

    private fun onboarded() {
        if (isSignedIn) publish() else login?.let(signIn)
    }

    private fun publish() {
        if (_state.value.feed != null) return
        _state.value.onboarding?.end()
        _state.value = _state.value.copy(feed = current, onboarding = null, behind = null)
    }

    /**
     * An activity comes back after its process was killed during an onboarding. That goes on for the same account while its saved session
     * does, whether or not that is restored yet.
     */
    internal fun resume(from: OnboardingSnapshot) {
        val now = _state.value
        if (from.process == process || !now.isContinued) return
        interrupted = from
        if (login == null || now.onboarding?.isFinishing == true) return
        // The account was faster than the screen.
        now.onboarding?.end()
        onboard()
    }

    /** What [resume] goes on from in the next process; null while no onboarding is under way. */
    internal fun interrupt(): OnboardingSnapshot? = _state.value.onboarding?.snapshot(process)

    /** The feed's login has ended, or nobody follows it any more. */
    internal fun end() {
        login = null
        _state.value.onboarding?.end()
        current?.let {
            it.reader.close()
            it.composers?.end()
            it.notifications?.end()
            it.savedFeeds?.end()
        }
        current = null
        repository.cache.endReads()
        _state.value = State(isContinued = false)
    }

    /**
     * Pictures first: when the process ends during the removal, the cache still names its owner, so that the next activation repeats
     * it. Removing them from the disk is best effort: files that cannot be deleted keep nobody from signing in, and as the cache then
     * changes owner, a removal that failed this way is not repeated.
     */
    override suspend fun activate(pubky: String) {
        if (!repository.cache.isOwnedBy(pubky)) stored?.removeAll()
        repository.activate(pubky)
        stored?.open()
    }

    override suspend fun removeAll() {
        try {
            stored?.removeAll()
        } finally {
            repository.cache.removeAll()
        }
    }
}
