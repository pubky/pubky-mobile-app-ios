package app.pubky.preferences

import app.pubky.account.AccountData
import app.pubky.compose.WriteException
import app.pubky.session.SessionHolder
import app.pubky.session.SessionLogin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.milliseconds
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
        /** The notifications the viewer switched off. */
        val notificationsOff: Set<ViewerSetting> = emptySet(),
    ) : ViewerPreferencesState {
        operator fun get(setting: ViewerSetting): Boolean = when (setting) {
            ViewerSetting.BLURS_MODERATED -> blursModerated
            ViewerSetting.CONFIRMS_LINKS -> confirmsLinks
            else -> setting !in notificationsOff
        }

        /** Whom the viewer muted is for no log. */
        override fun toString(): String = "Known(<redacted>, isFresh=$isFresh)"
    }

    /** They could not be read and nothing earlier stands in for them: withhold content and offer [ViewerPreferences.retry]. */
    data object Unavailable : ViewerPreferencesState
}

/** Why what the viewer changed is not on their homeserver. [isUndone]: it was taken back here too; false: it is kept here and sent later. */
class PreferencesFailure(val error: WriteException, val isUndone: Boolean)

/**
 * Whom the signed-in viewer muted and what they set, read from their homeserver and written to it: iOS `PreferencesModel`.
 *
 * This device's copy of both halves (settings, mutes) is known at once and replaced when the homeserver has answered, as iOS starts
 * from its store. One with a half missing waits for the answer, and then stands in for what could not be read. A failed read, or one without an answer within [READ_TIMEOUT], is never taken for "no mutes, blur on". An account that has neither file nor mutes does get that answer:
 * the homeserver said so.
 *
 * A change shows at once. **Settings** are one file, always written whole and always straight after it was read, on top of what was read:
 * a read that failed is followed by no write. One write at a time; what the viewer changes meanwhile goes with the next one. **Mutes** are a file each.
 *
 * As [app.pubky.account.AccountEngine] it needs a [scope] that runs one thing at a time (the main thread), on which it is
 * also called. An answer counts only while its login is the current one, here and in [holder]. A refused grant ends the login
 * there; whoever follows the engine then calls [forget].
 */
class ViewerPreferences(
    private val scope: CoroutineScope,
    private val holder: SessionHolder,
    private val reader: ViewerPreferencesReader,
    private val writer: ViewerPreferencesWriter,
    private val store: ViewerPreferencesStore,
    /** Epoch milliseconds. */
    private val now: () -> Long = System::currentTimeMillis,
) : AccountData {
    private inner class Account(val login: SessionLogin) {
        /** Everything done for this login, which ends with it. */
        val work = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
        var known = SavedPreferences()
        var isFresh = false
        var hasReadCopy = false
        var reading: Job? = null

        /** The last request for each half, which outlives a [reading] that stopped waiting for it. */
        var settings: Deferred<Boolean>? = null
        var mutes: Deferred<Boolean>? = null

        /** Held while the settings file is written, and by a change also while it is read first. */
        val saving = Mutex()

        /** A change that still waits for the next one. */
        var debounce: Job? = null

        /** Whether the settings may be newer than what [settings] is about to answer. */
        var changedSinceRead = false

        /** Whose mute is being written. */
        val muting = mutableSetOf<String>()

        /** Whom the viewer muted or unmuted since the listing was asked for, or was then about to: it may not know of that. */
        val changedSinceListing = mutableSetOf<String>()
    }

    private val _state = MutableStateFlow<ViewerPreferencesState>(ViewerPreferencesState.NotKnown)
    val state: StateFlow<ViewerPreferencesState> = _state.asStateFlow()

    private val _failure = MutableStateFlow<PreferencesFailure?>(null)

    /** Why the last change was not taken, until the next one or [dismissFailure]. */
    val failure: StateFlow<PreferencesFailure?> = _failure.asStateFlow()

    private var account: Account? = null

    /**
     * Reads them for [login], which is signed in: after a sign-in or restore, and again when the app returns to the front. Settings
     * the homeserver does not have yet are then sent.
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
        val reading = current.work.launch(start = CoroutineStart.LAZY) { read(current) }
        current.reading = reading
        if (_state.value == ViewerPreferencesState.Unavailable) _state.value = ViewerPreferencesState.NotKnown
        reading.start()
    }

    /** [load] for the same login once more. */
    fun retry() {
        account?.let { load(it.login) }
    }

    /** Switches [setting] and sends it [SAVE_DELAY] after the last such change. Nothing while the settings are not [Known]. */
    fun set(setting: ViewerSetting, isOn: Boolean) {
        val of = changeable() ?: return
        val settings = of.known.settings ?: return
        if (settings[setting] == isOn) return
        _failure.value = null
        // Newer than what it changes, whatever this device's clock says.
        val changed = settings.with(setting, isOn).copy(updatedAt = maxOf(now(), settings.updatedAt + 1))
        of.known = of.known.copy(settings = changed, unsent = of.known.unsent + (setting to isOn))
        of.changedSinceRead = true
        of.debounce?.cancel()
        of.debounce = of.work.launch {
            delay(SAVE_DELAY)
            // From here on the next change waits for this one instead of ending it.
            of.debounce = null
            of.saving.withLock { saveChanges(of) }
        }
        publish(of)
    }

    /** Mutes [pubky], or no longer. Nobody mutes themselves. Nothing while the mutes are not [Known]. */
    fun setMuted(pubky: String, isMuted: Boolean) = setMuted(setOf(pubky), isMuted)

    fun unmuteAll() = setMuted(account?.known?.mutes.orEmpty(), isMuted = false)

    fun dismissFailure() {
        _failure.value = null
    }

    override suspend fun activate(pubky: String) {
        forget()
        store.removeOthers(pubky)
    }

    override suspend fun removeAll() {
        forget()
        store.removeAll()
    }

    /**
     * Runs [block] while the settings file of [login] is not written: a write under way ends first, and what is to be sent meanwhile, which can be all
     * of it when the file is found gone, waits.
     */
    suspend fun withoutSettingsWrites(login: SessionLogin, block: suspend () -> Unit) {
        val of = account?.takeIf { it.login == login }
        if (of == null) block() else of.saving.withLock { block() }
    }

    /** The login has ended, or another begins: nothing is known in memory any more, and nothing more is sent. The saved copies stay. */
    fun forget() {
        account?.work?.cancel()
        account = null
        _failure.value = null
        _state.value = ViewerPreferencesState.NotKnown
    }

    // Reading

    private suspend fun read(of: Account) {
        if (!of.hasReadCopy) {
            val copy = store.read(of.login.owner)
            if (!isCurrent(of)) return
            copy?.let { of.known = it }
            of.hasReadCopy = true
            // Shown at once, as iOS starts from its store, and replaced by what the homeserver says.
            stateOf(of)?.let { _state.value = it }
            // Whoever saw that may have ended the login.
            if (!isCurrent(of)) return
        }

        val settings = of.settings.takeUnless { it?.isCompleted == true } ?: askForSettings(of).also { of.settings = it }
        val mutes = of.mutes.takeUnless { it?.isCompleted == true } ?: askForMutes(of).also { of.mutes = it }
        // Awaited, not cancelled: a public read holds up its cancellation until its request has ended.
        withTimeoutOrNull(READ_TIMEOUT) { awaitAll(settings, mutes) }
        if (!isCurrent(of)) return

        val answered = listOf(settings, mutes).map { it.isCompleted && it.await() }
        // Over before the state says so, for a retry that comes from inside that change.
        of.reading = null
        of.isFresh = answered.all { it }
        publish(of, isNews = answered.any { it })
    }

    private fun askForSettings(of: Account): Deferred<Boolean> {
        of.changedSinceRead = of.debounce != null || of.saving.isLocked
        return ask(of, { reader.settings(of.login) }) { remote ->
            // Otherwise whoever sends the change reads the file again, and knows better.
            if (!of.changedSinceRead) {
                take(of, remote, isChange = false)?.let { file -> of.work.launch { of.saving.withLock { save(of, file) } } }
            }
        }
    }

    private fun askForMutes(of: Account): Deferred<Boolean> {
        of.changedSinceListing.clear()
        of.changedSinceListing += of.muting
        return ask(of, { reader.mutes(of.login) }) { listed ->
            val chosen = of.known.mutes.orEmpty().filter { it in of.changedSinceListing }
            of.known = of.known.copy(mutes = listed - of.changedSinceListing + chosen)
        }
    }

    /**
     * Asks for one half, and has [take] put the answer into what is known. True when there was one. It ends when the request
     * does, which may be long after [read] stopped waiting: a retry then waits for the same request, so there is never a second
     * one, and an answer nobody waits for is shown as it comes.
     */
    private fun <T> ask(of: Account, request: suspend () -> T, take: (T) -> Unit): Deferred<Boolean> = of.work.async {
        val answer = attempt(request) ?: return@async false
        if (!isCurrent(of)) return@async false
        take(answer.value)
        if (of.reading == null) {
            of.isFresh = false
            publish(of)
        }
        true
    }

    private class Answer<T>(val value: T)

    /** Null when [read] failed, however it did: what is known already stands in for it. */
    private suspend fun <T> attempt(read: suspend () -> T): Answer<T>? = try {
        Answer(read())
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        null
    }

    // Writing the settings

    /** A [file] to store, the [changes] of the viewer's in it, and what the homeserver has when it refuses it: null for no file. */
    private class SettingsFile(val file: ViewerSettings, val changes: Map<ViewerSetting, Boolean>, val otherwise: ViewerSettings?)

    /**
     * Puts what the homeserver has, [remote] or no file at all, into what is known, and returns what it should have instead, if
     * anything. [isChange]: for the viewer's change of just now, which counts whatever the stamps say.
     *
     * The newer file wins, as on iOS and web, with these differences. At the same stamp the homeserver's does, where iOS sends its own: two devices
     * can reach one stamp by themselves, and what was changed here and not sent goes on top of the homeserver's file then too. Settings that are not
     * [SavedPreferences.isWhole] never win, as some of them are nobody's choice. And a change goes on top of what the homeserver has, where iOS replaces all of it with
     * this device's: a switch changed elsewhere in the meantime stays.
     *
     * A file that is not [ViewerSettings.isWritable] is never replaced. By the same rules, what can be read of it is shown, with this device's for the
     * rest and the changes on top, which stay unsent. That mixture is nobody's file, so it is not whole.
     */
    private fun take(of: Account, remote: ViewerSettings?, isChange: Boolean): SettingsFile? {
        val isWhole = of.known.settings != null && of.known.isWhole
        val ours = of.known.settings ?: ViewerSettings()
        val changes = of.known.unsent
        if (remote?.isWritable == false) {
            if (changes.isEmpty() && isWhole && ours.isNewerThan(remote)) return null
            val shown = remote.readableOver(ours).with(changes)
            val stamped = shown.copy(updatedAt = maxOf(ours.updatedAt, remote.updatedAt), version = maxOf(ours.version, remote.version))
            of.known = of.known.copy(settings = if (changes.isEmpty()) shown else stamped, isWhole = false)
            return null
        }
        val file = when {
            remote == null -> if (ours.updatedAt == 0L) ours.copy(updatedAt = now()) else ours
            changes.isEmpty() -> if (isWhole && ours.isNewerThan(remote)) ours.carrying(remote) else null
            !isChange && remote.isNewerThan(ours) -> null
            // Already there: only the answer was lost.
            remote.with(changes) == remote && !ours.isNewerThan(remote) -> null
            else -> remote.with(changes).copy(
                updatedAt = maxOf(ours.updatedAt, remote.updatedAt + 1),
                version = maxOf(ours.version, remote.version),
            )
        }
        of.known = of.known.copy(settings = file ?: remote, unsent = if (file == null) emptyMap() else changes, isWhole = isWhole || remote != null)
        return file?.let { SettingsFile(it, changes, otherwise = remote) }
    }

    /** Reads the file and stores it with the viewer's changes, or, when it cannot be read or understood, leaves both as they are. */
    private suspend fun saveChanges(of: Account) {
        if (of.known.unsent.isEmpty()) return
        val remote = withTimeoutOrNull(READ_TIMEOUT) { of.work.async { attempt { reader.settings(of.login) } }.await() }
        if (!isCurrent(of)) return
        if (remote == null) {
            _failure.value = PreferencesFailure(WriteException.TryAgain(), isUndone = false)
            return
        }
        val file = take(of, remote.value, isChange = true)
        publish(of)
        if (!isCurrent(of)) return
        if (remote.value?.isWritable == false) _failure.value = PreferencesFailure(WriteException.TryAgain(), isUndone = false)
        if (file != null) save(of, file)
    }

    private suspend fun save(of: Account, sent: SettingsFile) {
        val error = try {
            writer.saveSettings(of.login, sent.file)
            null
        } catch (error: WriteException) {
            error
        }
        if (!isCurrent(of)) return
        if (error == null || error.isDefiniteRefusal && sent.changes.isNotEmpty()) {
            // What the viewer changed since goes with the next write.
            val later = of.known.unsent.filter { (setting, isOn) -> sent.changes[setting] != isOn }
            val settings = of.known.settings.takeIf { error == null } ?: (sent.otherwise ?: ViewerSettings()).with(later)
            val stamp = if (later.isEmpty()) settings.updatedAt else maxOf(settings.updatedAt, of.known.settings?.updatedAt ?: 0)
            of.known = of.known.copy(settings = settings.copy(updatedAt = stamp), unsent = later, isWhole = error == null || sent.otherwise != null)
        }
        // Not for a file nobody changed: the next read sends it again.
        if (error != null && sent.changes.isNotEmpty()) _failure.value = PreferencesFailure(error, isUndone = error.isDefiniteRefusal)
        // The first read may still be out: until the mutes are known too, there is nothing to show.
        if (stateOf(of) == null) persist(of) else publish(of)
    }

    // Writing the mutes

    private fun setMuted(pubkys: Set<String>, isMuted: Boolean) {
        val of = changeable() ?: return
        val mutes = of.known.mutes ?: return
        val changed = pubkys.filter { it != of.login.owner && (it in mutes) != isMuted }.toSet()
        if (changed.isEmpty()) return
        _failure.value = null
        of.known = of.known.copy(mutes = if (isMuted) mutes + changed else mutes - changed)
        of.changedSinceListing += changed
        for (pubky in changed) if (of.muting.add(pubky)) of.work.launch { saveMute(of, pubky, was = !isMuted) }
        publish(of)
    }

    /** Writes until the homeserver has what the viewer chose last, or fails to take it. [was] is what it had. */
    private suspend fun saveMute(of: Account, pubky: String, was: Boolean) {
        fun chosen() = pubky in of.known.mutes.orEmpty()
        var stored = was
        var isCertain = true
        while (chosen() != stored || !isCertain) {
            val sent = chosen()
            val error = try {
                if (sent) writer.mute(of.login, pubky) else writer.unmute(of.login, pubky)
                null
            } catch (error: WriteException) {
                error
            }
            if (!isCurrent(of)) return
            if (error == null) {
                stored = sent
                isCertain = true
                continue
            }
            if (!error.isDefiniteRefusal) isCertain = false
            // The viewer has changed their mind since: that is what counts, and it may still have to be written.
            if (chosen() != sent) continue
            val mutes = of.known.mutes.orEmpty()
            of.known = of.known.copy(mutes = if (stored) mutes + pubky else mutes - pubky)
            of.muting -= pubky
            _failure.value = PreferencesFailure(error, isUndone = true)
            publish(of)
            return
        }
        of.muting -= pubky
    }

    // Both

    /** The account whose preferences are shown, and so can be changed. */
    private fun changeable(): Account? = account?.takeIf { isCurrent(it) && _state.value is ViewerPreferencesState.Known }

    private fun publish(of: Account, isNews: Boolean = true) {
        // Before the state, whose observers may end the login: the write is then already ahead of the removal.
        if (isNews) persist(of)
        _state.value = stateOf(of) ?: ViewerPreferencesState.Unavailable
    }

    private fun persist(of: Account) {
        val known = of.known
        scope.launch(start = CoroutineStart.UNDISPATCHED) { store.write(of.login.owner, known) }
    }

    /** Null while a half has never been read. */
    private fun stateOf(of: Account): ViewerPreferencesState.Known? {
        val settings = of.known.settings ?: return null
        val mutes = of.known.mutes ?: return null
        return ViewerPreferencesState.Known(
            of.login.owner, settings.blursModerated, mutes, of.isFresh, settings.confirmsLinks, settings.notificationsOff,
        )
    }

    private fun isCurrent(of: Account): Boolean = account === of && holder.isCurrent(of.login)

    companion object {
        /** How long a read waits for the homeserver, as [app.pubky.account.AccountEngine.PROFILE_CHECK_TIMEOUT]. */
        val READ_TIMEOUT = 12.seconds

        /** How long a switch waits for the next one before the file is written (iOS `pushDebounce`). */
        val SAVE_DELAY = 600.milliseconds
    }
}
