package app.pubky.preferences

import app.pubky.account.MainLikeDispatcher
import app.pubky.compose.FakeSocialObjects
import app.pubky.preferences.ViewerPreferencesState.Known
import app.pubky.preferences.ViewerPreferencesState.NotKnown
import app.pubky.preferences.ViewerPreferencesState.Unavailable
import app.pubky.rustadapter.GrantException
import app.pubky.rustadapter.PublicReadException
import app.pubky.session.FakeSession
import app.pubky.session.PUBKY
import app.pubky.session.SessionHolder
import app.pubky.session.SessionLogin
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.time.Duration.Companion.milliseconds

private const val OTHER = "synthetic-other"

/** A made-up pubky that starts with [name]. */
internal fun key(name: String) = name.padEnd(52, 'y')

@OptIn(ExperimentalCoroutinesApi::class)
class ViewerPreferencesTest {
    @get:Rule
    val disk = TemporaryFolder()
    private val directory get() = disk.root.resolve("viewer-preferences")

    /** One run of the app over the same disk. */
    private inner class Process(
        test: TestScope,
        dispatcher: CoroutineDispatcher = StandardTestDispatcher(test.testScheduler),
    ) {
        val scope = CoroutineScope(Job() + dispatcher)
        val holder = SessionHolder()
        val store = ViewerPreferencesStore(directory, StandardTestDispatcher(test.testScheduler))
        var legacy: suspend () -> String = { throw PublicReadException.NotFound() }
        val preferences = ViewerPreferences(scope, holder, ViewerPreferencesReader(holder) { legacy() }, ViewerPreferencesWriter(holder, FakeSocialObjects()), store)
        val state get() = preferences.state.value
    }

    private fun onProcess(body: suspend TestScope.(Process) -> Unit) = runTest {
        val process = Process(this)
        try {
            body(process)
        } finally {
            process.scope.cancel()
        }
    }

    private fun session(
        pubky: String = PUBKY,
        mutes: List<String> = listOf("someone"),
        blurs: Boolean = false,
        updatedAt: Long = 1,
    ) = FakeSession(pubky).apply {
        text = { document(blurs, updatedAt) }
        listing = { directory -> mutes.map { "$directory${key(it)}.json" } }
    }

    private fun document(blurs: Boolean, updatedAt: Long) =
        """{"privacy":{"blurCensored":$blurs},"updatedAt":$updatedAt,"version":1}"""

    private fun FakeSession.goOffline() {
        text = { throw GrantException.Network() }
        listing = { throw GrantException.Network() }
    }

    private fun known(
        vararg mutes: String = arrayOf("someone"),
        blurs: Boolean = false,
        fresh: Boolean = true,
        pubky: String = PUBKY,
    ) = Known(pubky, blurs, mutes.mapTo(mutableSetOf(), ::key), fresh)

    private fun TestScope.signIn(process: Process, session: FakeSession): SessionLogin {
        val login = process.holder.install(session)
        process.preferences.load(login)
        runCurrent()
        return login
    }

    @Test
    fun theyAreNotKnownUntilBothAnswersAreIn() = onProcess { process ->
        val gate = CompletableDeferred<Unit>()
        val session = session()
        val listing = session.listing
        session.listing = {
            gate.await()
            listing(it)
        }
        assertEquals(NotKnown, process.state)
        signIn(process, session)
        assertEquals(NotKnown, process.state)
        gate.complete(Unit)
        runCurrent()
        assertEquals(known(), process.state)
        assertEquals(SavedPreferences(ViewerSettings(false, 1, 1), setOf(key("someone"))), process.store.read(PUBKY))
    }

    @Test
    fun anAccountWithNothingStoredBlursAndMutesNobody() = onProcess { process ->
        signIn(process, FakeSession())
        assertEquals(known(*emptyArray(), blurs = true), process.state)
    }

    @Test
    fun aFailedReadWithNoCopyIsUnavailableUntilARetrySucceeds() = onProcess { process ->
        val session = session().apply { goOffline() }
        signIn(process, session)
        assertEquals(Unavailable, process.state)

        val gate = CompletableDeferred<Unit>()
        session.text = { gate.await().let { document(blurs = false, updatedAt = 1) } }
        session.listing = { listOf("${it}${key("someone")}.json") }
        process.preferences.retry()
        process.preferences.retry()
        runCurrent()
        assertEquals("trying again", NotKnown, process.state)
        assertEquals("one read at a time", 4, session.reads.size)
        gate.complete(Unit)
        runCurrent()
        assertEquals(known(), process.state)
    }

    @Test
    fun anyHalfThatFailsWithNoCopyIsUnavailable() = onProcess { process ->
        val failures: List<FakeSession.() -> Unit> = listOf(
            { listing = { throw GrantException.Server(500) } },
            { text = { throw GrantException.Unauthorized() } },
            { text = { "not a settings document" } },
        )
        for (fail in failures) {
            process.preferences.removeAll()
            signIn(process, session().apply(fail))
            assertEquals(Unavailable, process.state)
        }
        process.preferences.removeAll()
        process.legacy = { throw PublicReadException.Unreachable() }
        signIn(process, session().apply { text = { null } })
        assertEquals("the 0.x file could not be read", Unavailable, process.state)
    }

    @Test
    fun halvesReadAtDifferentTimesAddUp() = onProcess { process ->
        val session = session().apply { listing = { throw GrantException.Network() } }
        signIn(process, session)
        assertEquals(Unavailable, process.state)
        assertEquals(SavedPreferences(settings = ViewerSettings(false, 1, 1)), process.store.read(PUBKY))

        session.goOffline()
        session.listing = { listOf("${it}${key("someone")}.json") }
        process.preferences.retry()
        runCurrent()
        assertEquals(known(fresh = false), process.state)
    }

    @Test
    fun afterARestartTheCopyStandsInForWhatCannotBeRead() = runTest {
        val first = Process(this)
        signIn(first, session())
        first.scope.cancel()

        val second = Process(this)
        val session = session().apply { goOffline() }
        signIn(second, session)
        assertEquals(known(fresh = false), second.state)

        // Reconnected, and muted somebody else on another device meanwhile.
        session.text = { document(blurs = true, updatedAt = 2) }
        session.listing = { listOf("${it}${key("another")}.json") }
        second.preferences.retry()
        runCurrent()
        assertEquals(known("another", blurs = true), second.state)
        second.scope.cancel()
    }

    @Test
    fun aRetryFromInsideTheChangeOfStateStartsNoSecondRead() = runTest {
        val process = Process(this, MainLikeDispatcher(StandardTestDispatcher(testScheduler)))
        val session = session().apply { goOffline() }
        signIn(process, session)
        assertEquals(Unavailable, process.state)

        var retried = 0
        process.scope.launch {
            process.preferences.state.collect {
                if (it == NotKnown) {
                    retried += 1
                    process.preferences.retry()
                }
            }
        }
        runCurrent()
        session.reads.clear()
        process.scope.launch { process.preferences.retry() }
        runCurrent()
        assertEquals("the observer ran", 1, retried)
        assertEquals("settings and mutes once each", 2, session.reads.size)
        process.scope.cancel()
    }

    @Test
    fun malformedSettingsLeaveTheSavedOnes() = onProcess { process ->
        val session = session(blurs = true)
        signIn(process, session)
        session.text = { """{"privacy":{"blurCensored":false},"updatedAt":9,"version":1,"other":{"a":[garbage]}}""" }
        process.preferences.retry()
        runCurrent()
        assertEquals(known(blurs = true, fresh = false), process.state)
        assertEquals(ViewerSettings(true, 1, 1), process.store.read(PUBKY)?.settings)
    }

    @Test
    fun entriesThatAreNoPubkyDoNotWithholdTheMutes() = onProcess { process ->
        val session = session()
        session.listing = { listOf("$it.json", "${it}short.json", "${it}notes.txt", "$it${key("someone")}.json") }
        signIn(process, session)
        assertEquals(known(), process.state)
    }

    @Test
    fun aCompleteCopyIsKnownAtOnceAndReplacedByTheAnswer() = onProcess { process ->
        process.store.write(PUBKY, SavedPreferences(ViewerSettings(), setOf(key("saved"))))
        val gate = CompletableDeferred<Unit>()
        val session = session()
        val listing = session.listing
        session.listing = { gate.await().let { _ -> listing(it) } }
        signIn(process, session)
        assertEquals(known("saved", blurs = true, fresh = false), process.state)
        gate.complete(Unit)
        runCurrent()
        assertEquals(known(), process.state)
        assertEquals(SavedPreferences(ViewerSettings(false, 1, 1), setOf(key("someone"))), process.store.read(PUBKY))
    }

    @Test
    fun aCopyWithoutOneHalfIsNotShownWhileTheHomeserverIsAsked() = onProcess { process ->
        for (copy in listOf(SavedPreferences(settings = ViewerSettings()), SavedPreferences(mutes = emptySet()))) {
            process.preferences.removeAll()
            process.store.write(PUBKY, copy)
            signIn(process, session().apply { listing = { awaitCancellation() } })
            assertEquals(NotKnown, process.state)
        }
    }

    @Test
    fun aRefreshThatFailsKeepsWhatIsKnown() = onProcess { process ->
        val session = session()
        val login = signIn(process, session)
        session.goOffline()
        process.preferences.load(login)
        assertEquals("while it runs", known(), process.state)
        runCurrent()
        assertEquals(known(fresh = false), process.state)
    }

    @Test
    fun onlyStrictlyNewerSavedSettingsOutliveTheHomeservers() = onProcess { process ->
        process.store.write(PUBKY, SavedPreferences(ViewerSettings(blursModerated = false, updatedAt = 5), emptySet()))
        val session = session(blurs = true, updatedAt = 4)
        signIn(process, session)
        assertEquals("older", known(), process.state)

        session.text = { null }
        process.preferences.retry()
        runCurrent()
        assertEquals("gone", known(), process.state)

        session.text = { document(blurs = true, updatedAt = 5) }
        process.preferences.retry()
        runCurrent()
        assertEquals("the same stamp", known(blurs = true), process.state)
    }

    @Test
    fun aLateAnswerOfAnotherAccountIsDropped() = onProcess { process ->
        val gate = CompletableDeferred<Unit>()
        // It answers although its login has ended, as a call already on its way does.
        signIn(process, session(mutes = listOf("theirs")).apply { listing = { gate.await().let { _ -> listOf("${it}${key("theirs")}.json") } } })

        val login = process.holder.install(session(OTHER, mutes = listOf("mine")))
        gate.complete(Unit)
        runCurrent()
        assertEquals("before the switch reaches this", NotKnown, process.state)
        assertEquals(null, process.store.read(PUBKY))

        process.preferences.activate(OTHER)
        process.preferences.load(login)
        runCurrent()
        assertEquals(known("mine", pubky = OTHER), process.state)
        assertEquals(listOf("$OTHER.json"), directory.list()?.toList())
    }

    @Test
    fun aLateAnswerOfAnEarlierLoginToTheSameAccountIsDropped() = onProcess { process ->
        val gate = CompletableDeferred<Unit>()
        signIn(process, session().apply { listing = { gate.await().let { _ -> listOf("${it}${key("stale")}.json") } } })
        signIn(process, session(mutes = listOf("current")))
        assertEquals(known("current"), process.state)
        gate.complete(Unit)
        runCurrent()
        assertEquals(known("current"), process.state)
        assertEquals(setOf(key("current")), process.store.read(PUBKY)?.mutes)
    }

    @Test
    fun aLegacyAnswerThatComesAfterTheLoginEndedIsDropped() = onProcess { process ->
        val gate = CompletableDeferred<Unit>()
        process.legacy = { gate.await().let { document(blurs = false, updatedAt = 1) } }
        signIn(process, session().apply { text = { null } })
        process.holder.drop()
        gate.complete(Unit)
        runCurrent()
        assertEquals(NotKnown, process.state)
        assertEquals(null, process.store.read(PUBKY))
    }

    @Test
    fun aRefusedGrantEndsTheLoginOnceAndKeepsTheCopy() = onProcess { process ->
        val rejected = mutableListOf<SessionLogin>()
        process.holder.onRejected = { rejected += it }
        val session = session()
        val login = signIn(process, session)
        session.text = { throw GrantException.AuthRejected() }
        session.listing = { throw GrantException.AuthRejected() }
        process.preferences.load(login)
        runCurrent()
        assertEquals(listOf(login), rejected)
        assertEquals(setOf(key("someone")), process.store.read(PUBKY)?.mutes)
    }

    @Test
    fun activatingAnotherAccountRemovesTheCopyAndTheSameOneKeepsIt() = onProcess { process ->
        signIn(process, session())
        process.preferences.activate(PUBKY)
        assertEquals(NotKnown, process.state)
        assertEquals(setOf(key("someone")), process.store.read(PUBKY)?.mutes)
        process.preferences.activate(OTHER)
        assertEquals(null, process.store.read(PUBKY))
    }

    @Test
    fun aSignOutFromInsideTheChangeOfStateLeavesNoCopy() = onProcess { process ->
        process.scope.launch {
            process.preferences.state.collect {
                if (it is Known) {
                    process.holder.drop()
                    process.preferences.removeAll()
                }
            }
        }
        signIn(process, session())
        assertEquals(NotKnown, process.state)
        assertEquals(0, directory.list()?.size)
    }

    /** A request that never answers and, as a public read, does not end when it is cancelled. */
    private class Stuck {
        val answer = CompletableDeferred<String>()
        var requests = 0
        suspend fun get(): String {
            requests += 1
            return withContext(NonCancellable) { answer.await() }
        }
    }

    private fun TestScope.passTheLimit() {
        advanceTimeBy(ViewerPreferences.READ_TIMEOUT)
        runCurrent()
    }

    @Test
    fun aHalfThatNeverAnswersCountsAsFailedAndTheOtherCounts() = onProcess { process ->
        val never: List<Pair<FakeSession.() -> Unit, SavedPreferences>> = listOf(
            Pair({ text = { awaitCancellation() } }, SavedPreferences(mutes = setOf(key("someone")))),
            Pair({ listing = { awaitCancellation() } }, SavedPreferences(settings = ViewerSettings(false, 1, 1))),
        )
        for ((hang, saved) in never) {
            process.preferences.removeAll()
            signIn(process, session().apply(hang))
            advanceTimeBy(ViewerPreferences.READ_TIMEOUT - 1.milliseconds)
            runCurrent()
            assertEquals("until the limit", NotKnown, process.state)
            passTheLimit()
            assertEquals(Unavailable, process.state)
            assertEquals(saved, process.store.read(PUBKY))
        }
    }

    @Test
    fun aCompleteCopyStandsInForAHomeserverThatNeverAnswers() = onProcess { process ->
        process.store.write(PUBKY, SavedPreferences(ViewerSettings(blursModerated = false), setOf(key("someone"))))
        signIn(
            process,
            session().apply {
                text = { awaitCancellation() }
                listing = { awaitCancellation() }
            },
        )
        assertEquals(known(fresh = false), process.state)
        passTheLimit()
        assertEquals(known(fresh = false), process.state)
    }

    @Test
    fun retriesShareAPublicReadThatIgnoresCancellationAndItsAnswerCounts() = onProcess { process ->
        val stuck = Stuck()
        process.legacy = stuck::get
        signIn(process, session().apply { text = { null } })
        passTheLimit()
        assertEquals(Unavailable, process.state)
        repeat(3) {
            process.preferences.retry()
            runCurrent()
            assertEquals(NotKnown, process.state)
            passTheLimit()
            assertEquals(Unavailable, process.state)
        }
        assertEquals(1, stuck.requests)

        process.preferences.retry()
        runCurrent()
        stuck.answer.complete(document(blurs = false, updatedAt = 1))
        runCurrent()
        assertEquals(known(), process.state)
    }

    @Test
    fun anAnswerAfterTheLimitIsShownAndSavedWhileTheLoginLasts() = onProcess { process ->
        val stuck = Stuck()
        process.legacy = stuck::get
        signIn(process, session().apply { text = { null } })
        passTheLimit()
        stuck.answer.complete(document(blurs = false, updatedAt = 1))
        runCurrent()
        assertEquals(known(fresh = false), process.state)
        assertEquals(SavedPreferences(ViewerSettings(false, 1, 1), setOf(key("someone"))), process.store.read(PUBKY))
    }

    /** Answered while the login that replaced it is the current one: another account's, and the same account's once more. */
    @Test
    fun anAnswerAfterTheLimitChangesNothingForTheLoginThatFollowed() = onProcess { process ->
        for (next in listOf(OTHER, PUBKY)) {
            val stuck = Stuck()
            process.legacy = stuck::get
            signIn(process, session().apply { text = { null } })
            passTheLimit()
            assertEquals(1, stuck.requests)
            process.holder.drop()
            process.preferences.removeAll()
            signIn(process, session(next, mutes = listOf("mine"), blurs = true))
            val current = known("mine", blurs = true, pubky = next)
            assertEquals(current, process.state)

            // Newer than what is known, so nothing but its login keeps it out.
            stuck.answer.complete(document(blurs = false, updatedAt = 9))
            runCurrent()
            assertEquals(next, current, process.state)
            assertEquals(SavedPreferences(ViewerSettings(true, 1, 1), setOf(key("mine"))), process.store.read(next))
            assertEquals(listOf("$next.json"), directory.list()?.toList())
            process.holder.drop()
            process.preferences.removeAll()
        }
    }
}
