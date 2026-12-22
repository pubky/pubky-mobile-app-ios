package app.pubky.preferences

import app.pubky.account.AccountData
import app.pubky.session.SessionHolder
import app.pubky.session.SessionLogin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.seconds

/** Whether the app may show the viewer other people's content, and how. Only [Known] says yes. */
sealed interface ViewerPreferencesState {
    /** No account, or its first read is still running and no complete copy was saved. */
    data object NotKnown : ViewerPreferencesState

    data class Known(
        /** Whose they are. */
        val pubky: String,
        val blursModerated: Boolean,
        val mutedAuthors: Set<String>,
        /** The last read got all of it. False: some or all of it is what an earlier read left, also while the first read runs. */
        val isFresh: Boolean,
        /** Whether "Leave Pubky?" is asked before a web link opens. */
        val confirmsLinks: Boolean = true,
    ) : ViewerPreferencesState

    /** They could not be read and nothing earlier stands in for them: withhold content and offer [ViewerPreferences.retry]. */
    data object Unavailable : ViewerPreferencesState
}

/**
 * Whom the signed-in viewer muted, whether they blur moderated content and whether links ask before they open: the reading half of iOS `PreferencesModel`. It
 * never writes to the homeserver, where iOS's sync also pushes the settings.
 *
 * This device's copy of both halves (settings, mutes) is known at once and replaced when the homeserver has answered, as iOS starts
 * from its store. One with a half missing waits for the answer, and then stands in for what could not be read. A failed read, or one without an answer within [READ_TIMEOUT], is never taken for "no mutes, blur on". An account that has neither file nor mutes does get that answer:
 * the homeserver said so.
 *
 * As [app.pubky.account.AccountEngine] it needs a [scope] that runs one thing at a time (the main thread), on which it is
 * also called. An answer counts only while its login is the current one, here and in [holder]. A refused grant ends the login
 * there; whoever follows the engine then calls [forget].
 */
class ViewerPreferences(
    private val scope: CoroutineScope,
    private val holder: SessionHolder,
    private val reader: ViewerPreferencesReader,
    private val store: ViewerPreferencesStore,
) : AccountData {
    private class Account(val login: SessionLogin) {
        var known = SavedPreferences()
        var hasReadCopy = false
        var reading: Job? = null

        /** The last request for each half, which outlives a [reading] that stopped waiting for it. */
        var settings: Deferred<Boolean>? = null
        var mutes: Deferred<Boolean>? = null
    }

    private val _state = MutableStateFlow<ViewerPreferencesState>(ViewerPreferencesState.NotKnown)
    val state: StateFlow<ViewerPreferencesState> = _state.asStateFlow()

    private var account: Account? = null

    /**
     * Reads them for [login], which is signed in: after a sign-in or restore, and again when the app returns to the front.
     * Does nothing while a read for the same login runs. What is known stays until the answer is in.
     */
    fun load(login: SessionLogin) {
        if (account?.login != login) {
            forget()
            account = Account(login)
        }
        val current = account ?: return
        // Not isActive, which a lazy job is only once started: the change of state below may call this again before that.
        if (current.reading?.isCompleted == false) return
        val reading = scope.launch(start = CoroutineStart.LAZY) { read(current) }
        current.reading = reading
        if (_state.value == ViewerPreferencesState.Unavailable) _state.value = ViewerPreferencesState.NotKnown
        reading.start()
    }

    /** [load] for the same login once more. */
    fun retry() {
        account?.let { load(it.login) }
    }

    override suspend fun activate(pubky: String) {
        forget()
        store.removeOthers(pubky)
    }

    override suspend fun removeAll() {
        forget()
        store.removeAll()
    }

    /** The login has ended, or another begins: nothing is known in memory any more. The saved copies stay. */
    fun forget() {
        account?.run {
            reading?.cancel()
            settings?.cancel()
            mutes?.cancel()
        }
        account = null
        _state.value = ViewerPreferencesState.NotKnown
    }

    private suspend fun read(of: Account) {
        val pubky = of.login.owner
        if (!of.hasReadCopy) {
            val copy = store.read(pubky)
            if (!isCurrent(of)) return
            copy?.let { of.known = it }
            of.hasReadCopy = true
            // Shown at once, as iOS starts from its store, and replaced by what the homeserver says.
            stateOf(of, isFresh = false)?.let { _state.value = it }
            // Whoever saw that may have ended the login.
            if (!isCurrent(of)) return
        }

        val settings = of.settings.takeUnless { it?.isCompleted == true }
            ?: ask(of, { reader.settings(of.login) }) { copy(settings = newer(this.settings, it)) }.also { of.settings = it }
        val mutes = of.mutes.takeUnless { it?.isCompleted == true }
            ?: ask(of, { reader.mutes(of.login) }) { copy(mutes = it) }.also { of.mutes = it }
        // Awaited, not cancelled: a public read holds up its cancellation until its request has ended.
        withTimeoutOrNull(READ_TIMEOUT) { awaitAll(settings, mutes) }
        if (!isCurrent(of)) return

        val answered = listOf(settings, mutes).map { it.isCompleted && it.await() }
        // Over before the state says so, for a retry that comes from inside that change.
        of.reading = null
        publish(of, hasNews = answered.any { it }, isFresh = answered.all { it })
    }

    /**
     * Asks for one half, and has [take] put the answer into what is known. True when there was one. It ends when the request
     * does, which may be long after [read] stopped waiting: a retry then waits for the same request, so there is never a second
     * one, and an answer nobody waits for is shown as it comes.
     */
    private fun <T> ask(of: Account, request: suspend () -> T, take: SavedPreferences.(T) -> SavedPreferences): Deferred<Boolean> =
        scope.async {
            val answer = attempt(request) ?: return@async false
            if (!isCurrent(of)) return@async false
            of.known = of.known.take(answer.value)
            if (of.reading == null) publish(of, hasNews = true, isFresh = false)
            true
        }

    private fun publish(of: Account, hasNews: Boolean, isFresh: Boolean) {
        val pubky = of.login.owner
        // Before the state, whose observers may end the login: the write is then already ahead of the removal.
        val known = of.known
        if (hasNews) scope.launch(start = CoroutineStart.UNDISPATCHED) { store.write(pubky, known) }
        _state.value = stateOf(of, isFresh) ?: ViewerPreferencesState.Unavailable
    }

    /** Null while a half has never been read. */
    private fun stateOf(of: Account, isFresh: Boolean): ViewerPreferencesState.Known? {
        val settings = of.known.settings ?: return null
        val mutes = of.known.mutes ?: return null
        return ViewerPreferencesState.Known(of.login.owner, settings.blursModerated, mutes, isFresh, settings.confirmsLinks)
    }

    /**
     * iOS keeps its own settings unless the homeserver's are newer, and pushes them. Nothing changes them on Android, so the
     * saved ones win only when they are strictly newer; at the same stamp the homeserver's are the ones to believe.
     */
    private fun newer(saved: ViewerSettings?, remote: ViewerSettings?): ViewerSettings = when {
        remote == null -> saved ?: ViewerSettings()
        saved != null && saved.isNewerThan(remote) -> saved
        else -> remote
    }

    private fun isCurrent(of: Account): Boolean = account === of && holder.isCurrent(of.login)

    private class Answer<T>(val value: T)

    /** Null when [read] failed, however it did: what is known already stands in for it. */
    private suspend fun <T> attempt(read: suspend () -> T): Answer<T>? = try {
        Answer(read())
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        null
    }

    companion object {
        /** How long a read waits for the homeserver, as [app.pubky.account.AccountEngine.PROFILE_CHECK_TIMEOUT]. */
        val READ_TIMEOUT = 12.seconds
    }
}
