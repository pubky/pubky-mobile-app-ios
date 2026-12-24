package app.pubky.deletion

import app.pubky.account.AccountGraph
import app.pubky.account.AccountState
import app.pubky.account.FakeClock
import app.pubky.account.FakeGrantClient
import app.pubky.account.FakeWallets
import app.pubky.account.MainLikeDispatcher
import app.pubky.account.ProfileMarkStore
import app.pubky.attachments.AttachmentScratch
import app.pubky.attachments.FakeLegacyFileAddresses
import app.pubky.attachments.FakeMediaFiles
import app.pubky.auth.AuthCallbackInbox
import app.pubky.auth.AuthSigner
import app.pubky.auth.WalletOpener
import app.pubky.collections.CollectionObjects
import app.pubky.collections.collectionContent
import app.pubky.collections.member
import app.pubky.collections.viewersCollection
import app.pubky.compose.ComposerDraft
import app.pubky.compose.ComposerDraftStore
import app.pubky.compose.Composers
import app.pubky.compose.OwnPostsRig
import app.pubky.compose.VIEWER
import app.pubky.migration.MigrationRecordStore
import app.pubky.notifications.LastReadStore
import app.pubky.preferences.ViewerPreferencesState
import app.pubky.preferences.ViewerPreferencesStore
import app.pubky.preferences.ViewerSetting
import app.pubky.rustadapter.GrantException
import app.pubky.rustadapter.ProfileObject
import app.pubky.rustadapter.ProfileValue
import app.pubky.rustadapter.PublicReadException
import app.pubky.rustadapter.SocialObjects
import app.pubky.session.FakeSession
import app.pubky.session.InMemoryPendingFlowStore
import app.pubky.session.InMemorySessionStore
import app.pubky.session.SentWrite
import app.pubky.session.SessionRead
import app.pubky.session.StoredSession
import app.pubky.signup.HomegateService
import app.pubky.signup.InMemoryPendingInviteStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

private const val OTHER = "synthetic-other"
private const val PROFILE = "pubky://$VIEWER/pub/social/v1/profile.json"
private const val SETTINGS = "pubky://$VIEWER/priv/app.pubky/v1/settings.json"
private const val POST = "pubky://$VIEWER/pub/social/v1/posts/P/1.json"
private const val COLLECTION = "pubky://$VIEWER/pub/social/v1/posts/C/1.json"

/** With the profile where the crate has it, which decides when it is deleted. */
private class Objects(private val fake: SocialObjects = CollectionObjects()) : SocialObjects by fake {
    override fun profileUrl(pubky: String) = "pubky://$pubky/pub/social/v1/profile.json"

    override fun createProfile(author: String, profile: ProfileValue) = ProfileObject(profileUrl(author), fake.createProfile(author, profile).json)

    override fun editProfile(author: String, storedJson: String, profile: ProfileValue) =
        ProfileObject(profileUrl(author), fake.editProfile(author, storedJson, profile).json)
}

/** The deletion joined to the account's engine, preferences and profile, over fakes; with both dispatchers, as `AccountGraphTest`. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(Parameterized::class)
class AccountDeletionGraphTest(private val isImmediate: Boolean) {
    @get:Rule
    val disk = TemporaryFolder()

    private inner class Rig(private val test: TestScope) {
        private val io = StandardTestDispatcher(test.testScheduler)
        val scope = CoroutineScope(SupervisorJob() + if (isImmediate) MainLikeDispatcher(io) else io)
        val sessions = InMemorySessionStore()
        val client = FakeGrantClient()
        val drafts = ComposerDraftStore(disk.root.resolve("composer-drafts"), io)
        val lastReads = LastReadStore(disk.root.resolve("notifications-last-seen"), io)
        val session = session(VIEWER)
        private val own = OwnPostsRig(disk.root.resolve("nexus"), io)
        private val copies = disk.root.resolve("viewer-preferences")
        val copiesOnDisk get() = copies.list().orEmpty().toList()
        val graph = AccountGraph(
            scope = scope,
            client = client,
            sessions = sessions,
            pendingFlows = InMemoryPendingFlowStore(),
            invites = InMemoryPendingInviteStore(),
            homegate = HomegateService({ error("no test here signs up") }),
            wallets = WalletOpener(FakeWallets()),
            inbox = AuthCallbackInbox(),
            migrationRecords = MigrationRecordStore(disk.root.resolve("migration"), io),
            profileMarks = ProfileMarkStore(disk.root.resolve("profile-exists"), io),
            preferencesStore = ViewerPreferencesStore(copies, io),
            drafts = drafts,
            attachments = AttachmentScratch(disk.root.resolve("attachments")),
            lastReads = lastReads,
            getPublic = { if (it.endsWith("profile.json")) "{}" else throw PublicReadException.NotFound() },
            clock = FakeClock { test.currentTime },
            ioDispatcher = io,
            objects = Objects(),
        )
        val state get() = graph.engine.state.value
        lateinit var composers: Composers
        val deletion get() = checkNotNull(composers.accountDeletion)

        fun session(pubky: String) = FakeSession(pubky).apply {
            text = { stored[it] }
            listing = { tree -> stored.keys.filter { it.startsWith(tree) } }
        }

        suspend fun start() {
            session.stored += mapOf(
                PROFILE to """{"name":"Satoshi","status":"working"}""",
                SETTINGS to """{"updatedAt":1,"version":1}""",
                POST to "{}",
            )
            sessions.write(StoredSession(VIEWER, session.secret))
            client.restored = { session }
            graph.engine.start()
            test.runCurrent()
            composers = graph.composers(Objects(), FakeMediaFiles(), FakeLegacyFileAddresses)
                .composers(own.reader, own.posts, (state as AccountState.SignedIn).login)
            assertEquals(emptyList<SentWrite>(), session.writes)
        }

        fun storeCollection() {
            session.stored[COLLECTION] = buildJsonObject {
                put("content", collectionContent())
                put("kind", "collection")
            }.toString()
        }

        /** Puts the posts with these [ids] into that collection, one after the other. */
        fun put(vararg ids: String) {
            for (id in ids) checkNotNull(composers.collections).toggle(member(id), viewersCollection("C"))
            test.runCurrent()
        }

        /** Holds the first DELETE until it is completed. */
        fun holdDeletes() = CompletableDeferred<Unit>().also { gate -> session.beforeWrite = { if (it.text == null) gate.await() } }

        fun confirm() {
            deletion.open()
            deletion.delete()
            test.runCurrent()
        }
    }

    private fun onRig(body: suspend TestScope.(Rig) -> Unit) = runTest {
        val rig = Rig(this)
        try {
            rig.start()
            body(rig)
        } finally {
            rig.scope.cancel()
        }
    }

    private val inOrder = listOf(POST, SETTINGS, PROFILE).map { SentWrite(it, null) }

    @Test
    fun itEndsInTheOrdinarySignOutWithEverythingThatRemoves() = onRig { rig ->
        rig.drafts.write(VIEWER, ComposerDraft(ComposerDraft.Target.Post, "a draft"))
        rig.lastReads.of(VIEWER).write(1)
        assertTrue(rig.copiesOnDisk.isNotEmpty())
        rig.confirm()
        assertEquals(AccountState.SignedOut(), rig.state)
        assertEquals(inOrder, rig.session.writes)
        assertEquals(emptyMap<String, String>(), rig.session.stored)
        assertEquals(1, rig.session.signOuts)
        assertTrue(rig.session.closed)
        assertEquals(SessionRead.Absent, rig.sessions.read())
        assertEquals(emptyList<String>(), rig.copiesOnDisk)
        assertNull(rig.drafts.read(VIEWER))
        assertNull(rig.lastReads.of(VIEWER).read())
    }

    @Test
    fun aFailureKeepsTheAccountSignedInAndUsableAndARetryDeletesTheRest() = onRig { rig ->
        rig.session.beforeWrite = { if (it.url == SETTINGS) throw GrantException.Network() }
        rig.confirm()
        advanceTimeBy(1_501)
        assertNotNull(rig.deletion.failure)
        assertTrue(rig.state is AccountState.SignedIn)
        assertTrue(rig.graph.preferences.state.value is ViewerPreferencesState.Known)
        assertEquals(setOf(SETTINGS, PROFILE), rig.session.stored.keys)
        assertEquals(0, rig.session.signOuts)

        rig.session.beforeWrite = {}
        rig.session.writes.clear()
        rig.deletion.delete()
        runCurrent()
        assertEquals(listOf(SETTINGS, PROFILE).map { SentWrite(it, null) }, rig.session.writes)
        assertEquals(AccountState.SignedOut(), rig.state)
    }

    @Test
    fun aStatusOnItsWayIsStoredBeforeTheFilesAreListed() = onRig { rig ->
        val gate = CompletableDeferred<Unit>()
        rig.session.beforeWrite = { if (it.text != null) gate.await() }
        rig.composers.profile.status.set("away", indexedAt = 1)
        runCurrent()
        rig.session.reads.clear()
        rig.confirm()
        assertEquals(listOf(PROFILE), rig.session.writes.map { it.url })
        assertEquals("nothing is listed yet", emptyList<String>(), rig.session.reads)
        assertEquals(0, rig.deletion.progress)

        gate.complete(Unit)
        runCurrent()
        assertEquals(inOrder, rig.session.writes.drop(1))
        assertEquals(emptyMap<String, String>(), rig.session.stored)
    }

    /** A saved form and a first profile wait their turn in the same place: `ProfileWriteServiceTest`. */
    @Test
    fun aStatusAskedForMeanwhileIsNeverSent() = onRig { rig ->
        val gate = rig.holdDeletes()
        rig.confirm()
        rig.composers.profile.status.set("away", indexedAt = 1)
        runCurrent()
        assertEquals(listOf(SentWrite(POST, null)), rig.session.writes)

        gate.complete(Unit)
        runCurrent()
        assertEquals(inOrder, rig.session.writes)
        assertEquals(emptyMap<String, String>(), rig.session.stored)
    }

    /** At every return to the front the settings are read, and sent when the homeserver has none: as in the middle of a deletion. */
    @Test
    fun settingsAreNotSentAgainWhenTheAppReturnsDuringTheDeletion() = onRig { rig ->
        val gate = CompletableDeferred<Unit>()
        rig.session.beforeWrite = { if (it.url == PROFILE) gate.await() }
        rig.graph.preferences.set(ViewerSetting.BLURS_MODERATED, false)
        rig.confirm()
        assertFalse(SETTINGS in rig.session.stored)
        rig.graph.onReturn()
        advanceTimeBy(5_000)
        assertEquals(inOrder, rig.session.writes)

        gate.complete(Unit)
        advanceTimeBy(5_000)
        assertEquals(AccountState.SignedOut(), rig.state)
        assertEquals(inOrder, rig.session.writes)
        assertEquals(emptyMap<String, String>(), rig.session.stored)
    }

    /** The sheet these are asked for in can be closed at once, and then Settings opened. */
    @Test
    fun aCollectionOnItsWayIsStoredBeforeTheFilesAreListedAndTheOneAfterItIsNeverSent() = onRig { rig ->
        rig.storeCollection()
        val gate = CompletableDeferred<Unit>()
        rig.session.beforeWrite = { if (it.text != null) gate.await() }
        rig.put("one", "two")
        assertTrue(COLLECTION in rig.session.reads)
        rig.session.reads.clear()
        rig.confirm()
        assertEquals("nothing is listed yet", emptyList<String>(), rig.session.reads)
        val sent = rig.session.writes.single()

        gate.complete(Unit)
        runCurrent()
        assertEquals(AccountState.SignedOut(), rig.state)
        assertTrue("what was on its way goes too", SentWrite(sent.url, null) in rig.session.writes)
        assertEquals("nothing is stored after it", listOf(sent), rig.session.writes.filter { it.text != null })
        assertEquals(emptyMap<String, String>(), rig.session.stored)
    }

    @Test
    fun aCollectionAskedForMeanwhileIsNeverSent() = onRig { rig ->
        rig.storeCollection()
        val gate = rig.holdDeletes()
        rig.confirm()
        rig.put("one")
        assertEquals("not begun", 1, rig.session.writes.size)

        gate.complete(Unit)
        runCurrent()
        assertEquals(AccountState.SignedOut(), rig.state)
        assertTrue(rig.session.writes.all { it.text == null })
        assertEquals(emptyMap<String, String>(), rig.session.stored)
    }

    /** The homeserver takes the write and never answers. Of the three turns the settings' is taken last. */
    @Test
    fun aWriteThatIsNeverAnsweredEndsTheWaitAndLeavesNothingHeld() {
        val writes = listOf<TestScope.(Rig) -> Unit>(
            { it.composers.profile.status.set("away", indexedAt = 1) },
            { it.put("one") },
            { it.graph.preferences.set(ViewerSetting.BLURS_MODERATED, false) },
        )
        for ((n, write) in writes.withIndex()) onRig { rig ->
            rig.storeCollection()
            val gate = CompletableDeferred<Unit>()
            var isHung = false
            rig.session.beforeWrite = {
                if (!isHung) {
                    isHung = true
                    gate.await()
                }
            }
            write(rig)
            advanceTimeBy(601)
            assertEquals("on its way", 1, rig.session.writes.size)
            rig.session.reads.clear()
            rig.confirm()
            advanceTimeBy(AccountDeletionService.WAIT_LIMIT.inWholeMilliseconds - 1)
            assertEquals("still waiting", 0 to null, rig.deletion.progress to rig.deletion.failure)
            advanceTimeBy(2)
            assertNotNull(rig.deletion.failure)
            assertTrue("back at the question", rig.deletion.isOpen && !rig.deletion.isRunning)
            assertTrue(rig.state is AccountState.SignedIn)
            assertEquals("nothing was listed or deleted", emptyList<String>() to 1, rig.session.reads to rig.session.writes.size)
            if (n == 2) {
                rig.composers.profile.status.set("free", indexedAt = 1)
                rig.put("two")
                assertEquals("what it had is free again", 3, rig.session.writes.size)
            }

            gate.complete(Unit)
            runCurrent()
            rig.session.writes.clear()
            rig.deletion.delete()
            advanceTimeBy(5_000)
            assertEquals(AccountState.SignedOut(), rig.state)
            assertTrue(rig.session.writes.all { it.text == null })
            assertEquals(emptyMap<String, String>(), rig.session.stored)
        }
    }

    @Test
    fun onceTheOtherWriteHasEndedTheDeletionTakesAsLongAsItTakes() = onRig { rig ->
        val write = CompletableDeferred<Unit>()
        val deletes = CompletableDeferred<Unit>()
        rig.session.beforeWrite = { if (it.text != null) write.await() else deletes.await() }
        rig.composers.profile.status.set("away", indexedAt = 1)
        runCurrent()
        rig.confirm()
        advanceTimeBy(AccountDeletionService.WAIT_LIMIT.inWholeMilliseconds - 1_000)
        write.complete(Unit)
        advanceTimeBy(10 * AccountDeletionService.WAIT_LIMIT.inWholeMilliseconds)
        assertEquals("it has begun, and goes on", listOf(PROFILE, POST), rig.session.writes.map { it.url })
        assertTrue(rig.deletion.isRunning)
        assertNull(rig.deletion.failure)

        deletes.complete(Unit)
        runCurrent()
        assertEquals(AccountState.SignedOut(), rig.state)
        assertEquals(emptyMap<String, String>(), rig.session.stored)
    }

    @Test
    fun afterAFailureTheWritesThatWaitedGoOnAndARetryFindsThem() = onRig { rig ->
        rig.session.beforeWrite = { if (it.url == POST) throw GrantException.Network() }
        rig.confirm()
        rig.composers.profile.status.set("away", indexedAt = 1)
        advanceTimeBy(1_501)
        assertNotNull(rig.deletion.failure)
        assertTrue("away" in checkNotNull(rig.session.stored[PROFILE]))

        rig.session.beforeWrite = {}
        rig.deletion.delete()
        runCurrent()
        assertEquals(emptyMap<String, String>(), rig.session.stored)
    }

    @Test
    fun aSignOutWhileItRunsStopsItAndTheNextAccountIsLeftAlone() = onRig { rig ->
        val gate = rig.holdDeletes()
        rig.confirm()
        rig.graph.engine.signOut()
        runCurrent()
        assertEquals(AccountState.SignedOut(), rig.state)

        val next = rig.session(OTHER)
        next.stored += mapOf("pubky://$OTHER/pub/social/v1/profile.json" to "{}", "pubky://$OTHER/priv/app.pubky/v1/settings.json" to """{"updatedAt":1,"version":1}""")
        val kept = next.stored.toMap()
        rig.graph.engine.signIn(AuthSigner.RING)
        runCurrent()
        rig.client.flows.last().approveWith(next)
        runCurrent()
        assertEquals(OTHER, (rig.state as AccountState.SignedIn).login.owner)

        gate.complete(Unit)
        advanceTimeBy(5_000)
        assertEquals(1, rig.session.writes.size)
        assertEquals("still signed in", OTHER, (rig.state as AccountState.SignedIn).login.owner)
        assertEquals(kept, next.stored)
        assertEquals(emptyList<SentWrite>(), next.writes)
        assertNull(rig.deletion.failure)
    }

    @Test
    fun aGrantRefusedInTheMiddleEndsTheLoginAndTheDeletion() = onRig { rig ->
        rig.session.beforeWrite = { if (it.url == SETTINGS) throw GrantException.AuthRejected() }
        rig.confirm()
        advanceTimeBy(5_000)
        assertEquals(AccountState.SignedOut(), rig.state)
        assertEquals(inOrder.take(2), rig.session.writes)
        assertTrue(PROFILE in rig.session.stored)
        assertNull(rig.deletion.failure)
        assertFalse(rig.deletion.isRunning)
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "immediate={0}")
        fun dispatchers() = listOf(false, true)
    }
}
