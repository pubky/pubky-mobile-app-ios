package app.pubky.account

import app.pubky.Feed
import app.pubky.compose.Composers
import app.pubky.moderation.ModerationRules
import app.pubky.moderation.Protections
import app.pubky.moderation.ViewerPolicy
import app.pubky.nexus.NexusReader
import app.pubky.nexus.NexusRepository
import app.pubky.notifications.Notifications
import app.pubky.pictures.PictureStore
import app.pubky.pictures.Pictures
import app.pubky.preferences.ViewerPreferences
import app.pubky.preferences.ViewerPreferencesState
import app.pubky.search.RecentSearchStore
import app.pubky.session.SessionLogin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The signed-in account's feed over the one [repository] (and the one cache and [pictures]) of the process.
 *
 * A [Feed] belongs to one login. It is there once that login's preferences are known, and gone as soon as the login has ended,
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
) : AccountData {
    /**
     * [feed] is null while no account may be shown. [isContinued] as long as every login so far was one this process found saved: its
     * screens go on where the process before left them. After a sign-in or a login's end they start anew.
     */
    data class State(val feed: Feed? = null, val isContinued: Boolean = true)

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    /** Whose [State.feed] is. */
    private var login: SessionLogin? = null

    /** The account's state, or what is known of its preferences, is another. [policy] answers for the account signed in, which changes [editable]. */
    internal fun follow(account: AccountState, preferences: ViewerPreferencesState, policy: ViewerPolicy, editable: ViewerPreferences? = null) {
        val signedIn = (account as? AccountState.SignedIn)?.login
        if (login != null && login != signedIn) end()
        when (account) {
            is AccountState.SignedOut, AccountState.Starting, is AccountState.WaitingForWallet ->
                if (_state.value.isContinued) _state.value = State(isContinued = false)
            else -> Unit
        }
        if (signedIn == null || login != null) return
        if (preferences !is ViewerPreferencesState.Known || preferences.pubky != signedIn.owner) return
        login = signedIn
        val protections = Protections(rules, policy, repository.moderatedUsers)
        val feed = Feed(NexusReader(signedIn.owner, repository), protections, pictures, signedIn, composers, recentSearches, editable, notifications)
        _state.value = _state.value.copy(feed = feed)
    }

    /** The feed's login has ended, or nobody follows it any more. */
    internal fun end() {
        login = null
        _state.value.feed?.let {
            it.reader.close()
            it.composers?.end()
            it.notifications?.end()
        }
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
