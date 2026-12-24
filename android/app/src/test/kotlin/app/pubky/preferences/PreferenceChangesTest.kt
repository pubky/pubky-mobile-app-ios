package app.pubky.preferences

import app.pubky.compose.FakeSocialObjects
import app.pubky.compose.WriteException
import app.pubky.preferences.ViewerPreferencesState.Known
import app.pubky.preferences.ViewerPreferencesState.NotKnown
import app.pubky.preferences.ViewerPreferencesState.Unavailable
import app.pubky.rustadapter.GrantException
import app.pubky.rustadapter.PublicReadException
import app.pubky.session.FakeSession
import app.pubky.session.PUBKY
import app.pubky.session.SentWrite
import app.pubky.session.SessionHolder
import app.pubky.session.SessionLogin
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.time.Duration.Companion.milliseconds

private val SETTINGS = settingsUrl(PUBKY)
private const val MUTES = "pubky://$PUBKY/priv/social/v1/mutes/"
private val SOMEONE = key("someone")
private val ANOTHER = key("another")

/** iOS `PreferencesModelTests` and `PreferencesSyncTests`: what the viewer changes, over one made-up homeserver that several clients share. */
@OptIn(ExperimentalCoroutinesApi::class)
class PreferenceChangesTest {
    @get:Rule
    val disk = TemporaryFolder()

    /** What the homeserver has. The crate's made-up addresses are listed as its real ones would be. */
    private val homeserver = mutableMapOf<String, String>()
    private var clock = 1_000L

    private inner class Client(test: TestScope, name: String = "phone") {
        val scope = CoroutineScope(Job() + StandardTestDispatcher(test.testScheduler))
        val holder = SessionHolder()
        val store = ViewerPreferencesStore(disk.root.resolve(name), StandardTestDispatcher(test.testScheduler))
        val preferences = ViewerPreferences(
            scope, holder, ViewerPreferencesReader(holder) { throw PublicReadException.NotFound() },
            ViewerPreferencesWriter(holder, FakeSocialObjects()), store, now = { clock },
        )
        val session = session()
        val login: SessionLogin = holder.install(session)
        val known get() = preferences.state.value as Known
        val failure get() = preferences.failure.value
        val settingsWrites get() = session.writes.filter { it.url == SETTINGS }

        fun session(pubky: String = PUBKY) = FakeSession(pubky).apply {
            text = { homeserver[it] }
            listing = { directory -> if (directory == MUTES) mutesStored().map { "$directory$it.json" } else emptyList() }
            afterWrite = { write -> if (write.text == null) homeserver -= write.url else homeserver[write.url] = write.text }
        }

        /** [FakeSession.delete] asks its own map, which another client's writes are not in. */
        fun reach() {
            session.stored.clear()
            session.stored += homeserver
        }
    }

    private fun mutesStored() = homeserver.keys.filter { it.startsWith("fake://$PUBKY/mute/") }.map { it.substringAfterLast('/') }

    private fun storeMute(pubky: String) {
        homeserver["fake://$PUBKY/mute/$pubky"] = "{}"
    }

    private fun storedSettings() = checkNotNull(ViewerSettings.parse(homeserver.getValue(SETTINGS)))

    private fun clients(vararg names: String = arrayOf("phone"), body: suspend TestScope.(List<Client>) -> Unit) = runTest {
        val clients = names.map { Client(this, it) }
        try {
            body(clients)
        } finally {
            clients.forEach { it.scope.cancel() }
        }
    }

    private fun onClient(body: suspend TestScope.(Client) -> Unit) = clients { body(it.single()) }

    private fun TestScope.sync(client: Client) {
        client.reach()
        client.preferences.load(client.login)
        runCurrent()
    }

    private fun TestScope.set(client: Client, setting: ViewerSetting, isOn: Boolean) {
        client.preferences.set(setting, isOn)
        passTheDelay()
    }

    private fun TestScope.passTheDelay() {
        advanceTimeBy(ViewerPreferences.SAVE_DELAY)
        runCurrent()
    }

    private fun TestScope.mute(client: Client, pubky: String, isMuted: Boolean) {
        client.reach()
        client.preferences.setMuted(pubky, isMuted)
        runCurrent()
    }

    private fun offline(client: Client) {
        client.session.text = { throw GrantException.Network() }
        client.session.listing = { throw GrantException.Network() }
        client.session.beforeWrite = { throw GrantException.Network() }
    }

    private fun online(client: Client) {
        val fresh = client.session()
        client.session.text = fresh.text
        client.session.listing = fresh.listing
        client.session.beforeWrite = {}
    }

    private fun document(updatedAt: Long, notifications: String = "", privacy: String = "", version: Int = 1) =
        """{"notifications":{$notifications},"privacy":{$privacy},"updatedAt":$updatedAt,"version":$version}"""

    // Settings

    @Test
    fun anAccountWithoutAFileGetsOneWithTheDefaults() = onClient { client ->
        sync(client)
        assertEquals(listOf(SentWrite(SETTINGS, ViewerSettings(updatedAt = clock).encode())), client.session.writes)
        assertNull(client.failure)
        sync(client)
        assertEquals("once", 1, client.session.writes.size)
    }

    @Test
    fun aSwitchShowsAtOnceAndQuickOnesAreOneWrite() = onClient { client ->
        homeserver[SETTINGS] = document(updatedAt = 1)
        sync(client)
        client.preferences.set(ViewerSetting.NEW_FOLLOWER, false)
        assertFalse(client.known[ViewerSetting.NEW_FOLLOWER])
        advanceTimeBy(ViewerPreferences.SAVE_DELAY - 1.milliseconds)
        client.preferences.set(ViewerSetting.BLURS_MODERATED, false)
        advanceTimeBy(ViewerPreferences.SAVE_DELAY - 1.milliseconds)
        assertEquals("each waits for the next", emptyList<SentWrite>(), client.session.writes)
        passTheDelay()
        val file = ViewerSettings(blursModerated = false, updatedAt = clock + 1, notificationsOff = setOf(ViewerSetting.NEW_FOLLOWER))
        assertEquals(listOf(SentWrite(SETTINGS, file.encode())), client.session.writes)
        assertFalse(client.known.blursModerated)
        assertEquals("nothing left to send", SavedPreferences(file, emptySet()), client.store.read(PUBKY))
    }

    @Test
    fun aSwitchThatChangesNothingWritesNothing() = onClient { client ->
        homeserver[SETTINGS] = document(updatedAt = 1)
        sync(client)
        set(client, ViewerSetting.REPLY, true)
        assertEquals(emptyList<SentWrite>(), client.session.writes)
    }

    @Test
    fun aRemoteOnlyMemberSurvivesAPush() = onClient { client ->
        homeserver[SETTINGS] = document(updatedAt = 1)
        sync(client)
        // Since that read, web has marked it and a later client has added something.
        homeserver[SETTINGS] = """{"privacy":{"moderationBot":"bot"},"later":{"a":1},"updatedAt":1,"version":1}"""
        set(client, ViewerSetting.CONFIRMS_LINKS, false)
        val text = checkNotNull(client.settingsWrites.single().text)
        assertTrue(text, """"moderationBot":"bot"""" in text && """"later":{"a":1}""" in text && """"showConfirm":false""" in text)

        // And when what is sent is this device's own, as nothing was changed since.
        client.store.write(PUBKY, SavedPreferences(ViewerSettings(updatedAt = 9_000), emptySet()))
        client.preferences.forget()
        sync(client)
        assertTrue(""""moderationBot":"bot"""" in checkNotNull(client.settingsWrites.last().text))
        assertEquals(2, client.settingsWrites.size)
    }

    @Test
    fun twoClientsChangingSwitchesInTurnLoseNone() = clients("phone", "tablet") { (phone, tablet) ->
        sync(phone)
        sync(tablet)
        set(phone, ViewerSetting.REPLY, false)
        clock += 10
        set(tablet, ViewerSetting.MENTION, false)
        assertFalse("read before it was written over", tablet.known[ViewerSetting.REPLY])
        clock += 10
        set(phone, ViewerSetting.REPLY, true)
        sync(tablet)
        for (client in listOf(phone, tablet)) {
            assertEquals(setOf(ViewerSetting.MENTION), client.known.notificationsOff)
        }
        assertEquals(setOf(ViewerSetting.MENTION), storedSettings().notificationsOff)
        assertEquals("nothing to add", 1, tablet.settingsWrites.size)
    }

    @Test
    fun aRefusedChangeGoesBackAndCanBeRepeated() = onClient { client ->
        homeserver[SETTINGS] = document(updatedAt = 1)
        sync(client)
        client.session.beforeWrite = { throw GrantException.Server(507) }
        client.preferences.set(ViewerSetting.BLURS_MODERATED, false)
        assertFalse(client.known.blursModerated)
        passTheDelay()
        assertTrue("taken back", client.known.blursModerated)
        assertTrue(checkNotNull(client.failure).isUndone && client.failure?.error is WriteException.StorageFull)
        assertEquals(SavedPreferences(ViewerSettings(updatedAt = 1), emptySet()), client.store.read(PUBKY))
        sync(client)
        assertEquals("not sent again by itself", 1, client.settingsWrites.size)

        client.session.beforeWrite = {}
        client.preferences.set(ViewerSetting.BLURS_MODERATED, false)
        assertNull(client.failure)
        passTheDelay()
        assertFalse(storedSettings().blursModerated)
    }

    @Test
    fun aChangeMadeOfflineIsKeptAndSentAtTheNextSync() = runTest {
        homeserver[SETTINGS] = document(updatedAt = 1, privacy = """"moderationBot":"bot"""")
        val first = Client(this)
        sync(first)
        offline(first)
        set(first, ViewerSetting.REPLY, false)
        assertFalse(first.known[ViewerSetting.REPLY])
        assertFalse(checkNotNull(first.failure).isUndone)
        assertEquals("the read failed, so nothing was written", emptyList<SentWrite>(), first.settingsWrites)
        first.scope.cancel()

        // Killed, and meanwhile another client switched something else, earlier than the change here.
        homeserver[SETTINGS] = document(updatedAt = 500, notifications = """"mention":false""", privacy = """"moderationBot":"bot"""")
        val second = Client(this)
        sync(second)
        assertEquals("nothing on the homeserver is lost", setOf(ViewerSetting.MENTION, ViewerSetting.REPLY), storedSettings().notificationsOff)
        assertTrue(""""moderationBot":"bot"""" in homeserver.getValue(SETTINGS))
        assertEquals(setOf(ViewerSetting.MENTION, ViewerSetting.REPLY), second.known.notificationsOff)
        sync(second)
        assertEquals("sent once", 1, second.settingsWrites.size)
        second.scope.cancel()
    }

    @Test
    fun aNewerFileWinsOverAChangeThatWasNeverSent() = onClient { client ->
        homeserver[SETTINGS] = document(updatedAt = 1)
        sync(client)
        offline(client)
        set(client, ViewerSetting.REPLY, false)
        for (newer in listOf(document(updatedAt = clock + 1, notifications = """"mention":false"""), document(updatedAt = 0, version = 2))) {
            homeserver[SETTINGS] = newer
            online(client)
            sync(client)
            assertTrue(client.known[ViewerSetting.REPLY])
            assertEquals(newer, homeserver[SETTINGS])
            offline(client)
            set(client, ViewerSetting.REPLY, false)
        }
    }

    @Test
    fun aFailedReadNeverErasesAnything() = onClient { client ->
        val theirs = document(updatedAt = 900, notifications = """"mention":false""", privacy = """"moderationBot":"bot"""")
        homeserver[SETTINGS] = theirs
        storeMute(SOMEONE)
        // Writes would be taken; only the reads fail.
        client.session.text = { throw GrantException.Server(500) }
        client.session.listing = { throw GrantException.Server(500) }
        sync(client)
        assertEquals(Unavailable, client.preferences.state.value)
        client.preferences.set(ViewerSetting.REPLY, false)
        client.preferences.setMuted(ANOTHER, true)
        client.preferences.unmuteAll()
        passTheDelay()
        assertEquals("not without a copy", emptyList<SentWrite>(), client.session.writes)

        client.preferences.forget()
        client.store.write(PUBKY, SavedPreferences(ViewerSettings(updatedAt = 1), emptySet()))
        sync(client)
        set(client, ViewerSetting.REPLY, false)
        assertEquals("nor with an old one", emptyList<SentWrite>(), client.session.writes)
        assertEquals(theirs, homeserver[SETTINGS])

        online(client)
        sync(client)
        assertEquals(setOf(ViewerSetting.MENTION, ViewerSetting.REPLY), storedSettings().notificationsOff)
        assertTrue(""""moderationBot":"bot"""" in homeserver.getValue(SETTINGS))
        assertEquals(setOf(SOMEONE), client.known.mutedAuthors)
    }

    @Test
    fun aFileThatCannotBeUnderstoodIsNotReplaced() = onClient { client ->
        homeserver[SETTINGS] = document(updatedAt = 1)
        sync(client)
        homeserver[SETTINGS] = "not a settings file"
        set(client, ViewerSetting.REPLY, false)
        assertEquals("not a settings file", homeserver[SETTINGS])
        assertFalse(checkNotNull(client.failure).isUndone)
    }

    @Test
    fun aLostAnswerIsNotSentTwice() = onClient { client ->
        homeserver[SETTINGS] = document(updatedAt = 1)
        sync(client)
        val apply = client.session.afterWrite
        client.session.afterWrite = { apply(it).also { throw GrantException.Network() } }
        set(client, ViewerSetting.REPLY, false)
        assertFalse(client.known[ViewerSetting.REPLY])
        assertFalse(checkNotNull(client.failure).isUndone)
        client.session.afterWrite = apply
        sync(client)
        assertEquals(1, client.settingsWrites.size)
        assertEquals(emptyMap<ViewerSetting, Boolean>(), client.store.read(PUBKY)?.unsent)
    }

    @Test
    fun aChangeDuringAWriteGoesWithTheNextOneAndTheLastOneStands() = onClient { client ->
        homeserver[SETTINGS] = document(updatedAt = 1)
        sync(client)
        val gate = CompletableDeferred<Unit>()
        client.session.beforeWrite = { gate.await() }
        set(client, ViewerSetting.REPLY, false)
        set(client, ViewerSetting.REPLY, true)
        set(client, ViewerSetting.MENTION, false)
        assertEquals("one at a time", 1, client.settingsWrites.size)
        // A sync that is answered while the write is open.
        sync(client)
        assertEquals(setOf(ViewerSetting.MENTION), client.known.notificationsOff)
        gate.complete(Unit)
        runCurrent()
        assertEquals(setOf(ViewerSetting.MENTION), client.known.notificationsOff)
        assertEquals(setOf(ViewerSetting.MENTION), storedSettings().notificationsOff)
        assertEquals(2, client.settingsWrites.size)
    }

    @Test
    fun aRefusalTakesBackOnlyWhatItRefused() = onClient { client ->
        homeserver[SETTINGS] = document(updatedAt = 1)
        sync(client)
        val gate = CompletableDeferred<Unit>()
        client.session.beforeWrite = {
            gate.await()
            if (client.settingsWrites.size == 1) throw GrantException.Forbidden()
        }
        set(client, ViewerSetting.REPLY, false)
        set(client, ViewerSetting.MENTION, false)
        gate.complete(Unit)
        runCurrent()
        assertEquals(setOf(ViewerSetting.MENTION), client.known.notificationsOff)
        assertEquals(setOf(ViewerSetting.MENTION), storedSettings().notificationsOff)
    }

    @Test
    fun aFileReadBeforeAChangeDoesNotTakeItBack() = onClient { client ->
        homeserver[SETTINGS] = document(updatedAt = 1)
        sync(client)
        val gate = CompletableDeferred<Unit>()
        // Another device's clock is ahead.
        val before = document(updatedAt = 9_000_000)
        client.session.text = { gate.await().let { before } }
        sync(client)
        client.preferences.set(ViewerSetting.REPLY, false)
        gate.complete(Unit)
        runCurrent()
        assertFalse(client.known[ViewerSetting.REPLY])
        passTheDelay()
        assertEquals(setOf(ViewerSetting.REPLY), storedSettings().notificationsOff)
        assertTrue("newer than what it replaces", storedSettings().updatedAt > 9_000_000)
    }

    @Test
    fun atTheSameStampTheHomeserversFileCountsAndNothingIsSent() = onClient { client ->
        client.store.write(PUBKY, SavedPreferences(ViewerSettings(updatedAt = 5), emptySet()))
        homeserver[SETTINGS] = document(updatedAt = 5, notifications = """"mention":false""")
        sync(client)
        assertEquals(setOf(ViewerSetting.MENTION), client.known.notificationsOff)
        assertEquals(emptyList<SentWrite>(), client.session.writes)
    }

    @Test
    fun atTheSameStampAChangeThatWasNotSentGoesOnTop() = onClient { client ->
        homeserver[SETTINGS] = document(updatedAt = 1)
        sync(client)
        offline(client)
        set(client, ViewerSetting.REPLY, false)
        // Another device changed something at the same moment.
        homeserver[SETTINGS] = document(updatedAt = clock, notifications = """"mention":false""")
        assertEquals(clock, client.store.read(PUBKY)?.settings?.updatedAt)
        online(client)
        sync(client)
        assertEquals(setOf(ViewerSetting.MENTION, ViewerSetting.REPLY), storedSettings().notificationsOff)
        assertEquals(setOf(ViewerSetting.MENTION, ViewerSetting.REPLY), client.known.notificationsOff)
        assertEquals(clock + 1, storedSettings().updatedAt)
    }

    /** Its stamp is newer than the homeserver's, and it says nothing of the notifications. */
    @Test
    fun aCopyOfAnEarlierBuildIsShownAndNeverReplacesTheHomeserversFile() = onClient { client ->
        disk.root.resolve("phone").mkdirs()
        disk.root.resolve("phone/$PUBKY.json")
            .writeText("""{"pubky":"$PUBKY","settings":{"blursModerated":false,"updatedAt":9000,"version":1},"mutes":[]}""")
        val theirs = document(updatedAt = 5, notifications = """"mention":false""")
        homeserver[SETTINGS] = theirs
        offline(client)
        sync(client)
        assertFalse(client.known.blursModerated)
        online(client)
        sync(client)
        assertEquals(setOf(ViewerSetting.MENTION), client.known.notificationsOff)
        assertTrue(client.known.blursModerated)
        assertEquals(theirs, homeserver[SETTINGS])
        assertEquals(emptyList<SentWrite>(), client.session.writes)
    }

    /** A copy of a build that knows a switch "later", which is off in it, as is [ViewerSetting.REPLY]. */
    private fun saveCopyOfALaterBuild(updatedAt: Long, unsent: String = "{}") {
        disk.root.resolve("phone").mkdirs()
        disk.root.resolve("phone/$PUBKY.json").writeText(
            """{"pubky":"$PUBKY","settings":{"blursModerated":false,"updatedAt":$updatedAt,"version":1,"confirmsLinks":true,""" +
                """"notificationsOff":["reply","later"],"rest":{}},"isWhole":true,"unsent":$unsent,"mutes":["$SOMEONE"]}""",
        )
    }

    /** Its stamp is newer than the homeserver's, but this build cannot tell all that it says. */
    @Test
    fun aCopyWithASwitchOnlyALaterBuildHasIsShownAndNeverReplacesTheHomeserversFile() = onClient { client ->
        saveCopyOfALaterBuild(updatedAt = 9000)
        storeMute(SOMEONE)
        val theirs = document(updatedAt = 5, notifications = """"mention":false,"later":false""")
        homeserver[SETTINGS] = theirs
        // The mutes arrive, so the copy is saved again before the settings are known.
        client.session.text = { throw GrantException.Network() }
        sync(client)
        assertEquals(setOf(ViewerSetting.REPLY), client.known.notificationsOff)
        assertFalse(client.known.blursModerated)
        assertEquals(setOf(SOMEONE), client.known.mutedAuthors)
        assertEquals(false, client.store.read(PUBKY)?.isWhole)

        online(client)
        sync(client)
        assertEquals(setOf(ViewerSetting.MENTION), client.known.notificationsOff)
        assertEquals(theirs, homeserver[SETTINGS])
        assertEquals(emptyList<SentWrite>(), client.session.writes)
    }

    @Test
    fun aKnownChangeBesideOneOnlyALaterBuildHasIsSentOnTopOfTheHomeserversFile() = onClient { client ->
        saveCopyOfALaterBuild(updatedAt = 9000, unsent = """{"reply":false,"later":false}""")
        homeserver[SETTINGS] = document(updatedAt = 5, notifications = """"mention":false,"later":true""", privacy = """"laterToo":1""")
        sync(client)
        val sent = checkNotNull(ViewerSettings.parse(document(9000, """"mention":false,"reply":false,"later":true""", """"laterToo":1""")))
        assertEquals("theirs with the one change", listOf(SentWrite(SETTINGS, sent.encode())), client.settingsWrites)
        assertTrue(""""later":true""" in homeserver.getValue(SETTINGS))
        assertEquals(SavedPreferences(sent, emptySet()), client.store.read(PUBKY))
        sync(client)
        assertEquals("sent once", 1, client.settingsWrites.size)
    }

    /** There is nothing to write over, so what is known of the copy is better than defaults. */
    @Test
    fun withoutAFileWhatIsKnownOfALaterBuildsCopyIsSent() = onClient { client ->
        saveCopyOfALaterBuild(updatedAt = 9000)
        sync(client)
        val sent = ViewerSettings(blursModerated = false, updatedAt = 9000, notificationsOff = setOf(ViewerSetting.REPLY))
        assertEquals(listOf(SentWrite(SETTINGS, sent.encode())), client.session.writes)
        assertFalse("later" in homeserver.getValue(SETTINGS))
    }

    @Test
    fun withoutACopyTheHomeserversFileIsTakenWhateverItsVersion() = onClient { client ->
        val theirs = document(updatedAt = 5, notifications = """"mention":false""", version = 0)
        homeserver[SETTINGS] = theirs
        sync(client)
        assertEquals(setOf(ViewerSetting.MENTION), client.known.notificationsOff)
        assertEquals(theirs, homeserver[SETTINGS])
        assertEquals(emptyList<SentWrite>(), client.session.writes)
    }

    /** The defaults stamped for an account without a file are nobody's choice either, until the homeserver has them. */
    @Test
    fun defaultsThatDidNotReachTheHomeserverDoNotReplaceAFileMadeSince() = onClient { client ->
        client.session.beforeWrite = { throw GrantException.Network() }
        sync(client)
        val theirs = document(updatedAt = 5, notifications = """"mention":false""")
        homeserver[SETTINGS] = theirs
        client.session.beforeWrite = {}
        sync(client)
        assertEquals(setOf(ViewerSetting.MENTION), client.known.notificationsOff)
        assertEquals(theirs, homeserver[SETTINGS])
    }

    @Test
    fun aValueThatIsNotUnderstoodStaysUntilTheViewerChangesThatSwitch() = onClient { client ->
        val value = """"showConfirm":{"mode":"ask"}"""
        homeserver[SETTINGS] = document(updatedAt = 1, privacy = value)
        sync(client)
        assertTrue("shown as its default", client.known.confirmsLinks)
        set(client, ViewerSetting.REPLY, false)
        assertTrue(homeserver.getValue(SETTINGS), value in homeserver.getValue(SETTINGS))
        assertEquals(setOf(ViewerSetting.REPLY), storedSettings().notificationsOff)
        set(client, ViewerSetting.CONFIRMS_LINKS, false)
        assertTrue(homeserver.getValue(SETTINGS), """"showConfirm":false""" in homeserver.getValue(SETTINGS))
        assertFalse(value in homeserver.getValue(SETTINGS))
    }

    @Test
    fun aGroupThatIsNotUnderstoodIsShownWithDefaultsAndNotWrittenOver() = onClient { client ->
        val theirs = """{"notifications":{"mention":false},"privacy":["later"],"updatedAt":1,"version":1}"""
        homeserver[SETTINGS] = theirs
        sync(client)
        assertEquals(setOf(ViewerSetting.MENTION), client.known.notificationsOff)
        assertTrue(client.known.blursModerated)
        for (setting in listOf(ViewerSetting.REPLY, ViewerSetting.BLURS_MODERATED)) {
            set(client, setting, false)
            assertFalse(checkNotNull(client.failure).isUndone)
        }
        sync(client)
        assertEquals(theirs, homeserver[SETTINGS])
        assertEquals(emptyList<SentWrite>(), client.session.writes)

        // Once another client has mended it, the changes go on top.
        homeserver[SETTINGS] = document(updatedAt = 2, notifications = """"mention":false""")
        sync(client)
        assertEquals(setOf(ViewerSetting.MENTION, ViewerSetting.REPLY), storedSettings().notificationsOff)
        assertFalse(storedSettings().blursModerated)
    }

    /** `notifications` cannot be read; what the other client chose for privacy can. */
    private fun halfReadable(updatedAt: Long) =
        """{"notifications":[],"privacy":{"blurCensored":true,"showConfirm":true},"updatedAt":$updatedAt,"version":1}"""

    private fun saved(updatedAt: Long) =
        ViewerSettings(blursModerated = false, updatedAt = updatedAt, confirmsLinks = false, notificationsOff = setOf(ViewerSetting.MENTION))

    @Test
    fun whatCanBeReadOfANewerFileCountsAndTheRestStaysAsItWas() = onClient { client ->
        client.store.write(PUBKY, SavedPreferences(saved(updatedAt = 5), emptySet()))
        homeserver[SETTINGS] = halfReadable(updatedAt = 10)
        sync(client)
        assertTrue(client.known.blursModerated)
        assertTrue(client.known.confirmsLinks)
        assertEquals(setOf(ViewerSetting.MENTION), client.known.notificationsOff)
        assertEquals(halfReadable(updatedAt = 10), homeserver[SETTINGS])

        // The mixture is nobody's file: it does not win against one that can be read, whatever its stamp.
        val mended = document(updatedAt = 8, notifications = """"reply":false""")
        homeserver[SETTINGS] = mended
        sync(client)
        assertEquals(setOf(ViewerSetting.REPLY), client.known.notificationsOff)
        assertEquals(mended, homeserver[SETTINGS])
        assertEquals(emptyList<SentWrite>(), client.session.writes)
    }

    @Test
    fun anOlderFileThatIsOnlyHalfReadableChangesNothing() = onClient { client ->
        client.store.write(PUBKY, SavedPreferences(saved(updatedAt = 5), emptySet()))
        homeserver[SETTINGS] = halfReadable(updatedAt = 2)
        sync(client)
        assertFalse(client.known.blursModerated)
        assertFalse(client.known.confirmsLinks)
        assertEquals(SavedPreferences(saved(updatedAt = 5), emptySet()), client.store.read(PUBKY))
        assertEquals(halfReadable(updatedAt = 2), homeserver[SETTINGS])
    }

    @Test
    fun changesThatWereNotSentStayOnTopOfWhatCanBeRead() = onClient { client ->
        val unsent = mapOf(ViewerSetting.REPLY to false, ViewerSetting.CONFIRMS_LINKS to false)
        client.store.write(PUBKY, SavedPreferences(saved(updatedAt = 5).with(unsent), emptySet(), unsent))
        homeserver[SETTINGS] = halfReadable(updatedAt = 10)
        sync(client)
        assertTrue("the other client's", client.known.blursModerated)
        assertFalse("the viewer's", client.known.confirmsLinks)
        assertEquals(setOf(ViewerSetting.MENTION, ViewerSetting.REPLY), client.known.notificationsOff)
        assertEquals(unsent, client.store.read(PUBKY)?.unsent)
        assertEquals(emptyList<SentWrite>(), client.session.writes)

        homeserver[SETTINGS] = document(updatedAt = 10)
        sync(client)
        assertEquals("only what the viewer changed", setOf(ViewerSetting.REPLY), storedSettings().notificationsOff)
        assertFalse(storedSettings().confirmsLinks)
        assertTrue(storedSettings().blursModerated)
    }

    /** Also when the change itself is what reads the file. */
    @Test
    fun aChangeOverAHalfReadableFileShowsWhatCanBeRead() = onClient { client ->
        homeserver[SETTINGS] = document(updatedAt = 1, privacy = """"blurCensored":false""")
        sync(client)
        assertFalse(client.known.blursModerated)
        homeserver[SETTINGS] = halfReadable(updatedAt = 10)
        set(client, ViewerSetting.REPLY, false)
        assertTrue(client.known.blursModerated)
        assertEquals(setOf(ViewerSetting.REPLY), client.known.notificationsOff)
        assertFalse(checkNotNull(client.failure).isUndone)
        assertEquals(halfReadable(updatedAt = 10), homeserver[SETTINGS])
    }

    @Test
    fun anOlderFileDoesNotBringBackASwitchWithAValueThatIsNotUnderstood() = onClient { client ->
        val ours = ViewerSettings(updatedAt = 5, notificationsOff = setOf(ViewerSetting.REPLY))
        client.store.write(PUBKY, SavedPreferences(ours, emptySet()))
        homeserver[SETTINGS] = document(updatedAt = 2, notifications = """"reply":{"mode":"ask"},"later":1""")
        sync(client)
        val stored = homeserver.getValue(SETTINGS)
        assertTrue(stored, """"reply":false""" in stored)
        assertTrue("a member this device does not have", """"later":1""" in stored)
        assertEquals(setOf(ViewerSetting.REPLY), client.known.notificationsOff)
    }

    @Test
    fun aGroupThatIsNullCountsAsMissing() = onClient { client ->
        homeserver[SETTINGS] = """{"notifications":null,"privacy":null,"updatedAt":1,"version":1}"""
        sync(client)
        set(client, ViewerSetting.REPLY, false)
        assertNull(client.failure)
        assertEquals(setOf(ViewerSetting.REPLY), storedSettings().notificationsOff)
        assertTrue(storedSettings().blursModerated)
    }

    // Mutes

    @Test
    fun aMuteIsOneFileAndItsEndDeletesTheOldOneFirst() = onClient { client ->
        homeserver[SETTINGS] = document(updatedAt = 1)
        sync(client)
        client.reach()
        client.preferences.setMuted(SOMEONE, true)
        assertEquals("at once", setOf(SOMEONE), client.known.mutedAuthors)
        runCurrent()
        val put = client.session.writes.single()
        assertEquals("fake://$PUBKY/mute/$SOMEONE", put.url)
        assertTrue("the crate's object", checkNotNull(put.text).startsWith("""{"made":"""))
        mute(client, SOMEONE, true)
        mute(client, PUBKY, true)
        assertEquals("twice, or oneself", 1, client.session.writes.size)

        mute(client, SOMEONE, false)
        assertEquals(listOf("fake://$PUBKY/old/mute/$SOMEONE", "fake://$PUBKY/mute/$SOMEONE").map { SentWrite(it, null) }, client.session.writes.drop(1))
        assertEquals(emptySet<String>(), client.known.mutedAuthors)
        assertNull(client.failure)
        assertEquals("no mute touches the settings or their stamp", document(updatedAt = 1), homeserver[SETTINGS])
        assertEquals(SavedPreferences(ViewerSettings(updatedAt = 1), emptySet()), client.store.read(PUBKY))
    }

    @Test
    fun twoClientsMutingInTurnAgree() = clients("phone", "tablet") { (phone, tablet) ->
        sync(phone)
        sync(tablet)
        mute(phone, SOMEONE, true)
        mute(tablet, ANOTHER, true)
        assertEquals(setOf(ANOTHER), tablet.known.mutedAuthors)
        sync(tablet)
        assertEquals(setOf(SOMEONE, ANOTHER), tablet.known.mutedAuthors)
        mute(tablet, SOMEONE, false)
        sync(phone)
        assertEquals(setOf(ANOTHER), phone.known.mutedAuthors)
    }

    @Test
    fun aRefusedMuteOrUnmuteGoesBack() = onClient { client ->
        storeMute(SOMEONE)
        sync(client)
        for (failure in listOf(GrantException.Forbidden(), GrantException.Server(500), GrantException.Network())) {
            client.session.beforeWrite = { throw failure }
            mute(client, ANOTHER, true)
            assertEquals(setOf(SOMEONE), client.known.mutedAuthors)
            assertTrue(checkNotNull(client.failure).isUndone)
            client.preferences.setMuted(SOMEONE, false)
            assertNull("until the next try", client.failure)
            assertEquals(emptySet<String>(), client.known.mutedAuthors)
            runCurrent()
            assertEquals(setOf(SOMEONE), client.known.mutedAuthors)
            assertEquals(setOf(SOMEONE), client.store.read(PUBKY)?.mutes)
        }
        client.preferences.dismissFailure()
        assertNull(client.failure)
    }

    @Test
    fun quickPressesEndInTheLastOne() = onClient { client ->
        sync(client)
        val gate = CompletableDeferred<Unit>()
        client.session.beforeWrite = { gate.await() }
        client.reach()
        for (isMuted in listOf(true, false, true, false)) {
            client.preferences.setMuted(SOMEONE, isMuted)
            runCurrent()
        }
        for (isMuted in listOf(true, false, true)) client.preferences.setMuted(ANOTHER, isMuted)
        runCurrent()
        gate.complete(Unit)
        runCurrent()
        assertEquals(setOf(ANOTHER), client.known.mutedAuthors)
        assertEquals(listOf(ANOTHER), mutesStored())
        assertEquals("what they already have is not written again", 1, client.session.writes.count { ANOTHER in it.url })
    }

    @Test
    fun anUnmuteAfterAMuteWhoseAnswerWasLostIsWritten() = onClient { client ->
        sync(client)
        val gate = CompletableDeferred<Unit>()
        val apply = client.session.afterWrite
        client.session.afterWrite = { write ->
            apply(write)
            gate.await()
            if (write.text != null) throw GrantException.Network()
        }
        mute(client, SOMEONE, true)
        client.preferences.setMuted(SOMEONE, false)
        gate.complete(Unit)
        runCurrent()
        assertEquals(emptySet<String>(), client.known.mutedAuthors)
        assertEquals("not left behind", emptyList<String>(), mutesStored())
        assertNull(client.failure)
    }

    /** A listing asked for before the change, and answered in turn while its write is open, when it is done, and when it was refused. */
    @Test
    fun aListingOlderThanAChangeDoesNotUndoIt() = onClient { client ->
        storeMute(SOMEONE)
        sync(client)
        for (isWriteOpenFirst in listOf(false, true)) {
            val listing = CompletableDeferred<Unit>()
            val write = CompletableDeferred<Unit>()
            client.session.listing = { listing.await().let { _ -> listOf("$MUTES$SOMEONE.json") } }
            client.session.beforeWrite = { write.await() }
            if (isWriteOpenFirst) mute(client, ANOTHER, true)
            sync(client)
            mute(client, SOMEONE, false)
            if (!isWriteOpenFirst) mute(client, ANOTHER, true) else write.complete(Unit)
            runCurrent()
            listing.complete(Unit)
            runCurrent()
            assertEquals("$isWriteOpenFirst", setOf(ANOTHER), client.known.mutedAuthors)
            write.complete(Unit)
            runCurrent()
            assertEquals("$isWriteOpenFirst", setOf(ANOTHER), client.known.mutedAuthors)
            assertEquals(listOf(ANOTHER), mutesStored())

            // As before, for the other order.
            client.session.beforeWrite = {}
            mute(client, ANOTHER, false)
            mute(client, SOMEONE, true)
        }
    }

    @Test
    fun aMuteRefusedDuringAListingStaysGone() = onClient { client ->
        sync(client)
        val listing = CompletableDeferred<Unit>()
        client.session.listing = { listing.await().let { emptyList() } }
        client.session.beforeWrite = { throw GrantException.Server(500) }
        sync(client)
        mute(client, SOMEONE, true)
        listing.complete(Unit)
        runCurrent()
        assertEquals(emptySet<String>(), client.known.mutedAuthors)
        assertTrue(checkNotNull(client.failure).isUndone)
    }

    @Test
    fun everyoneIsUnmutedAndWhoeverIsRefusedComesBack() = onClient { client ->
        storeMute(SOMEONE)
        storeMute(ANOTHER)
        sync(client)
        client.session.beforeWrite = { if (ANOTHER in it.url) throw GrantException.Forbidden() }
        client.reach()
        client.preferences.unmuteAll()
        assertEquals(emptySet<String>(), client.known.mutedAuthors)
        runCurrent()
        assertEquals(setOf(ANOTHER), client.known.mutedAuthors)
        assertEquals(listOf(ANOTHER), mutesStored())
    }

    // Logins

    @Test
    fun nothingIsWrittenShownOrSavedOnceTheLoginHasEnded() = onClient { client ->
        homeserver[SETTINGS] = document(updatedAt = 1)
        storeMute(ANOTHER)
        sync(client)
        val gate = CompletableDeferred<Unit>()
        client.session.beforeWrite = { gate.await() }
        set(client, ViewerSetting.REPLY, false)
        client.preferences.set(ViewerSetting.MENTION, false)
        mute(client, SOMEONE, true)
        // Of its two files only the first is on its way.
        mute(client, ANOTHER, false)
        assertEquals(3, client.session.writes.size)

        client.holder.drop()
        client.preferences.removeAll()
        val next = client.session(key("next"))
        val login = client.holder.install(next)
        client.preferences.load(login)
        runCurrent()
        val shown = client.preferences.state.value
        val sent = next.writes.toList()
        gate.complete(Unit)
        passTheDelay()
        passTheDelay()
        assertEquals("nothing more for the one before", 3, client.session.writes.size)
        assertEquals("nor by the next one", sent, next.writes)
        assertEquals(shown, client.preferences.state.value)
        assertNull(client.failure)
        assertNull(client.store.read(PUBKY))
    }

    @Test
    fun aChangeAfterTheLoginEndedDoesNothing() = onClient { client ->
        homeserver[SETTINGS] = document(updatedAt = 1)
        sync(client)
        client.holder.drop()
        client.preferences.set(ViewerSetting.REPLY, false)
        client.preferences.setMuted(SOMEONE, true)
        passTheDelay()
        assertEquals(SavedPreferences(ViewerSettings(updatedAt = 1), emptySet()), client.store.read(PUBKY))
        client.preferences.forget()
        client.preferences.set(ViewerSetting.REPLY, false)
        assertEquals(NotKnown, client.preferences.state.value)
        assertEquals(emptyList<SentWrite>(), client.session.writes)
    }
}
