package app.pubky.preferences

import app.pubky.account.AccountData
import app.pubky.session.SessionHolder
import app.pubky.session.SessionLogin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Whether the app may show the viewer other people's content, and how. Only [Known] says yes. */
sealed interface ViewerPreferencesState {
    /** No account, or its first read is still running. */
    data object NotKnown : ViewerPreferencesState

    data class Known(
        /** Whose they are. */
        val pubky: String,
        val blursModerated: Boolean,
        val mutedAuthors: Set<String>,
        /** The last read got all of it. False: some or all of it is what an earlier read left. */
        val isFresh: Boolean,
    ) : ViewerPreferencesState

    /** They could not be read and nothing earlier stands in for them: withhold content and offer [ViewerPreferences.retry]. */
    data object Unavailable : ViewerPreferencesState
}

/**
 * Whom the signed-in viewer muted and whether they blur moderated content: the reading half of iOS `PreferencesModel`. It
 * never writes to the homeserver, where iOS's sync also pushes the settings.
 *
 * The homeserver is asked first. This device's copy stands in for whatever could not be read, per half (settings, mutes),
 * and a failed read is never taken for "no mutes, blur on". An account that has neither file nor mutes does get that answer:
 * the homeserver said so.
 *
 * As [app.pubky.account.AccountEngine] it needs a [scope] that runs one thing at a time (the main thread), on which it is
 * also called. An answer counts only while its login is the current one, here and in [holder]. A refused grant ends the login
 * there, and nothing here reacts to it.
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

    private fun forget() {
        account?.reading?.cancel()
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
        }

        val (settings, mutes) = coroutineScope {
            val settings = async { attempt { reader.settings(of.login) } }
            val mutes = async { attempt { reader.mutes(of.login) } }
            settings.await() to mutes.await()
        }
        if (!isCurrent(of)) return

        of.known = SavedPreferences(
            settings = if (settings == null) of.known.settings else newer(of.known.settings, settings.value),
            mutes = if (mutes == null) of.known.mutes else mutes.value,
        )
        // Before the state, whose observers may end the login: the write is then already ahead of the removal.
        val known = of.known
        if (settings != null || mutes != null) scope.launch(start = CoroutineStart.UNDISPATCHED) { store.write(pubky, known) }
        // Over before the state says so, for a retry that comes from inside that change.
        of.reading = null
        _state.value = if (known.settings != null && known.mutes != null) {
            ViewerPreferencesState.Known(
                pubky = pubky,
                blursModerated = known.settings.blursModerated,
                mutedAuthors = known.mutes,
                isFresh = settings != null && mutes != null,
            )
        } else {
            ViewerPreferencesState.Unavailable
        }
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
}
