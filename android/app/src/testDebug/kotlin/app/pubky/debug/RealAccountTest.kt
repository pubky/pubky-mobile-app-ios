package app.pubky.debug

import app.pubky.account.AccountGraph
import app.pubky.account.AccountState
import app.pubky.account.FakeClock
import app.pubky.account.FakeGrantClient
import app.pubky.account.FakeWallets
import app.pubky.account.ProfileMarkStore
import app.pubky.attachments.AttachmentScratch
import app.pubky.auth.AuthCallbackInbox
import app.pubky.auth.AuthSigner
import app.pubky.auth.WalletOpener
import app.pubky.compose.ComposerDraftStore
import app.pubky.migration.MigrationRecordStore
import app.pubky.migration.MigrationStage
import app.pubky.preferences.SavedPreferences
import app.pubky.preferences.ViewerPreferencesStore
import app.pubky.rustadapter.GrantException
import app.pubky.rustadapter.PublicReadException
import app.pubky.session.EncryptedPendingFlowStore
import app.pubky.session.EncryptedRecordFile
import app.pubky.session.EncryptedSessionStore
import app.pubky.session.FakeKeys
import app.pubky.session.FakeSession
import app.pubky.session.RecordPurpose
import app.pubky.session.SessionRead
import app.pubky.session.StoredSession
import app.pubky.session.testPendingFlow
import app.pubky.signup.EncryptedPendingInviteStore
import app.pubky.signup.HomegateService
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.time.Duration.Companion.seconds

/** How the debug build opens the real account beside the synthetic feed and the scripts, with fakes for all that is remote. */
@OptIn(ExperimentalCoroutinesApi::class)
class RealAccountTest {
    @get:Rule
    val disk = TemporaryFolder()
    private val marker get() = File(disk.root, "marker")
    private val keys = FakeKeys()

    /** A new process each time: only the disk is shared. */
    private fun launch(asked: String?, fromAdb: Boolean = false, vararg extras: String) = AccountLaunches(marker).choose(asked, fromAdb, extras.toSet())

    @Test
    fun aLaunchWithoutTheExtraOpensTheRealAccountOnceItWasAskedFor() {
        assertEquals(AccountLaunch.Feed(), launch(null))
        assertEquals(AccountLaunch.Real(), launch("real"))
        assertEquals(AccountLaunch.Real(), launch(null))
        assertEquals("again", AccountLaunch.Real(), launch(null))
        assertEquals(AccountLaunch.Real(signsOut = true), launch("realSignOut", fromAdb = true))
        assertEquals("the sign-out is not repeated", AccountLaunch.Real(), launch(null))
    }

    @Test
    fun askingForAnythingElseForgetsTheRealAccount() {
        val others = mapOf(
            "feed" to AccountLaunch.Feed(),
            "signIn" to AccountLaunch.Script(AccountScript.SIGN_IN),
            "other" to AccountLaunch.Feed(unknown = "other"),
            // Not from adb, so from any app.
            "realSignOut" to AccountLaunch.Feed(unknown = "realSignOut"),
        )
        for ((asked, shown) in others) {
            launch("real")
            assertEquals(shown, launch(asked))
            assertEquals("after $asked", AccountLaunch.Feed(), launch(null))
        }
    }

    /** What is scripted for the synthetic feed must not happen for real. */
    @Test
    fun anExtraForTheSyntheticFeedShowsItUnlessAnAccountIsAskedFor() {
        val write = ScriptedWrites.EXTRA
        for (extra in listOf(write, DebugPubkyApplication.EXTRA_FAIL_FIRST_PAGES, "pubky.synthetic.later")) {
            launch("real")
            assertEquals(extra, AccountLaunch.Feed(), launch(null, extras = arrayOf(extra)))
            assertEquals("as after feed", AccountLaunch.Feed(), launch(null))
        }
        launch("real")
        assertEquals("a callback, or any other extra", AccountLaunch.Real(), launch(null, extras = arrayOf("android.intent.extra.REFERRER")))
        assertEquals(AccountLaunch.Real(), launch("real", extras = arrayOf(write)))
        assertEquals("still remembered", AccountLaunch.Real(), launch(null))
        assertEquals(AccountLaunch.Script(AccountScript.SIGN_IN), launch("signIn", extras = arrayOf(write)))
    }

    @Test
    fun noScriptHasTheNameOfAnotherLaunch() {
        for (name in listOf(AccountLaunches.REAL, AccountLaunches.REAL_SIGN_OUT, AccountLaunches.FEED)) {
            assertEquals(null, AccountScript.named(name))
        }
    }

    /** The real account's records where [AccountGraph.on] keeps them, under the root and with the keys the scripts get too. */
    private inner class Records(io: CoroutineDispatcher) {
        private val session = File(disk.root, "session")
        val sessions = EncryptedSessionStore(EncryptedRecordFile(session, RecordPurpose.SESSION, keys, io))
        val flows = EncryptedPendingFlowStore(EncryptedRecordFile(session, RecordPurpose.PENDING_FLOW, keys, io))
        val invites = EncryptedPendingInviteStore(EncryptedRecordFile(session, RecordPurpose.PENDING_INVITE, keys, io))
        val migrations = MigrationRecordStore(File(disk.root, "migration"), io)
        val marks = ProfileMarkStore(File(disk.root, "profile-exists"), io)
        val preferences = ViewerPreferencesStore(File(disk.root, "viewer-preferences"), io)
    }

    private fun TestScope.io() = StandardTestDispatcher(testScheduler)

    private fun TestScope.graph(client: FakeGrantClient, scope: CoroutineScope): AccountGraph {
        val records = Records(io())
        return AccountGraph(
            scope = scope,
            client = client,
            sessions = records.sessions,
            pendingFlows = records.flows,
            invites = records.invites,
            homegate = HomegateService({ error("no test here signs up") }),
            wallets = WalletOpener(FakeWallets()),
            inbox = AuthCallbackInbox(),
            migrationRecords = records.migrations,
            profileMarks = records.marks,
            preferencesStore = records.preferences,
            drafts = ComposerDraftStore(File(disk.root, "composer-drafts"), io()),
            attachments = AttachmentScratch(File(disk.root, "attachments")),
            getPublic = { if (it.endsWith("profile.json")) "{}" else throw PublicReadException.NotFound() },
            clock = FakeClock { currentTime },
            ioDispatcher = io(),
        )
    }

    private fun files() = disk.root.walk().filter(File::isFile).associate { it.relativeTo(disk.root).path to it.readBytes().toList() }

    private suspend fun TestScope.playAndSignOut(script: AccountScript) {
        val scope = CoroutineScope(SupervisorJob() + io())
        val account = ScriptedAccount.under(disk.root, keys, script, scope, FakeClock { currentTime }, io())
        account.start(fresh = true)
        advanceTimeBy(10.seconds)
        assertTrue("${account.engine.state.value}", account.engine.state.value is AccountState.SignedIn)
        account.engine.signOut()
        advanceTimeBy(10.seconds)
        account.close()
    }

    @Test
    fun aScriptNeitherSeesNorDeletesTheRealRecords() = runTest {
        val records = Records(io())
        // The scripted viewer's own pubky, so that a file named for it would be found.
        val pubky = SyntheticNexus.VIEWER.id
        val real = StoredSession(pubky, "real-secret")
        records.sessions.write(real)
        records.flows.write(testPendingFlow)
        records.migrations.update(pubky) { it.migrated(1) }
        records.marks.mark(pubky)
        records.preferences.write(pubky, SavedPreferences(mutes = setOf("someone")))
        val before = files()
        assertEquals(5, before.size)

        val scope = CoroutineScope(SupervisorJob() + io())
        val signIn = ScriptedAccount.under(disk.root, keys, AccountScript.SIGN_IN, scope, FakeClock { currentTime }, io())
        signIn.start(fresh = false)
        advanceTimeBy(10.seconds)
        assertEquals("it finds no session", AccountState.SignedOut(), signIn.engine.state.value)
        signIn.close()

        playAndSignOut(AccountScript.SIGNED_IN)
        assertEquals(before, files())
        assertEquals("its key is there too", SessionRead.Supported(real), records.sessions.read())
    }

    @Test
    fun theRealAccountNeitherSeesNorDeletesAScriptsRecords() = runTest {
        val scripted = CoroutineScope(SupervisorJob() + io())
        val script = ScriptedAccount.under(disk.root, keys, AccountScript.SIGNED_IN, scripted, FakeClock { currentTime }, io())
        script.start(fresh = true)
        advanceTimeBy(10.seconds)
        script.close()
        val before = files()
        val keysBefore = keys.keys.keys.toSet()
        assertTrue(before.isNotEmpty() && keysBefore.isNotEmpty())

        val scope = CoroutineScope(SupervisorJob() + io())
        val client = FakeGrantClient()
        val graph = graph(client, scope)
        graph.engine.start()
        runCurrent()
        assertEquals(AccountState.SignedOut(), graph.engine.state.value)
        assertEquals(emptyList<String>(), client.restoredSecrets)
        graph.engine.signIn(AuthSigner.RING)
        runCurrent()
        client.flows.last().approveWith(FakeSession())
        runCurrent()
        assertTrue(graph.engine.state.value is AccountState.SignedIn)
        graph.engine.signOut()
        runCurrent()
        scope.cancel()
        assertEquals(before, files())
        assertEquals(keysBefore, keys.keys.keys)
    }

    @Test
    fun aLaunchThatSignsOutWaitsForTheRestoreAndLeavesNoRecord() = runTest {
        for (case in listOf("online", "offline", "to migrate")) {
            Records(io()).sessions.write(StoredSession("synthetic-pubky", "real-secret"))
            val scope = CoroutineScope(SupervisorJob() + io())
            val client = FakeGrantClient()
            if (case == "offline") client.restoreFailure = GrantException.Network()
            if (case == "to migrate") {
                client.restored = { secret ->
                    FakeSession(secret = secret).apply {
                        flag = { null }
                        legacyData = { true }
                    }
                }
            }
            val graph = graph(client, scope)
            val seen = mutableListOf<AccountState>()
            scope.launch { graph.engine.state.collect(seen::add) }
            graph.engine.start()
            scope.launch { graph.engine.signOutOnceSettled() }
            runCurrent()
            assertEquals(case, AccountState.SignedOut(), graph.engine.state.value)
            if (case == "to migrate") assertTrue(seen.any { (it as? AccountState.Migrating)?.stage == MigrationStage.Confirm })
            assertEquals(case, SessionRead.Absent, Records(io()).sessions.read())
            scope.cancel()
        }
    }
}
