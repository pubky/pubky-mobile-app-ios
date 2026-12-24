package app.pubky.testnet

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.R
import app.pubky.account.AccountGraph
import app.pubky.account.AccountState
import app.pubky.account.ProfileMarkStore
import app.pubky.account.RealAccount
import app.pubky.account.RestoreFailure
import app.pubky.account.SignInNotice
import app.pubky.attachments.AttachmentUploadService
import app.pubky.attachments.PickOrigin
import app.pubky.attachments.PreparedAttachment
import app.pubky.attachments.TestPictures
import app.pubky.attachments.TestProvider
import app.pubky.auth.AuthCallbackInbox
import app.pubky.auth.AuthCallbackKind
import app.pubky.auth.AuthCallbackLinks
import app.pubky.auth.AuthSigner
import app.pubky.auth.RingErrorCode
import app.pubky.auth.SignInPolicy
import app.pubky.auth.WalletOpener
import app.pubky.auth.WalletPlatform
import app.pubky.compose.ComposeContext
import app.pubky.compose.ComposeFailure
import app.pubky.compose.ComposerDraftStore
import app.pubky.compose.ComposerModel
import app.pubky.compose.ComposerModel.Phase
import app.pubky.compose.PostWriteService
import app.pubky.compose.PreparedPost
import app.pubky.compose.TagOutcome
import app.pubky.compose.WriteException
import app.pubky.home.LoadPhase
import app.pubky.migration.MigrationRecord
import app.pubky.migration.MigrationRecordStore
import app.pubky.migration.MigrationStage
import app.pubky.nexus.CrateV1MediaNames
import app.pubky.nexus.FeedFilter
import app.pubky.nexus.NexusCache
import app.pubky.nexus.NexusClient
import app.pubky.nexus.NexusConfiguration
import app.pubky.nexus.NexusEndpoints
import app.pubky.nexus.NexusException
import app.pubky.nexus.NexusRepository
import app.pubky.nexus.NexusTag
import app.pubky.nexus.SocialUri
import app.pubky.nexus.SocialUri.PostRef
import app.pubky.nexus.TimelinePost
import app.pubky.notifications.LastReadStore
import app.pubky.onboarding.Onboarding
import app.pubky.onboarding.OnboardingNotice
import app.pubky.onboarding.SuggestionsModel
import app.pubky.preferences.SavedPreferences
import app.pubky.preferences.ViewerPreferencesState
import app.pubky.preferences.ViewerPreferencesStore
import app.pubky.preferences.ViewerSetting
import app.pubky.preferences.ViewerSettings
import app.pubky.rustadapter.GrantException
import app.pubky.rustadapter.GrantSession
import app.pubky.rustadapter.MigrationStep
import app.pubky.rustadapter.PublicReads
import app.pubky.rustadapter.RustGrantClient
import app.pubky.rustadapter.RustLegacyFileAddresses
import app.pubky.rustadapter.RustMediaFiles
import app.pubky.rustadapter.RustSocialObjects
import app.pubky.rustadapter.SignInRequest
import app.pubky.search.RecentSearchStore
import app.pubky.session.EncryptedPendingFlowStore
import app.pubky.session.EncryptedSessionStore
import app.pubky.session.PendingFlowRead
import app.pubky.session.PendingFlowRecord
import app.pubky.session.SessionHolder
import app.pubky.session.SessionLogin
import app.pubky.session.SessionRead
import app.pubky.session.StoredSession
import app.pubky.signup.EncryptedPendingInviteStore
import app.pubky.signup.PendingInvite
import app.pubky.signup.PendingInviteRead
import app.pubky.social.TagFailure
import app.pubky.social.TagTarget
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.KeyStore
import java.util.Collections
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The real account as the app runs it, [AccountGraph.on] with [RealAccount]'s feed, against a real homeserver that exists only for
 * the run: the engine, the encrypted stores, the Keystore, the holder, the preferences, the feed, the composers, the drafts,
 * [RustGrantClient] and the crate. Two things are stand-ins: the wallet, whose link goes to the testnet's signer, and Nexus ([TestnetNexus]).
 * [TestnetWire] sees what is written and can keep the homeserver's answers from the app.
 *
 * Each method is one process: `scripts/ci-android-emulator.sh testnet` runs them one by one, in an order its table gives, under
 * [TestnetRunner]. A method that restores goes on from what the one before it left on the device. Under the ordinary runner they
 * are skipped.
 */
@RunWith(AndroidJUnit4::class)
class TestnetAccountTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
    private val runner by lazy { InstrumentationRegistry.getInstrumentation() as TestnetRunner }

    /** What the app asked a wallet to open. */
    private val opened = Channel<String>(Channel.UNLIMITED)
    private val wallet = object : WalletPlatform {
        override fun isInstalled(packageName: String) = true
        override fun handles(packageName: String, link: String) = true
        override fun open(link: String, packageName: String?) = opened.trySend(link).isSuccess
    }

    private val inbox = AuthCallbackInbox()

    private val homeserver = TestnetHomeserver()
    private val nexus by lazy { TestnetNexus(File(context.filesDir, "testnet-nexus.json"), homeserver) }
    private val wire = TestnetWire()

    /** All that the account and its feed do runs in children of it. Never cancelled: the process ends with the method. */
    private val accountJob = SupervisorJob()

    // As RealAccount.start builds it.
    private val graph by lazy {
        AccountGraph.on(
            context,
            CoroutineScope(accountJob + Dispatchers.Main.immediate),
            inbox,
            PublicReads(),
            WalletOpener(wallet),
            SignInPolicy(relay = runner.inbox),
            wire,
        ).also { it.feed = RealAccount(context, nexus.transport).feed(it.composers(RustSocialObjects)) }
    }
    private val engine get() = graph.engine

    // Stores of the test's own, which only read.
    private val sessions = EncryptedSessionStore(context)
    private val pendingFlows = EncryptedPendingFlowStore(context)

    @Before
    fun onlyAgainstATestnet() {
        assumeTrue("needs the testnet runner", InstrumentationRegistry.getInstrumentation() is TestnetRunner)
        // An address reserved for documentation: with no network but loopback there is no way to it, and an error at once.
        val refusal = try {
            Socket().use { it.connect(InetSocketAddress(InetAddress.getByName("192.0.2.1"), 9), 2_000) }
            null
        } catch (error: IOException) {
            error
        }
        assertTrue("the device has a network: $refusal", refusal != null && refusal !is SocketTimeoutException)
    }

    // Sign-in, kill, restore

    @Test
    fun signIn() = step {
        val account = newAccount()
        start()
        state<AccountState.SignedOut>()

        onMain { engine.signIn(AuthSigner.RING) }
        val waiting = state<AccountState.WaitingForWallet>()
        val link = openedLink()
        assertEquals(AccountState.WaitingForWallet(waiting.attempt, AuthSigner.RING, finishing = false), engine.state.value)
        val pending = pending()!!
        assertEquals(waiting.attempt, pending.attemptId)
        assertTrue("the record holds the wallet's link", link == pending.authorizationUrl)

        ask("approve $link")
        assertEquals(account.pubky, state<AccountState.SignedIn>(SIGN_IN_TIMEOUT).login.owner)
        assertPreferencesSaved(account)
        assertAllRecords(account)
        eventually("the pending sign-in is gone", ::nothingPending)
        assertEquals("1", ask("grants"))
    }

    @Test
    fun restoreAfterKill() = step {
        val account = currentAccount()
        val before = assertAllRecords(account)
        val mints = mints()

        start()
        assertEquals(account.pubky, state<AccountState.SignedIn>().login.owner)
        assertPreferencesSaved(account)
        assertTrue("no wallet was asked", opened.tryReceive().isFailure)
        assertEquals("one bearer, for the restore", mints + 1, mints())
        assertEquals(before, records(account))
        assertEquals("1", ask("grants"))
    }

    // An update: `scripts/ci-android-emulator.sh upgrade` installs another version of the app over this one between two steps

    /** The version that signed in fills every store. */
    @Test
    fun fillsEveryStore() = step {
        val me = currentAccount().pubky
        assertEquals("nothing has filled them yet", emptyList<Long>(), writers())
        val screens = signedIn(me)
        fillStores(screens)
    }

    /**
     * A newer version finds all that the ones before it left, first with stores that nothing else has used yet, then as the app: the account is
     * back without a wallet, and what was not sent is sent. Then it leaves the same of its own, for the version after it.
     */
    @Test
    fun findsWhatTheVersionBeforeLeft() = step {
        val account = currentAccount()
        val me = account.pubky
        val earlier = writers()
        val last = earlier.last()
        assertTrue("version $version is no update of $last", version > last)

        val before = assertAllRecords(account)
        val saved = before.preferences!!
        val switchedOff = earlier.indices.map(::switchOf)
        assertEquals("the switches", switchedOff.toSet(), saved.settings!!.notificationsOff)
        assertFalse("another setting", saved.settings.blursModerated)
        assertEquals("the change that was not sent", mapOf(switchedOff.last() to false), saved.unsent)
        assertTrue("the mutes", saved.mutes == setOf(account.muted))
        assertEquals("the searches", earlier.reversed().map(::searchOf), RecentSearchStore(context).of(me).run { load(); terms.value })
        assertEquals("the read mark", readMarkOf(last), LastReadStore(context).of(me).read())
        // Prints as redacted.
        assertEquals("the invite", PendingInviteRead.Found(inviteOf(last)), EncryptedPendingInviteStore(context).read())
        assertEquals("the draft", replyOf(last), draft(me)?.text)
        assertEquals("the cached posts", earlier.reversed().map(::postOf), cachedHome(me))

        val mints = mints()
        val screens = signedIn(me)
        assertTrue("no wallet was asked", opened.tryReceive().isFailure)
        assertEquals("one bearer, for the restore", mints + 1, mints())
        assertEquals("1", ask("grants"))
        assertEquals("all but the preferences", before.copy(preferences = null), records(account).copy(preferences = null))
        assertEquals("the invite of someone signed in", PendingInviteRead.Absent, EncryptedPendingInviteStore(context).read())

        eventually("the change is sent") { ViewerPreferencesStore(context).read(me)?.unsent?.isEmpty() == true }
        val sent = wire.writes.toList().last { it.url.endsWith("/settings.json") }
        assertEquals("the switches the homeserver has", switchedOff.toSet(), ViewerSettings.parse(sent.text!!)!!.notificationsOff)

        onMain { screens.home.refresh() }
        assertEquals(earlier.reversed().map(::postOf), onMain { screens.home.shown.map { it.details.content } })
        onMain { screens.composers.restore() }
        eventually("the draft is open") { onMain { screens.composers.open } != null }
        val reply = onMain { screens.composers.open!! }
        assertEquals(replyOf(last), onMain { reply.textField.text.toString() })
        val parent = (reply.context as ComposeContext.Reply).parent
        // By the homeserver, which knows nothing of the draft.
        val answered = homeserver.posts(me).values.single { homeserver.post(it.last()).content == postOf(last) }.single().substringBeforeLast('/')
        assertEquals("the post it answers", answered to compositeId(answered), parent.details.uri to parent.id)
        assertEquals(postOf(last), parent.details.content)
        assertEquals(Phase.Published, reply.send())
        val written = wire.posts.single()
        assertEquals("the bytes on the homeserver", written.text, homeserver.text(written.url))
        assertEquals(answered, homeserver.post(written.url).parent)
        eventually("the draft is gone") { draft(me) == null }

        fillStores(screens)
    }

    /**
     * Something of this version in each store, by the app's own code. The engine lets no invite be with a session, so that one is put there by its
     * store alone, as the read mark is, which the app moves with the notifications Nexus has.
     */
    private suspend fun fillStores(screens: TestnetScreens) {
        val me = screens.feed.reader.viewer
        val switch = switchOf(writers().size)
        val post = screens.publish(postOf(version)) { composers.start(ComposeContext.Post) }
        nexus.catchUp(me)
        onMain { screens.home.refresh() }
        onMain { graph.recentSearches!!.of(me).remember(searchOf(version)) }
        LastReadStore(context).of(me).write(readMarkOf(version))
        EncryptedPendingInviteStore(context).write(inviteOf(version))
        screens.compose(replyOf(version)) { actions.reply(home.card(post)) }
        screens.leaveApp(replyOf(version))

        // The homeserver is out of reach, and this process does not try again.
        eventually("the preferences are known") { (graph.preferences.state.value as? ViewerPreferencesState.Known)?.isFresh == true }
        offline {
            onMain { graph.preferences.set(switch, false) }
            eventually("the change was not sent") { graph.preferences.failure.value != null }
        }
        eventually("the change is saved") { ViewerPreferencesStore(context).read(me)?.unsent == mapOf(switch to false) }
        writersFile.appendText("$version\n")
    }

    /** Of the build that runs, which is the shrunk one: its tests are in it. */
    private val version: Long by lazy { context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode }

    /** The versions that have filled the stores, the first one first. The test's own file. */
    private fun writers(): List<Long> = if (writersFile.exists()) writersFile.readLines().map(String::toLong) else emptyList()

    private val writersFile by lazy { File(context.filesDir, "versions-that-wrote") }

    private fun postOf(version: Long) = "Synthetic, from version $version"
    private fun replyOf(version: Long) = "Synthetic, not sent by version $version"
    private fun searchOf(version: Long) = "synthetic $version"
    private fun readMarkOf(version: Long) = 1_790_000_000_000 + version
    private fun inviteOf(version: Long) = PendingInvite("synthetic homeserver", "synthetic code $version", savedAt = version)

    /** The switch the [n]th version to fill the stores turns off, and all after it find off. */
    private fun switchOf(n: Int): ViewerSetting = ViewerSetting.notifications[n]

    /**
     * The first page of Home as the cache's files have it, before the app has a cache of its own: there may be one only. Activated as the app
     * does it: files without the record of flagged people are wiped then, and the app would fetch the page again as if nothing had been lost.
     */
    private suspend fun cachedHome(pubky: String): List<String> {
        val cache = NexusCache(File(context.cacheDir, NexusCache.DIRECTORY_NAME))
        // Otherwise the activation would wipe them.
        assertTrue("the cache is the account's, in this version's format", cache.isOwnedBy(pubky))
        val production = NexusConfiguration.PRODUCTION
        val repository =
            NexusRepository(NexusClient(nexus.transport), NexusEndpoints(production), CrateV1MediaNames, cache, moderationRules = production.moderation)
        repository.activate(pubky)
        return repository.cachedTimeline(FeedFilter(), pubky).valueOrNull?.posts.orEmpty().map { it.details.content }
    }

    // Migration

    /**
     * An account with something under the old paths. The app asks first; then the crate copies, and tells Kotlin of each step on a thread of
     * its own.
     */
    @Test
    fun migratesOldData() = step {
        val account = newAccount()
        val (old, v1) = directories(account.pubky)
        val follow = "${old}follows/${account.muted}"
        val post = "${old}posts/0035Q4D3H1SF0"
        signInPastTheApp().use {
            it.putText(follow, """{"created_at":1700000000000}""")
            it.putText(post, """{"content":"Synthetic, old","kind":"short"}""")
        }
        start()
        state<AccountState.SignedOut>()
        // Unconfined, so that no stage is passed over: each is set on the main thread, where this then runs.
        val stages = Collections.synchronizedList(mutableListOf<MigrationStage>())
        val watching = launch(Dispatchers.Unconfined) {
            engine.state.collect { state -> (state as? AccountState.Migrating)?.let { stages += it.stage } }
        }

        approveSignIn()
        val asked = withTimeoutOrNull(SIGN_IN_TIMEOUT) { engine.state.first { it == AccountState.Migrating(account.pubky, MigrationStage.Confirm) } }
        assertNotNull("the user is asked: ${engine.state.value}", asked)
        assertEquals("nothing is copied yet", null, homeserver.text("${v1}follows/${account.muted}.json"))
        onMain { engine.startMigration() }
        assertEquals(account.pubky, state<AccountState.SignedIn>(SIGN_IN_TIMEOUT).login.owner)
        watching.cancel()

        val reported = synchronized(stages) { stages.filterIsInstance<MigrationStage.Running>().map { it.progress } }
        assertTrue("the crate's steps reached the app: $reported", reported.any { it.step != MigrationStep.CHECKING && it.total > 0 })
        assertNotNull("the follow is copied", homeserver.text("${v1}follows/${account.muted}.json"))
        val copied = wire.listPastTheApp(listOf("${v1}posts/")).map { homeserver.text(it) }
        assertEquals("and the post", listOf("Synthetic, old"), copied.map { JSONObject(it!!).getString("content") })
        for (url in listOf(follow, post)) assertNotNull("the old data stays", homeserver.text(url))
        assertPreferencesSaved(account)
        assertAllRecords(account)
    }

    // The homeserver out of reach

    @Test
    fun offlineThenRetry() = step {
        val account = currentAccount()
        val before = assertAllRecords(account)
        val mints = mints()

        ask("offline")
        try {
            start()
            val failed = state<AccountState.RestoreFailed>()
            assertEquals(RestoreFailure.HOMESERVER_UNREACHABLE, failed.reason)
            // While it still says so, and not after the retry, which would write some of them again.
            assertEquals(before, records(account))
            assertEquals(failed, engine.state.value)
        } finally {
            ask("online")
        }

        onMain { graph.retry() }
        assertEquals(account.pubky, state<AccountState.SignedIn>().login.owner)
        assertPreferencesSaved(account)
        assertEquals(before, records(account))
        assertEquals("one bearer, for the retry", mints + 1, mints())
        assertEquals("1", ask("grants"))
    }

    // Refresh

    @Test
    fun concurrentRefresh() = step {
        val account = currentAccount()
        val holder = SessionHolder()
        val login = holder.install(RustGrantClient().restoreSession(session()!!.sessionSecret))
        val url = "pubky://${account.pubky}/priv/app.pubky/v1/settings.json"
        assertEquals(SETTINGS, holder.perform(login) { it.getText(url) })

        val mints = mints()
        // The homeserver keeps every read waiting, and forgets the bearer only once two of them wait together: were the reads
        // sent one after another, "expire" would fail.
        ask("hold")
        val reads = List(CONCURRENT_READS) { async(Dispatchers.Default) { holder.perform(login) { it.getText(url) } } }
        assertEquals("the homeserver forgot the one bearer", "1", ask("expire"))
        assertEquals(List(CONCURRENT_READS) { SETTINGS }, reads.awaitAll())
        assertEquals("one new bearer for all of them", mints + 1, mints())
        assertTrue(holder.isCurrent(login))
    }

    // Writes: the write service, which no build has, over the session the sign-in saved

    @Test
    fun publishAndReply() = step {
        val writer = writer()
        val post = writer.service.prepare("Synthetic #pubky", explicitTags = listOf("Art"))
        assertEquals(TagOutcome(listOf("art", "pubky"), emptyList()), writer.service.publishAndTag(post))
        val reply = writer.service.prepare("Synthetic reply", parent = PostRef(writer.login.owner, post.version.id))
        writer.service.publish(reply)

        assertEquals(post.version.url, reply.parentUrl)
        writer.assertStored(post)
        writer.assertStored(reply)
        val tags = writer.list("pubky://${writer.login.owner}/pub/social/v1/tags/").map { writer.read(it)!! }
        assertEquals("one file per tag", 2, tags.size)
        assertEquals(
            setOf("art", "pubky").map { post.version.url to it }.toSet(),
            tags.map { JSONObject(it) }.map { it.getString("uri") to it.getString("label") }.toSet(),
        )
    }

    @Test
    fun lostAnswerThenRetry() = step {
        val writer = writer(losesAnswers = 1)
        val before = writer.list(writer.posts)
        val post = writer.service.prepare("Synthetic, sent twice")
        try {
            writer.service.publish(post)
            fail("the answer was not lost")
        } catch (_: WriteException.TryAgain) {
            writer.assertStored(post)
        }
        writer.service.publish(post)
        writer.assertStored(post)
        assertEquals("one post more", before.toSet() + post.version.versionUrl, writer.list(writer.posts).toSet())
    }

    @Test
    fun editKeepsTheRest() = step {
        val writer = writer()
        val first = writer.service.prepare("Caption")
        // As another client may have written it: with a file, and with a member this app does not know.
        val file = "pubky://${writer.login.owner}/pub/social/v1/files/1SVY3CGK7BZWH83QEPR6E3NXN4.png"
        fun stored(content: String) =
            """{"content":"$content","kind":"image","parent":null,"embed":null,"attachments":[{"uri":"$file","alt":"é"}],"client_ext":[1]}"""
        writer.holder.perform(writer.login) { it.putText(first.version.versionUrl, stored("Caption")) }

        val edit = writer.service.prepareEdit(PostRef(writer.login.owner, first.version.id), "Edited")
        writer.service.publish(edit)
        assertEquals(stored("Edited"), writer.read(edit.version.versionUrl))
        assertEquals("the version before it stays", stored("Caption"), writer.read(first.version.versionUrl))
        assertEquals(first.version.url, edit.version.url)
        assertEquals(setOf(first.version.versionUrl, edit.version.versionUrl), writer.list("${first.version.url}/").toSet())
    }

    @Test
    fun deleteLeavesNothing() = step {
        val writer = writer()
        val before = writer.list(writer.posts)
        val post = writer.service.prepare("Synthetic, soon gone")
        writer.service.publish(post)
        val ref = PostRef(writer.login.owner, post.version.id)
        writer.service.publish(writer.service.prepareEdit(ref, "Synthetic, edited first"))
        assertEquals(2, writer.list("${post.version.url}/").size)

        writer.service.delete(ref.id)
        assertEquals(emptyList<String>(), writer.list("${post.version.url}/"))
        assertEquals("the other posts stay", before, writer.list(writer.posts))
        // As after a lost answer: what is gone is no failure.
        writer.service.delete(ref.id)

        // Nor do the attachments of a post that was refused, unless they were there before it.
        val file = File.createTempFile("synthetic", null, context.cacheDir).apply { writeText("Synthetic, soon gone") }
        try {
            val uploads = AttachmentUploadService(writer.holder, writer.login, RustMediaFiles)
            val described = uploads.describe(listOf(PreparedAttachment(file, "synthetic.png", "image/png", file.length())))
            val url = described.single().url
            val first = uploads.upload(described)
            assertEquals(file.readText(), writer.read(url))
            val second = uploads.upload(described)
            assertEquals(listOf(true, false), (first + second).map { it.wasAbsent })
            assertEquals(emptySet<String>(), uploads.rollback(second))
            assertEquals(file.readText(), writer.read(url))
            // The second time it is a 404.
            repeat(2) { assertEquals(setOf(url), uploads.rollback(first)) }
            assertEquals(null, writer.read(url))
        } finally {
            file.delete()
        }
    }

    /** The write service as the login the device has saved. The first [losesAnswers] PUTs are stored, but seem to fail. */
    private suspend fun writer(losesAnswers: Int = 0): Writer {
        val session = RustGrantClient().restoreSession(session()!!.sessionSecret)
        var left = losesAnswers
        val holder = SessionHolder()
        val login = holder.install(object : GrantSession by session {
            override suspend fun putText(url: String, text: String) {
                session.putText(url, text)
                if (left-- > 0) throw GrantException.Network()
            }
        })
        return Writer(holder, login)
    }

    private class Writer(val holder: SessionHolder, val login: SessionLogin) {
        val service = PostWriteService(holder, login, RustSocialObjects)
        val posts = "pubky://${login.owner}/pub/social/v1/posts/"

        suspend fun read(url: String): String? = holder.perform(login) { it.getText(url) }
        suspend fun list(directory: String): List<String> = holder.perform(login) { it.listAll(directory) }
        suspend fun assertStored(post: PreparedPost) = assertEquals(post.version.json, read(post.version.versionUrl))
    }

    // Refusals

    @Test
    fun revokedWhileSignedIn() = step {
        val account = currentAccount()
        start()
        state<AccountState.SignedIn>()
        // Nothing is being read any more, so the next read is one that starts after the revocation.
        assertPreferencesSaved(account)
        val before = assertAllRecords(account)

        assertEquals("1", ask("revoke"))
        onMain { graph.onReturn() }
        assertEquals(AccountState.SignedOut(), state<AccountState.SignedOut>())
        assertSessionRefused(account, before)
    }

    @Test
    fun revokedWhileDead() = step {
        val account = currentAccount()
        val before = assertAllRecords(account)
        assertEquals("1", ask("revoke"))

        start()
        assertEquals(AccountState.SignedOut(), state<AccountState.SignedOut>())
        assertSessionRefused(account, before)
    }

    /** The login has ended and its session is deleted; what the engine keeps for the same account's next sign-in is there. */
    private suspend fun assertSessionRefused(account: Account, before: Records) {
        eventually("the session is gone") { sessions.read() == SessionRead.Absent && aliases(SESSION_KEYS).isEmpty() }
        assertEquals(before.copy(session = null), records(account))
    }

    @Test
    fun signerRefuses() = step {
        newAccount()
        start()
        state<AccountState.SignedOut>()

        onMain { engine.signIn(AuthSigner.RING) }
        val cancelLink = Uri.parse(openedLink()).getQueryParameter("x-cancel")!!
        state<AccountState.WaitingForWallet>()
        returnFromWallet(cancelLink)
        assertEquals(AccountState.SignedOut(SignInNotice.Cancelled), state<AccountState.SignedOut>())
        assertNothingPending()

        onMain { engine.signIn(AuthSigner.RING) }
        val errorLink = Uri.parse(openedLink()).getQueryParameter("x-error")!!
        state<AccountState.WaitingForWallet>()
        returnFromWallet("$errorLink&errorCode=AUTH_FAILED&errorMessage=synthetic")
        assertEquals(
            AccountState.SignedOut(SignInNotice.WalletDeclined(RingErrorCode.AUTH_FAILED)),
            state<AccountState.SignedOut>(),
        )
        assertNothingPending()
        assertEquals("0", ask("grants"))
    }

    private suspend fun assertNothingPending() {
        assertTrue("nothing is left of the pending sign-in", nothingPending())
        assertEquals(emptyList<String>(), aliases("app.pubky."))
        assertEquals(SessionRead.Absent, sessions.read())
    }

    /** What the activity does with the intent a wallet returns by. */
    private suspend fun returnFromWallet(link: String) = onMain { inbox.onNewIntent(Intent(Intent.ACTION_VIEW, Uri.parse(link))) }

    // A sign-in the app is killed during

    @Test
    fun pendingBeforeKill() = step {
        newAccount()
        start()
        state<AccountState.SignedOut>()
        onMain { engine.signIn(AuthSigner.RING) }
        val waiting = state<AccountState.WaitingForWallet>()
        val link = openedLink()
        val pending = pending()!!
        assertEquals(waiting.attempt, pending.attemptId)
        // Compared without assertEquals, which would print them.
        assertTrue("the record holds the wallet's link", link == pending.authorizationUrl)
    }

    @Test
    fun approvedAfterKill() = step {
        val account = currentAccount()
        val pending = pending()!!
        assertEquals(SessionRead.Absent, sessions.read())

        start()
        val waiting = state<AccountState.WaitingForWallet>()
        assertEquals(AccountState.WaitingForWallet(pending.attemptId, signer = null, finishing = true), waiting)
        assertEquals("0", ask("grants"))

        ask("approve ${pending.authorizationUrl}")
        assertEquals(account.pubky, state<AccountState.SignedIn>(SIGN_IN_TIMEOUT).login.owner)
        assertPreferencesSaved(account)
        assertAllRecords(account)
        eventually("the pending sign-in is gone", ::nothingPending)
        assertTrue("no wallet was asked", opened.tryReceive().isFailure)
        assertEquals("1", ask("grants"))
    }

    // Sign-out

    @Test
    fun signOut() = step {
        val account = currentAccount()
        start()
        state<AccountState.SignedIn>()
        assertPreferencesSaved(account)
        val secret = assertAllRecords(account).session!!.sessionSecret
        assertEquals("1", ask("grants"))

        onMain { engine.signOut() }
        assertEquals(AccountState.SignedOut(), state<AccountState.SignedOut>())
        eventually("the homeserver ended the grant") { ask("grants") == "0" }
        eventually("the device's records are gone") { files().isEmpty() }
        eventually("their keys are gone") { aliases("app.pubky.").isEmpty() }
        try {
            RustGrantClient().restoreSession(secret).close()
            fail("the old session still restores")
        } catch (_: GrantException.AuthRejected) {
            // Ended at the homeserver.
        }
    }

    // The account's deletion

    /**
     * An account with something in each of the four directories deletes itself. The homeserver goes away in the middle and is back for the second
     * try. Another account on the same homeserver keeps every byte, and the key still signs in.
     */
    @Test
    fun deleteAccount() = step {
        val other = newAccount().pubky
        val theirs = signInPastTheApp()
        assertEquals(other, theirs.pubky)
        for (tree in directories(other)) theirs.putText("${tree}synthetic/kept.json", """{"kept":"é"}""")
        val before = theirs.contents()
        assertEquals("the testnet's three and these", 7, before.size)

        val me = newAccount().pubky
        start()
        state<AccountState.SignedOut>()
        val screens = signInAs(me)
        onMain { screens.home.refresh() }
        val post = screens.publish("Synthetic, soon gone #gone") { composers.start(ComposeContext.Post) }
        screens.publish("Synthetic answer, soon gone") { actions.reply(home.card(post)) }
        val withFiles = screens.compose(WITH_FILES) { composers.start(ComposeContext.Post) }
        withFiles.attach(photo(Color.RED), DOCUMENT)
        assertEquals(Phase.Published, withFiles.send())
        val bookmarks = onMain { screens.composers.bookmarks!!.also { it.toggle(screens.home.card(post)) } }
        eventually("the bookmark is stored") { onMain { !bookmarks.isPending(screens.home.card(post)) } }
        val (legacy, v1, private, own) = directories(me)
        wire.putPastTheApp("${legacy}posts/0035Q4D3H1SA0", "{}")
        wire.putPastTheApp("${legacy}profile.json", """{"name":"Old"}""")
        wire.putPastTheApp("${own}last_read.json", """{"timestamp":1}""")
        wire.putPastTheApp("${private}feeds/synthetic.json", "{}")
        val stored = wire.listPastTheApp(directories(me))
        for (part in listOf("${v1}posts/", "${v1}tags/", "${v1}files/", "${v1}profile.json", "${private}bookmarks/", "${private}feeds/", "${private}mutes/", "${own}settings.json")) {
            assertTrue(part.removePrefix("pubky://$me"), stored.any { it.startsWith(part) })
        }

        fun deletes() = synchronized(wire.writes) { wire.writes.filter { it.text == null && !it.isFile }.map { it.url } }
        wire.writes.clear()
        wire.onAnswer = { if (deletes().size == 3) ask("offline") }
        val deletion = screens.composers.accountDeletion!!
        try {
            onMain {
                deletion.open()
                deletion.delete()
            }
            eventually("the deletion has failed") { onMain { deletion.failure } != null }
        } finally {
            wire.onAnswer = {}
            ask("online")
        }
        assertEquals("still signed in", me, state<AccountState.SignedIn>().login.owner)
        val gone = deletes().take(3)
        assertEquals("the last ones by address go first", stored.filterNot { it.endsWith("/profile.json") }.sortedDescending().take(3), gone)
        assertEquals("and nothing else went", stored.toSet() - gone.toSet(), wire.listPastTheApp(directories(me)).toSet())

        wire.writes.clear()
        onMain { deletion.delete() }
        assertEquals(AccountState.SignedOut(), state<AccountState.SignedOut>())
        assertEquals("the profile last", listOf("${legacy}profile.json", "${v1}profile.json"), deletes().takeLast(2))
        assertEquals("each once, and only what was left", stored.toSet() - gone.toSet() to stored.size - 3, deletes().toSet() to deletes().size)
        eventually("the homeserver ended the grant") { ask("grants") == "0" }
        eventually("the device's records are gone") { files().isEmpty() && drafts().isEmpty() }

        val again = signInPastTheApp()
        assertEquals("the key still signs in", me, again.pubky)
        assertEquals("all four are empty", emptyMap<String, String?>(), again.contents())
        assertEquals("the other account's are as they were", before, theirs.contents())

        // In the app it is an account without a profile, which it asks for one.
        approveSignIn()
        onboarding(me, SIGN_IN_TIMEOUT)
    }

    /** A session of its own for the current account, with the app's grant. The app knows nothing of it. */
    private suspend fun signInPastTheApp(): GrantSession {
        val policy = SignInPolicy(relay = runner.inbox)
        val attempt = UUID.randomUUID()
        fun link(kind: AuthCallbackKind) = AuthCallbackLinks.link(kind, attempt)
        val flow = RustGrantClient().startSignIn(
            SignInRequest(policy.capabilities, policy.clientId, policy.relay, policy.sourceName, link(AuthCallbackKind.SUCCESS), link(AuthCallbackKind.ERROR), link(AuthCallbackKind.CANCEL)),
        )
        return flow.use {
            ask("approve ${it.authorizationLink()}")
            it.approve()
        }
    }

    /** The four the app writes to. */
    private fun directories(pubky: String) =
        listOf("pub/pubky.app", "pub/social/v1", "priv/social/v1", "priv/app.pubky/v1").map { "pubky://$pubky/$it/" }

    /** What is in them, as text, by address. */
    private suspend fun GrantSession.contents(): Map<String, String?> =
        directories(pubky).flatMap { listAll(it) }.associateWith { getText(it) }

    // The whole stack: Home, threads and composers as the debug build joins them, over the homeserver and a Nexus that lags as it is told

    /** A post, a reply, a plain repost, a quote and an edit, each once: before Nexus has them, as well as after. */
    @Test
    fun shownBeforeNexusHasIt() = step {
        val me = currentAccount().pubky
        nexus.catchUp(me)
        val screens = signedIn(me)
        onMain { screens.home.refresh() }
        val before = onMain { screens.home.shown.map { it.id } }
        val counted = ownCounts(screens)

        val post = screens.publish("Synthetic, first") { composers.start(ComposeContext.Post) }
        val reply = screens.publish("Synthetic answer") { actions.reply(home.card(post)) }
        val repost = screens.publish("") { actions.repost(home.card(post)) }
        val quote = screens.publish("Synthetic quote") { actions.repost(home.card(post)) }
        assertEquals(post, screens.publish("Synthetic, first, edited") { actions.edit(home.card(post)) })

        suspend fun assertEachOnce() {
            val shown = onMain { screens.home.shown }
            assertEquals("each once, beside what was there", (before + listOf(post, repost, quote)).sorted(), shown.map { it.id }.sorted())
            for (id in listOf(post, repost, quote)) assertAsStored(shown.single { it.id == id })
            val edited = shown.single { it.id == post }
            assertEquals("Synthetic, first, edited", edited.details.content)
            assertEquals("replies and reposts", 1L to 2L, edited.counted)
            // Before the profile's replies, which would tell the overlay of the reply: the thread has to meet it still outstanding.
            val thread = onMain { screens.open(post) }
            assertAsStored(thread.post!!)
            assertCounted(1L to 2L, thread)
            assertAsStored(thread.shownReplies.single())
            assertEquals(reply, thread.shownReplies.single().id)
            for (id in listOf(repost, quote)) {
                val original = shown.single { it.id == id }.original!!.post
                assertEquals("the new text under a repost too", "Synthetic, first, edited", original.details.content)
                assertEquals(1L to 2L, original.counts.replies to original.counts.reposts)
            }
            onMain { screens.ownReplies.refresh() }
            assertAsStored(onMain { screens.ownReplies.shown }.single { it.id == reply })
            assertEquals("the reply's own screen", "Synthetic, first, edited", onMain { screens.open(reply) }.parent!!.post.details.content)
            assertEquals("the viewer's own posts and replies", counted.first + 3 to counted.second + 1, ownCounts(screens))
        }
        assertEquals("the new ones on top at once", listOf(quote, repost, post) + before, onMain { screens.home.shown.map { it.id } })
        assertEachOnce()
        onMain { screens.home.refresh() }
        assertEquals("Nexus has none of them", listOf(post, reply, repost, quote), nexus.lacks(me))
        assertCounted(1L to 2L, screens.home, post)
        assertEachOnce()

        nexus.catchUp(me)
        assertOutstanding(screens, reply, repost, quote)
        // Home still has the page from before; the thread and the profile bring Nexus's.
        assertEachOnce()
        assertOutstanding(screens, repost, quote)
        onMain { screens.home.refresh() }
        assertCounted(1L to 2L, screens.home, post)
        assertEachOnce()
        assertEquals("they are Nexus's now", emptyList<TimelinePost>(), onMain { screens.feed.ownPosts.published.onTop(FeedFilter(), emptyList()) })

        // For the next step: Nexus never hears of these while this process lives.
        val second = screens.publish("Synthetic, second", isLeftOnce = true) { composers.start(ComposeContext.Post) }
        val answer = screens.publish("Synthetic answer, second") { actions.reply(home.card(post)) }
        val secondRepost = screens.publish("") { actions.repost(home.card(post)) }
        val secondQuote = screens.publish("Synthetic quote, second") { actions.repost(home.card(post)) }
        screens.publish("Synthetic quote, edited") { actions.edit(home.card(quote)) }
        assertEquals(listOf(secondQuote, secondRepost, second), onMain { screens.home.shown.take(3).map { it.id } })
        val thread = onMain { screens.open(post) }
        assertEquals(listOf(reply, answer), thread.shownReplies.map { it.id })
        assertCounted(2L to 4L, thread)
        assertOutstanding(screens, second, answer, secondRepost, secondQuote)
        assertAsStored(onMain { screens.home.shown.single { it.id == quote } })
    }

    /** What the viewer did is kept in memory alone (android/README.md, "What Nexus does not know yet"): a new process shows what Nexus has. */
    @Test
    fun shownOnceAfterAKill() = step {
        val me = currentAccount().pubky
        val lacking = nexus.lacks(me)
        assertEquals("an edit, a post, a reply, a plain repost and a quote", 5, lacking.size)
        val (quote, second, answer, repost, secondQuote) = lacking
        val unknown = lacking - quote
        val screens = signedIn(me)
        onMain { screens.home.refresh() }
        val before = onMain { screens.home.shown }
        assertEquals("not shown, though stored", emptyList<String>(), before.map { it.id }.filter { it in unknown })
        assertEquals("the text Nexus has", "Synthetic quote", before.single { it.id == quote }.details.content)
        val parent = before.single { it.id == quote }.original!!.post.details.compositeId
        assertCounted(1L to 2L, screens.home, parent)
        val threadBefore = onMain { screens.open(parent) }
        assertCounted(1L to 2L, threadBefore)
        val reply = threadBefore.shownReplies.single().id
        assertTrue("the thread has only the reply Nexus has", reply !in unknown)
        onMain { screens.ownReplies.refresh() }
        val repliesBefore = onMain { screens.ownReplies.shown.map { it.id } }
        assertTrue(reply in repliesBefore && answer !in repliesBefore)
        for (id in unknown) assertNotInNexus(onMain { screens.open(id) })
        assertEquals("an accepted post leaves no draft", "", screens.openedEmpty())

        nexus.catchUp(me)
        onMain { screens.home.refresh() }
        val after = onMain { screens.home.shown }
        assertEquals((before.map { it.id } + listOf(second, repost, secondQuote)).sorted(), after.map { it.id }.sorted())
        for (id in listOf(second, repost, secondQuote, quote)) assertAsStored(after.single { it.id == id })
        for (id in listOf(repost, secondQuote)) assertEquals(parent, after.single { it.id == id }.original!!.post.details.compositeId)
        assertEquals("Synthetic quote, edited", after.single { it.id == quote }.details.content)
        assertCounted(2L to 4L, screens.home, parent)
        val thread = onMain { screens.open(parent) }
        assertCounted(2L to 4L, thread)
        assertEquals(listOf(reply, answer), thread.shownReplies.map { it.id })
        assertAsStored(thread.shownReplies.last())
        onMain { screens.ownReplies.refresh() }
        assertEquals((repliesBefore + answer).sorted(), onMain { screens.ownReplies.shown.map { it.id } }.sorted())
    }

    /** Twice: once Nexus lags until the end, once it has the post before the app knows that it was stored. */
    @Test
    fun composerRetriesALostAnswer() = step {
        val me = currentAccount().pubky
        val screens = signedIn(me)
        onMain { screens.home.refresh() }
        val parent = onMain { screens.home.shown }.single { it.details.content == "Synthetic, second" }
        assertEquals(0L, parent.counted.first)

        for (nexusIsQuick in listOf(false, true)) {
            val text = "Synthetic, answer lost, $nexusIsQuick"
            val before = homeserver.posts(me)
            val sentBefore = wire.posts.size
            val model = screens.compose(text) { if (nexusIsQuick) actions.reply(home.card(parent.id)) else composers.start(ComposeContext.Post) }
            wire.onAnswer = {
                wire.onAnswer = {}
                throw GrantException.Network()
            }
            assertEquals(Phase.Failed(if (nexusIsQuick) ComposeFailure.REPLY else ComposeFailure.POST), model.send())
            assertEquals("the text is still there", text, onMain { model.textField.text.toString() })
            val sent = wire.posts.last()
            val id = compositeId(sent.url)
            assertEquals("though the homeserver has it", sent.text, homeserver.text(sent.url))
            assertTrue("and nothing says so", onMain { screens.home.cards.none { it.id == id } && screens.composers.notice == null })
            if (nexusIsQuick) {
                nexus.catchUp(me)
                assertEquals(listOf(id), onMain { screens.open(parent.id) }.shownReplies.map { it.id })
            }

            assertEquals(Phase.Published, model.send())
            val attempts = wire.posts.drop(sentBefore)
            assertEquals("the same post twice", listOf(sent.url to sent.text, sent.url to sent.text), attempts.map { it.url to it.text })
            assertEquals("one post more, of one version", before + (id.substringAfter(':') to listOf(sent.url)), homeserver.posts(me))
            assertEquals(sent.text, homeserver.text(sent.url))
            repeat(2) {
                if (nexusIsQuick) {
                    val thread = onMain { screens.open(parent.id) }
                    assertEquals(listOf(id), thread.shownReplies.map { it.id })
                    assertAsStored(thread.shownReplies.single())
                    assertCounted(1L to 0L, thread)
                } else {
                    assertAsStored(onMain { screens.home.shown }.single { it.id == id })
                }
                nexus.catchUp(me)
                onMain { screens.home.refresh() }
            }
        }
    }

    /** The homeserver is out of reach, so that it takes neither the reply nor the deletion; then it is back. */
    @Test
    fun offlineIsTakenBack() = step {
        val me = currentAccount().pubky
        val screens = signedIn(me)
        onMain { screens.home.refresh() }
        val shown = onMain { screens.home.shown }
        val parent = shown.single { it.details.content == "Synthetic, second" }
        val lone = shown.single { it.details.content == "Synthetic, answer lost, false" }.id
        val before = homeserver.posts(me)

        val model = screens.compose("Synthetic, offline") { actions.reply(home.card(parent.id)) }
        offline {
            assertEquals(Phase.Failed(ComposeFailure.REPLY), model.send())
            assertEquals("Synthetic, offline", onMain { model.textField.text.toString() })
            onMain {
                screens.actions.delete(screens.home.card(lone))
                assertTrue("gone at once", screens.home.cards.none { it.id == lone })
            }
            eventually("the deletion failed") { onMain { screens.feed.ownPosts.deleted.lastError } is WriteException.TryAgain }
            assertEquals("all is back as it was", shown, onMain { screens.home.shown })
            assertEquals(null, onMain { screens.composers.deletion })
        }
        assertEquals("the homeserver took neither", before, homeserver.posts(me))
        val unsent = wire.posts.single()
        assertCounted(parent.counted, onMain { screens.open(parent.id) })

        assertEquals(Phase.Published, model.send())
        assertEquals(listOf(unsent.url to unsent.text, unsent.url to unsent.text), wire.posts.map { it.url to it.text })
        assertEquals(unsent.text, homeserver.text(unsent.url))
        val thread = onMain { screens.open(parent.id) }
        assertAsStored(thread.shownReplies.single { it.id == compositeId(unsent.url) })
        val answered = parent.counted.first + 1 to parent.counted.second
        assertCounted(answered, thread)
        assertOutstanding(screens, compositeId(unsent.url))
        screens.delete { home.card(lone) }
        repeat(2) {
            assertTrue(onMain { screens.home.cards.none { it.id == lone } })
            assertFalse(lone.substringAfter(':') in homeserver.posts(me))
            nexus.catchUp(me)
            onMain { screens.home.refresh() }
            // Home lists no replies, so the reply is outstanding here though Nexus has counted it.
            assertCounted(answered, screens.home, parent.id)
        }
        assertNotInNexus(onMain { screens.open(lone) })

        // Nor has any list brought the reply: the profile's is the first, and has it from Nexus while the app still adds its own copy.
        val reply = compositeId(unsent.url)
        assertOutstanding(screens, reply)
        onMain { screens.ownReplies.refresh() }
        assertAsStored(onMain { screens.ownReplies.firstShown }.single { it.id == reply })
        assertAsStored(onMain { screens.ownReplies.shown }.single { it.id == reply })

        // For the next step: a quote that was not sent either, left with the app.
        offline {
            val quote = screens.compose(KEPT) { actions.repost(home.card(parent.id)) }
            assertEquals(Phase.Failed(ComposeFailure.REPOST), quote.send())
            screens.leaveApp(KEPT)
        }
    }

    /** The draft of the process before is sent now. Then a reply and a repost nothing points at are deleted. */
    @Test
    fun deletedPostsLeaveTheCounts() = step {
        val me = currentAccount().pubky
        val screens = signedIn(me)
        onMain { screens.home.refresh() }
        val before = homeserver.posts(me)
        onMain { screens.composers.restore() }
        eventually("the draft is open") { onMain { screens.composers.open } != null }
        val reopened = onMain { screens.composers.open!! }
        assertEquals(KEPT, onMain { reopened.textField.text.toString() })
        val original = (reopened.context as ComposeContext.Repost).original
        assertEquals("Synthetic, second", original.details.content)
        assertEquals(Phase.Published, reopened.send())
        val quote = onMain { screens.home.shown.first() }
        assertEquals(KEPT to original.details.uri, quote.details.content to quote.post.relationships.reposted)
        assertAsStored(quote)
        assertEquals(before.keys + quote.details.id, homeserver.posts(me).keys)
        eventually("the draft is gone") { draft(me) == null }

        val post = screens.publish(PARENT) { composers.start(ComposeContext.Post) }
        val alone = screens.publish("Synthetic answer, alone") { actions.reply(home.card(post)) }
        val answered = screens.publish(ANSWERED) { actions.reply(home.card(post)) }
        nexus.catchUp(me)
        onMain { screens.home.refresh() }
        val replies = onMain { screens.open(post) }.replies
        assertEquals(listOf(alone, answered), replies.map { it.id })
        screens.publish("Synthetic answer to an answer") { actions.reply(replies.last()) }
        val repost = screens.publish("") { actions.repost(home.card(post)) }
        nexus.catchUp(me)
        onMain { screens.home.refresh() }
        assertEquals(2L to 1L, onMain { screens.home.shown.single { it.id == post } }.counted)

        screens.delete { home.card(repost) }
        screens.delete { replies.first() }
        for (id in listOf(repost, alone)) assertFalse(id.substringAfter(':') in homeserver.posts(me))
        suspend fun assertGone(replyCount: Long, repostCount: Long) {
            onMain { screens.home.refresh() }
            assertTrue(onMain { screens.home.cards.none { it.id == repost } })
            val thread = onMain { screens.open(post) }
            assertEquals(listOf(answered), thread.shownReplies.map { it.id })
            assertCounted(replyCount to repostCount, thread)
            assertCounted(replyCount to repostCount, screens.home, post)
        }
        // As on iOS (docs/architecture.md): a repost Nexus had counted stays in the count until Nexus has followed.
        assertGone(replyCount = 1, repostCount = 1)
        nexus.catchUp(me)
        // Also as there: a reply Nexus had counted is taken off once more, until its entry's fifteen minutes are over. The next process has none.
        assertGone(replyCount = 0, repostCount = 0)
        for (id in listOf(repost, alone)) assertNotInNexus(onMain { screens.open(id) })
    }

    /** Posts that others point at are deleted, and one that Nexus never heard of. */
    @Test
    fun deletedPostsLeaveTombstones() = step {
        val me = currentAccount().pubky
        val screens = signedIn(me)
        onMain { screens.home.refresh() }
        val post = onMain { screens.home.shown.single { it.details.content == PARENT } }
        assertEquals("what is left of its replies and reposts", 1L to 0L, post.counted)
        val answered = onMain { screens.open(post.id) }.replies.single()
        val answer = onMain { screens.open(answered.id) }.replies.single()
        val unknown = screens.publish("Synthetic, never indexed") { composers.start(ComposeContext.Post) }
        val before = onMain { screens.home.shown.map { it.id } }

        screens.delete { home.card(unknown) }
        screens.delete { home.card(post.id) }
        assertTrue("on the reply's screen", onMain { screens.open(answered.id) }.parent!!.isTombstone)
        screens.delete { answered }
        val stored = homeserver.posts(me).keys
        for (id in listOf(unknown, post.id, answered.id)) assertFalse(id.substringAfter(':') in stored)
        suspend fun assertTombstones() {
            val shown = onMain { screens.home.shown }
            assertEquals("in its place", before - unknown, shown.map { it.id })
            assertTrue(shown.single { it.id == post.id }.isTombstone)
            assertEquals("", shown.single { it.id == post.id }.details.content)
            val thread = onMain { screens.open(post.id) }
            assertTrue(thread.post!!.isTombstone)
            assertCounted(1L to 0L, thread)
            assertEquals(listOf(answered.id to true), thread.shownReplies.map { it.id to it.isTombstone })
            val last = onMain { screens.open(answer.id) }
            assertTrue(last.parent!!.isTombstone)
            assertAsStored(last.post!!)
        }
        assertTombstones()
        nexus.catchUp(me)
        assertTombstones()
        onMain { screens.home.refresh() }
        assertTombstones()
    }

    // An account that changes while something is written

    /** A sign-out, then another account. */
    @Test
    fun signOutWhileWriting() = step {
        val first = currentAccount().pubky
        val screens = signedIn(first)
        val underWay = startWriting(screens)

        onMain { engine.signOut() }
        assertEquals(AccountState.SignedOut(), state<AccountState.SignedOut>())
        assertNothingOpen(screens)
        eventually("the draft is gone") { drafts().isEmpty() }
        eventually("the homeserver ended the grant") { ask("grants") == "0" }

        val second = newAccount().pubky
        val next = signInAs(second)
        underWay.answerLate()
        assertNothingOf(first, next)
        next.publish("Synthetic, second account") { composers.start(ComposeContext.Post) }
        underWay.assertNothingFollowed(posted = 1)
        assertNothingOpen(screens)
        nexus.catchUp(first)
        nexus.catchUp(second)
        onMain { next.home.refresh() }
        assertEquals(listOf("Synthetic, second account"), onMain { next.home.shown.map { it.details.content } })
        assertNothingKept(first)
    }

    /** A grant that is revoked: the same account signs in again and finds its draft, then another one, which does not. */
    @Test
    fun revokedWhileWriting() = step {
        val first = currentAccount().pubky
        val screens = signedIn(first)
        val underWay = startWriting(screens)

        assertEquals("1", ask("revoke"))
        onMain { graph.onReturn() }
        assertEquals(AccountState.SignedOut(), state<AccountState.SignedOut>())
        assertNothingOpen(screens)
        eventually("the session is gone") { sessions.read() == SessionRead.Absent }

        val again = signInAs(first)
        underWay.answerLate()
        onMain { again.composers.restore() }
        eventually("the draft is open") { onMain { again.composers.open } != null }
        assertEquals(LATE, onMain { again.composers.open!!.textField.text.toString() })
        onMain { again.composers.close() }
        again.publish("Synthetic, the same account again") { composers.start(ComposeContext.Post) }
        underWay.assertNothingFollowed(posted = 1)
        assertNothingOpen(screens)
        assertEquals("nothing of the login before", listOf("Synthetic, the same account again"), onMain { again.home.cards.map { it.details.content } })
        onMain { again.home.refresh() }

        again.compose(KEPT) { composers.start(ComposeContext.Post) }
        again.leaveApp(KEPT)
        assertEquals("1", ask("revoke"))
        onMain { graph.onReturn() }
        assertEquals(AccountState.SignedOut(), state<AccountState.SignedOut>())
        assertEquals("it stays for the same account", KEPT, draft(first)?.text)
        val next = signInAs(newAccount().pubky)
        assertNothingOf(first, next)
        underWay.assertNothingFollowed(posted = 1)
        assertNothingKept(first)
    }

    /** A post with a tag and the deletion of a post of two versions, each with its first write done and no answer to it yet. */
    private inner class UnderWay(val screens: TestnetScreens, val post: TestnetWire.Write, val deleted: String, val answers: CompletableDeferred<Unit>) {
        private val owner = screens.feed.reader.viewer
        private val sent = wire.writes.size

        /** The answers come now, and what waited for them is over. */
        suspend fun answerLate() {
            answers.complete(Unit)
            eventually("the deletion has ended") { onMain { !screens.feed.ownPosts.deleted.isPending(deleted) } }
        }

        /** The tag and the second version were to follow. Since then other logins have sent [posted] posts, and that is all that was sent. */
        suspend fun assertNothingFollowed(posted: Int) {
            val since = wire.writes.drop(sent)
            assertEquals(List(posted) { true }, since.map { it.text != null && it.url !in setOf(post.url) && "/posts/" in it.url })
            assertEquals("the post had arrived", post.text, homeserver.text(post.url))
            assertTrue("without its tag", homeserver.tags(owner).none { compositeId(it.uri) == compositeId(post.url) })
            assertEquals("one version of two is left", 1, homeserver.posts(owner).getValue(deleted.substringAfter(':')).size)
        }
    }

    private suspend fun startWriting(screens: TestnetScreens): UnderWay {
        onMain { screens.home.refresh() }
        val deleted = screens.publish("Synthetic, to be deleted") { composers.start(ComposeContext.Post) }
        screens.publish("Synthetic, to be deleted, edited") { actions.edit(home.card(deleted)) }
        val model = screens.compose(LATE) { composers.start(ComposeContext.Post) }
        screens.leaveApp(LATE)

        val stored = CompletableDeferred<TestnetWire.Write>()
        val removed = CompletableDeferred<TestnetWire.Write>()
        val answers = CompletableDeferred<Unit>()
        wire.onAnswer = { write ->
            (if (write.text == null) removed else stored).complete(write)
            answers.await()
        }
        onMain {
            model.publish()
            screens.actions.delete(screens.home.card(deleted))
        }
        val post = withTimeoutOrNull(TIMEOUT) { removed.await().let { stored.await() } } ?: throw AssertionError("the homeserver was not asked for both")
        assertTrue(onMain { model.isPublishing && screens.feed.ownPosts.deleted.isPending(deleted) })
        return UnderWay(screens, post, deleted, answers)
    }

    /** The feed of a login that has ended shows nothing of its own any more, and opens nothing. */
    private suspend fun assertNothingOpen(ended: TestnetScreens) = onMain {
        ended.composers.start(ComposeContext.Post)
        assertEquals(null, ended.composers.open)
        assertEquals(null, ended.composers.notice)
        assertEquals(null, ended.composers.deletion)
        assertEquals(emptyList<TimelinePost>(), ended.feed.ownPosts.published.onTop(FeedFilter(), emptyList()))
    }

    /** [next] starts empty after [before], whose posts Nexus has. */
    private suspend fun assertNothingOf(before: String, next: TestnetScreens) {
        nexus.catchUp(before)
        onMain { next.home.refresh() }
        assertEquals(emptyList<TimelinePost>(), onMain { next.home.cards })
        assertEquals("no draft", "", next.openedEmpty())
        assertNothingKept(before)
    }

    private fun assertNothingKept(pubky: String) {
        assertEquals("drafts", emptyList<String>(), drafts())
        val cached = File(context.cacheDir, NexusCache.DIRECTORY_NAME).walk().filter { it.isFile }.toList()
        assertTrue("the next account's own are there", cached.isNotEmpty())
        assertEquals("cached pages that name it", 0, cached.count { pubky in it.readText() })
    }

    // The onboarding of an account without a profile, and the feed it ends in

    /**
     * An account whose profile is gone signs in and is asked for one. While the form is open another client writes a profile. It is deleted
     * again at the end, so that the step after this one finds none.
     */
    @Test
    fun onboardingTakesTheProfileThatIsThere() = step {
        // For the step after this one: the only person Nexus can suggest.
        nexus.catchUp(newAccount().pubky)
        val me = newAccount().pubky
        start()
        state<AccountState.SignedOut>()
        // The testnet makes accounts with a profile. The app's mark that there is one goes with an explicit sign-out.
        approveSignIn()
        assertEquals(me, state<AccountState.SignedIn>(SIGN_IN_TIMEOUT).login.owner)
        val url = "pubky://$me/pub/social/v1/profile.json"
        wire.deletePastTheApp(url)
        onMain { engine.signOut() }
        assertEquals(AccountState.SignedOut(), state<AccountState.SignedOut>())
        eventually("the homeserver ended the grant") { ask("grants") == "0" }
        eventually("the profile's mark is gone") { !ProfileMarkStore(context).isMarked(me) }

        approveSignIn()
        val onboarding = onboarding(me, SIGN_IN_TIMEOUT)
        val theirs = """{"name":"Another client","bio":"Synthetic","client_ext":[1]}"""
        wire.putPastTheApp(url, theirs)
        assertEquals(emptyList<String>(), wire.writes.map { it.url })
        onboarding.saveProfile("Synthetic, not theirs")
        assertEquals("not a byte of it is written over", theirs, homeserver.text(url))
        assertEquals("nothing was sent", emptyList<String>(), wire.writes.map { it.url })
        onMain {
            assertEquals("the form took it", "Another client" to "Synthetic", onboarding.profile.name to onboarding.profile.bio)
            assertEquals("and says so", OnboardingNotice.Text.Words(R.string.onboarding_profile_exists), onboarding.notice?.text)
            assertEquals("where they can look at it", Onboarding.Step.PROFILE to true, onboarding.step to onboarding.hasCreatedProfile)
        }

        onboarding.saveProfile("Renamed here")
        assertEquals(Onboarding.Step.INTERESTS, onMain { onboarding.step })
        val sent = wire.writes.single()
        assertEquals(url to homeserver.text(url), sent.url to sent.text)
        val stored = JSONObject(sent.text!!)
        assertEquals("their profile, edited", "Renamed here" to "Synthetic", stored.getString("name") to stored.getString("bio"))
        assertEquals("with what this app does not know", "[1]", stored.getJSONArray("client_ext").toString())

        wire.deletePastTheApp(url)
    }

    /** The process before was killed in the onboarding: the saved session leads to a new one. Its first save loses its answer. */
    @Test
    fun onboardingEndsInHome() = step {
        val account = currentAccount()
        val me = account.pubky
        val other = nexus.people.single()
        start()
        val onboarding = onboarding(me)
        val url = "pubky://$me/pub/social/v1/profile.json"
        assertEquals(null, homeserver.text(url))

        loseAnswer { it.url == url }
        onboarding.saveProfile(NEWCOMER)
        val sent = wire.writes.single()
        assertEquals("the bytes on the homeserver", url to homeserver.text(url), sent.url to sent.text)
        assertEquals(NEWCOMER, homeserver.name(me))
        onMain {
            assertEquals("it seems to have failed", OnboardingNotice.Text.Words(R.string.onboarding_profile_failed), onboarding.notice?.text)
            assertEquals(Onboarding.Step.PROFILE to false, onboarding.step to onboarding.hasCreatedProfile)
            onboarding.dismiss(onboarding.notice!!)
        }
        onboarding.saveProfile(NEWCOMER)
        assertEquals("it is known to be their own", Onboarding.Step.INTERESTS to null, onMain { onboarding.step to onboarding.notice })
        assertEquals("one profile, sent once", listOf(url), wire.writes.map { it.url })
        assertEquals("as it was", sent.text, homeserver.text(url))

        onMain {
            onboarding.continueFromInterests()
            onboarding.suggestions.load(onboarding.interests.selected)
        }
        eventually("the suggestions are there") { onMain { onboarding.suggestions.phase } == SuggestionsModel.Phase.LOADED }
        assertEquals(listOf(other), onMain { onboarding.suggestions.suggestions.map { it.pubky } })
        onMain { onboarding.follows.toggle(other, nexus = false) }
        eventually("the homeserver has answered") { onMain { !onboarding.follows.isPending(other) } }
        assertEquals(null, onMain { onboarding.follows.lastError })
        val follow = wire.writes.drop(1).single()
        assertEquals("pubky://$me/pub/social/v1/follows/$other.json", follow.url)
        assertEquals("the bytes on the homeserver", follow.text, homeserver.text(follow.url))
        assertEquals("one file", listOf(other), homeserver.follows(me))
        assertTrue("no Home yet", engine.state.value is AccountState.ProfileMissing && graph.feed!!.state.value.feed == null)

        onMain { onboarding.finish() }
        assertEquals(me, state<AccountState.SignedIn>().login.owner)
        val screens = screens(me)
        onMain {
            assertTrue("welcomed", screens.feed.arrival.showsWelcome)
            assertEquals("Home's own filter, as they follow somebody", null, screens.feed.arrival.homeFilter)
            screens.home.refresh()
            val profile = screens.profile(other)
            assertFalse("Nexus does not have the follow", profile.relationship.following)
            assertTrue("Home does", screens.isFollowing(profile))
        }
        nexus.catchUp(me)
        assertEquals(listOf(other), onMain { screens.following() }.map { it.details.id })
        assertPreferencesSaved(account)
        assertAllRecords(account)
        assertEquals("the profile and the follow", listOf(url, follow.url), wire.writes.map { it.url })
    }

    @Test
    fun homeAfterTheOnboarding() = step {
        val account = currentAccount()
        val me = account.pubky
        val before = assertAllRecords(account)
        val screens = signedIn(me)
        assertEquals("no onboarding", null, graph.feed!!.state.value.onboarding)
        assertFalse("nor its welcome", onMain { screens.feed.arrival.showsWelcome })
        onMain { screens.home.refresh() }
        assertEquals(NEWCOMER, onMain { screens.profile(me) }.details.name)
        assertEquals((nexus.people - me).toList(), onMain { screens.following() }.map { it.details.id })
        assertPreferencesSaved(account)
        assertEquals(before, records(account))
        assertEquals("nothing is written", emptyList<String>(), wire.writes.map { it.url })
    }

    /** The onboarding at its first step, of [pubky], who has no profile. Nothing of Home is there. */
    private suspend fun onboarding(pubky: String, timeout: Duration = TIMEOUT): Onboarding {
        assertEquals(pubky, state<AccountState.ProfileMissing>(timeout).login.owner)
        val shown = withTimeoutOrNull(TIMEOUT) { graph.feed!!.state.first { it.onboarding != null } } ?: throw AssertionError("no onboarding")
        assertEquals("no Home", null, shown.feed)
        return shown.onboarding!!.also {
            assertEquals(Onboarding.Step.PROFILE to false, onMain { it.step to it.hasCreatedProfile })
        }
    }

    /** Types [name] into the profile's form, taps Continue and waits for what comes of it. */
    private suspend fun Onboarding.saveProfile(name: String) {
        onMain {
            profile.typeName(name)
            continueFromProfile()
            assertTrue("the save has begun", profile.isSaving)
        }
        eventually("the save has ended") { onMain { !profile.isSaving } }
    }

    // Follows, tags and files, each in the screens' models, on the homeserver, and once Nexus has followed

    /** The first account leaves a tagged post; the second one, which stays signed in for the steps after this, follows the first. */
    @Test
    fun followAndUnfollow() = step {
        val other = currentAccount().pubky
        signedIn(other).publish("Synthetic, for others to tag #$SHARED_LABEL") { composers.start(ComposeContext.Post) }
        onMain { engine.signOut() }
        assertEquals(AccountState.SignedOut(), state<AccountState.SignedOut>())
        eventually("the homeserver ended the grant") { ask("grants") == "0" }
        val me = newAccount().pubky
        nexus.catchUp(other)
        val screens = signInAs(me)
        val url = "pubky://$me/pub/social/v1/follows/$other.json"
        val old = "pubky://$me/pub/pubky.app/follows/$other"
        val before = wire.writes.size

        // Each is done twice: its answer is lost, so the app takes back what it showed, and the user presses again.
        loseAnswer { !it.isFile }
        screens.toggleFollow(other, shows = true)
        assertFalse("taken back", onMain { screens.isFollowing(screens.profile(other)) })
        assertTrue(onMain { screens.composers.follows.lastError } is WriteException.TryAgain)
        assertNotNull("though the homeserver has it", homeserver.text(url))
        screens.toggleFollow(other, shows = true)
        assertEquals(null, onMain { screens.composers.follows.lastError })
        val sent = wire.writes.drop(before)
        assertEquals("one file, twice", listOf(url, url), sent.map { it.url })
        assertEquals("the bytes on the homeserver", sent.last().text, homeserver.text(url))
        assertTrue("as the specs have it: ${sent.last().text}", Regex("""\{"created_at":[0-9]+\}""").matches(sent.last().text!!))
        assertEquals(listOf(other), homeserver.follows(me))

        suspend fun assertFollowing(expected: Boolean, nexusHas: Boolean) {
            val profile = onMain { screens.profile(other) }
            assertEquals("what Nexus says", nexusHas, profile.relationship.following)
            assertEquals("what the button says", expected, onMain { screens.isFollowing(profile) })
            assertEquals("the list, which is Nexus's", if (nexusHas) listOf(other) else emptyList(), onMain { screens.following() }.map { it.details.id })
        }
        assertFollowing(expected = true, nexusHas = false)
        nexus.catchUp(me)
        assertFollowing(expected = true, nexusHas = true)

        val followed = wire.writes.size
        loseAnswer { !it.isFile }
        screens.toggleFollow(other, shows = false)
        assertTrue("taken back", onMain { screens.isFollowing(screens.profile(other)) })
        assertTrue(onMain { screens.composers.follows.lastError } is WriteException.TryAgain)
        assertEquals("though the homeserver has deleted it", null, homeserver.text(url))
        screens.toggleFollow(other, shows = false)
        assertEquals("what is gone already is no failure", null, onMain { screens.composers.follows.lastError })
        assertEquals("the 0.x file first", listOf(old, url, old, url), wire.writes.drop(followed).map { it.url })
        assertEquals(emptyList<String>(), homeserver.follows(me))
        assertFollowing(expected = false, nexusHas = true)
        nexus.catchUp(me)
        assertFollowing(expected = false, nexusHas = false)
    }

    /** Presses the Follow button of [pubky]'s profile, which [shows] the change at once, and waits for the answer. */
    private suspend fun TestnetScreens.toggleFollow(pubky: String, shows: Boolean) {
        onMain {
            val profile = profile(pubky)
            composers.follows.toggle(pubky, profile.relationship.following)
            assertTrue(composers.follows.isPending(pubky))
            assertEquals("at once", shows, isFollowing(profile))
        }
        eventually("the homeserver has answered") { onMain { !composers.follows.isPending(pubky) } }
    }

    /** A label the post has from its author, one it does not have, and one on a profile. */
    @Test
    fun tagAndUntag() = step {
        val me = currentAccount().pubky
        val other = (nexus.people - me).single()
        val screens = signedIn(me)
        val post = homeserver.posts(other).keys.single()
        val ofPost: suspend () -> List<NexusTag> = { onMain { screens.open("$other:$post") }.post!!.post.tags }
        val ofProfile: suspend () -> List<NexusTag> = { onMain { screens.profile(other) }.tags }

        val target = TagTarget(other, post)
        val (v1, old) = "pubky://$other/pub/social/v1" to "pubky://$other/pub/pubky.app"
        assertTagAndUntag(screens, target, SHARED_LABEL, listOf(other), "$v1/posts/$post", "$old/posts/$post", ofPost)
        assertTagAndUntag(screens, target, "own", emptyList(), "$v1/posts/$post", "$old/posts/$post", ofPost)
        assertTagAndUntag(screens, TagTarget(other), "kind", emptyList(), "$v1/profile.json", "$old/profile.json", ofProfile)
        assertEquals(emptyList<TestnetHomeserver.StoredTag>(), homeserver.tags(me))
        assertEquals("the author's own", listOf(SHARED_LABEL), homeserver.tags(other).map { it.label })
    }

    /**
     * Tags [target], whose address is [uri] and in the 0.x layout [oldUri], with [label], which it has from [others], and takes the tag back.
     * [read] is what Nexus gives for its tags.
     */
    private suspend fun assertTagAndUntag(
        screens: TestnetScreens,
        target: TagTarget,
        label: String,
        others: List<String>,
        uri: String,
        oldUri: String,
        read: suspend () -> List<NexusTag>,
    ) {
        val me = screens.feed.reader.viewer
        val tagging = screens.composers.tagging
        suspend fun assertTaggers(expected: List<String>, nexusHas: List<String>) {
            val given = read()
            assertEquals("what Nexus says", nexusHas, given.filter { it.label == label }.flatMap { it.taggers })
            val shown = onMain { tagging.own.shown(target, given) }.filter { it.label == label }
            // A tag of the viewer's alone that they took back stays a chip, with nobody and 0, until Nexus has it gone, as on iOS.
            assertEquals("one chip, or none", if (expected.isEmpty() && nexusHas.isEmpty()) 0 else 1, shown.size)
            for (tag in shown) assertEquals("who applied it, and how many", expected to expected.size.toLong(), tag.taggers to tag.taggersCount)
        }
        suspend fun change(press: (List<NexusTag>) -> Unit) {
            val given = read()
            onMain {
                press(given)
                assertTrue(tagging.own.isPending(target, label))
            }
            eventually("the homeserver has answered") { onMain { !tagging.own.isPending(target, label) } }
        }
        val add: (List<NexusTag>) -> Unit = { tagging.add(target, " ${label.uppercase()} ", it) }
        val remove: (List<NexusTag>) -> Unit = { tagging.toggle(target, label, it) }
        suspend fun assertLost() = assertTrue((onMain { tagging.own.lastError } as TagFailure.Refused).error is WriteException.TryAgain)

        val url = RustSocialObjects.createTag(me, uri, label).url
        val before = wire.writes.size
        loseAnswer { !it.isFile }
        change(add)
        assertLost()
        assertTaggers(others, nexusHas = others)
        assertNotNull("though the homeserver has it", homeserver.text(url))
        change(add)
        assertEquals(null, onMain { tagging.own.lastError })
        val sent = wire.writes.drop(before)
        assertEquals("one file, twice", listOf(url, url), sent.map { it.url })
        val stored = homeserver.text(url)!!
        assertEquals("the bytes on the homeserver", sent.last().text, stored)
        val specs = Regex("""\{"uri":"${Regex.escape(uri)}","label":"$label","created_at":[0-9]+\}""")
        assertTrue("as the specs have it: $stored", specs.matches(stored))
        assertTaggers(others + me, nexusHas = others)
        nexus.catchUp(me)
        assertTaggers(others + me, nexusHas = others + me)

        // The same tag as 0.x stored it, under the target's address of either layout. The migration leaves such files where they are.
        // The addresses are from the helper untagging uses, as the crate's own 0.x builder is internal to rust-adapter: that they are
        // the right ones is SocialObjectsContractTest's to say, and here only that the files at them are deleted.
        val old = RustSocialObjects.tagDeletion(me, target.pubky, target.postId, label) - url
        assertEquals(2, old.count { it.startsWith("pubky://$me/pub/pubky.app/tags/") })
        for ((file, address) in old.zip(listOf(oldUri, uri))) wire.putPastTheApp(file, """{"uri":"$address","label":"$label","created_at":1}""")
        for (file in old) assertNotNull(homeserver.text(file))

        val tagged = wire.writes.size
        loseAnswer { it.url == url }
        change(remove)
        assertLost()
        assertTaggers(others + me, nexusHas = others + me)
        for (file in old + url) assertEquals("though the homeserver has deleted it", null, homeserver.text(file))
        change(remove)
        assertEquals("what is gone already is no failure", null, onMain { tagging.own.lastError })
        assertEquals("the 0.x files first", old + url + old + url, wire.writes.drop(tagged).map { it.url })
        assertTaggers(others, nexusHas = others + me)
        nexus.catchUp(me)
        assertTaggers(others, nexusHas = others)
    }

    /** A photo with its place and camera in it, and a document. */
    @Test
    fun postWithFiles() = step {
        val me = currentAccount().pubky
        nexus.catchUp(me)
        val screens = signedIn(me)
        onMain { screens.home.refresh() }
        assertEquals(emptySet<String>(), homeserver.files(me))
        val photo = photo(Color.RED)
        assertTrue("the photo says where it was taken", TestPictures.metadata(photo).isNotEmpty())

        val model = screens.compose(WITH_FILES) { composers.start(ComposeContext.Post) }
        model.attach(photo, DOCUMENT)
        assertEquals(Phase.Published, model.send())
        val post = wire.posts.single()
        assertEquals("the bytes on the homeserver", post.text, homeserver.text(post.url))
        assertEquals("the files first, then the post", listOf(true, true, false), wire.writes.map { it.isFile })
        val stored = homeserver.post(post.url).attachments
        val (picture, document) = stored.map { it.uri }
        assertEquals("the files the post names, and no other", setOf(picture, document), homeserver.files(me))
        assertEquals("in the order picked", DOCUMENT_NAME, stored.last().name)

        val pictureBytes = homeserver.bytes(picture)!!
        assertBytes("the document as it was picked", DOCUMENT, homeserver.bytes(document))
        assertBytes("the picture as the app prepared it", onMain { screens.feed.ownPosts.localFile(picture)!! }.readBytes(), pictureBytes)
        assertFalse("and not as it was picked", photo.contentEquals(pictureBytes))
        assertEquals("nothing but the picture", emptyList<String>(), TestPictures.metadata(pictureBytes))
        for (sent in wire.files) assertBytes("what was sent", sent.bytes!!, homeserver.bytes(sent.url))
        assertEquals("by what it holds", picture, contentAddress(me, pictureBytes, "image/jpeg"))
        assertEquals("by what it holds", document, contentAddress(me, DOCUMENT, "application/pdf"))

        val id = compositeId(post.url)
        assertFilesShown(screens, id, picture, document)
        onMain { screens.home.refresh() }
        assertEquals(listOf(id), nexus.lacks(me))
        assertFilesShown(screens, id, picture, document)
        nexus.catchUp(me)
        onMain { screens.home.refresh() }
        assertFilesShown(screens, id, picture, document)
    }

    /** First the answer to an upload is lost, then that to the post. */
    @Test
    fun lostAnswersWithFiles() = step {
        val me = currentAccount().pubky
        val screens = signedIn(me)
        onMain { screens.home.refresh() }
        // The post of the step before, of which this process knows only what Nexus has.
        val earlier = onMain { screens.home.shown }.single { it.details.content == WITH_FILES }
        val named = homeserver.post(homeserver.posts(me).getValue(earlier.details.id).single()).attachments.map { it.uri }
        assertFilesShown(screens, earlier.id, named.first(), named.last())
        val (postsBefore, filesBefore) = homeserver.posts(me) to homeserver.files(me)

        val text = "Synthetic, files, answers lost"
        val model = screens.compose(text) { composers.start(ComposeContext.Post) }
        model.attach(photo(Color.GREEN), "Synthetic, another document".encodeToByteArray())
        val lost = loseAnswer { it.isFile }
        assertEquals(Phase.Failed(ComposeFailure.POST), model.send())
        assertEquals("no post without all of its files", emptyList<String>(), wire.posts.map { it.url })
        val first = wire.files.toList()
        // Its sibling may be there too, so the very file whose answer was lost is asked for.
        val stored = checkNotNull(lost.get()) { "no upload's answer was lost" }
        assertFalse("a new file", stored.url in filesBefore)
        assertBytes("though the homeserver has the file", stored.bytes!!, homeserver.bytes(stored.url))

        loseAnswer { "/posts/" in it.url }
        assertEquals(Phase.Failed(ComposeFailure.POST), model.send())
        val second = wire.files.drop(first.size)
        assertEquals("both files", 2, second.map { it.url }.distinct().size)
        for (sent in first) assertBytes("the same again", sent.bytes!!, second.single { it.url == sent.url }.bytes)
        val post = wire.posts.single()
        assertEquals("the homeserver has the post", post.text, homeserver.text(post.url))
        assertEquals("the text is still there", text, onMain { model.textField.text.toString() })
        assertEquals("and so are the files", 2, onMain { model.attachments.items.size })
        val sentBefore = wire.writes.size

        assertEquals(Phase.Published, model.send())
        val again = wire.writes.drop(sentBefore)
        assertEquals("the same post, and no file", listOf(post.url to post.text), again.map { it.url to it.text })
        val id = compositeId(post.url)
        assertEquals("one post more, of one version", postsBefore + (id.substringAfter(':') to listOf(post.url)), homeserver.posts(me))
        assertEquals("and its two files", filesBefore + second.map { it.url }, homeserver.files(me))
        for (sent in second) assertBytes("the bytes on the homeserver", sent.bytes!!, homeserver.bytes(sent.url))
        val (picture, document) = homeserver.post(post.url).attachments.map { it.uri }
        assertFilesShown(screens, id, picture, document)
        nexus.catchUp(me)
        onMain { screens.home.refresh() }
        assertFilesShown(screens, id, picture, document)
    }

    /** A post with a new picture and the document that [postWithFiles] published. */
    @Test
    fun refusedPostTakesItsFilesBack() = step {
        val me = currentAccount().pubky
        val screens = signedIn(me)
        onMain { screens.home.refresh() }
        val (postsBefore, filesBefore) = homeserver.posts(me) to homeserver.files(me)
        val shared = contentAddress(me, DOCUMENT, "application/pdf")
        assertTrue("another post has it", shared in filesBefore)
        val shownBefore = onMain { screens.home.shown.map { it.id } }

        val text = "Synthetic, refused"
        val model = screens.compose(text) { composers.start(ComposeContext.Post) }
        model.attach(photo(Color.BLUE), DOCUMENT)
        var wereUp = false
        wire.refusesPosts = true
        wire.onAnswer = { if (it.isFile && homeserver.files(me).size == filesBefore.size + 1) wereUp = true }
        assertEquals(Phase.Failed(ComposeFailure.POST), model.send())
        wire.onAnswer = {}
        assertTrue("the homeserver's own 403, not ${wire.refusal}", wire.refusal is GrantException.Forbidden)
        val refused = wire.posts.single()
        val picture = wire.files.single { it.url != shared }
        assertTrue("the files were up", wereUp && shared in wire.files.map { it.url })
        assertEquals("the post is nowhere", postsBefore, homeserver.posts(me))
        assertEquals("its picture is gone, the shared document is not", filesBefore, homeserver.files(me))
        assertBytes("nor changed", DOCUMENT, homeserver.bytes(shared))
        assertEquals("only what was new is deleted", listOf(picture.url), wire.writes.filter { it.text == null && !it.isFile }.map { it.url })
        assertEquals("nothing says it was published", shownBefore, onMain { screens.home.shown.map { it.id } })
        assertEquals("the text is still there", text, onMain { model.textField.text.toString() })
        val kept = onMain { model.attachments.items.map { it.attachment as PreparedAttachment } }
        assertEquals("and so are the files", listOf("image/jpeg", "application/pdf"), kept.map { it.mimeType })
        assertBytes("as they were", picture.bytes!!, kept.first().file.readBytes())

        // The homeserver takes posts again.
        wire.refusesPosts = false
        assertEquals(Phase.Published, model.send())
        val post = wire.posts.last()
        assertTrue("another post", post.url != refused.url)
        assertEquals(postsBefore.keys + compositeId(post.url).substringAfter(':'), homeserver.posts(me).keys)
        assertEquals(listOf(picture.url, shared), homeserver.post(post.url).attachments.map { it.uri })
        assertBytes("uploaded again", picture.bytes, homeserver.bytes(picture.url))
        assertFilesShown(screens, compositeId(post.url), picture.url, shared)
    }

    /**
     * 0.x files, which the step puts on the homeserver itself, as posts name them that were written before social v1. One post is deleted
     * though a reply points at it, one whose blob another post's record names too, and one nothing keeps, which also has a v1 file.
     */
    @Test
    fun oldFilesOfADeletedPost() = step {
        val me = currentAccount().pubky
        val screens = signedIn(me)
        val (blobA, blobB, blobC, blobD) = List(4) { "pubky://$me/pub/pubky.app/blobs/8DRN1DN5GFVPVKDPFR2GA0744$it" }
        val (kept, sharing, other, alone, late) = List(5) { "pubky://$me/pub/pubky.app/files/0035Q4D3H1SA$it" }
        val v1 = contentAddress(me, OLD_FILE.encodeToByteArray(), "application/pdf")
        for (blob in listOf(blobA, blobB, blobC, blobD)) {
            assertTrue("the crate's own address", RustLegacyFileAddresses.isBlob(blob, me))
            wire.putPastTheApp(blob, OLD_FILE)
        }
        wire.putPastTheApp(v1, OLD_FILE)
        suspend fun putRecord(url: String, blob: String) {
            assertTrue("the crate's own address", RustLegacyFileAddresses.isRecord(url, me))
            wire.putPastTheApp(url, """{"name":"old.jpg","created_at":1,"src":"$blob","content_type":"image/jpeg","size":${OLD_FILE.length}}""")
        }
        for ((record, blob) in listOf(kept to blobA, sharing to blobB, other to blobB, alone to blobC)) putRecord(record, blob)
        val answered = putOldPost(me, "Synthetic, old, answered", kept)
        val shares = putOldPost(me, "Synthetic, old, shares", sharing)
        val sharesToo = putOldPost(me, "Synthetic, old, shares too", other)
        val lone = putOldPost(me, "Synthetic, old, alone", alone, late, v1)
        nexus.catchUp(me)
        // A record Nexus never heard of: the app has to ask the homeserver which blob it names.
        putRecord(late, blobD)
        onMain { screens.home.refresh() }
        assertEquals("what Nexus says of them", listOf(blobC, v1), onMain { screens.home.card(lone) }.attachments.map { it.src })

        /** What was sent to be deleted since then, but for the posts' own files. */
        fun deletedFiles() = synchronized(wire.writes) {
            wire.writes.filter { it.text == null && !it.isFile && "/posts/" !in it.url }.map { it.url }
        }
        suspend fun assertStored(vararg urls: String) {
            for (url in urls) assertEquals(url.substringAfterLast("/pub/"), true, homeserver.text(url) != null)
        }

        // The reply is the app's own, so the post is known to stay as a tombstone.
        screens.publish("Synthetic answer, to an old post") { actions.reply(home.card(answered)) }
        screens.deleteWithFiles { home.card(answered) }
        assertTrue("it stays as a tombstone", onMain { screens.home.shown.single { it.id == answered } }.isTombstone)
        assertStored(blobA, kept)
        assertEquals("nothing is asked for", emptyList<String>(), deletedFiles())

        screens.deleteWithFiles { home.card(shares) }
        assertEquals("the record is gone", null, homeserver.text(sharing))
        assertStored(blobB, other)
        assertEquals("the record alone", listOf(sharing), deletedFiles())
        screens.deleteWithFiles { home.card(sharesToo) }
        assertEquals("the last record is gone", null, homeserver.text(other))
        assertEquals("the last one takes the blob along", null, homeserver.text(blobB))

        screens.deleteWithFiles { home.card(lone) }
        for (url in listOf(blobC, alone, blobD, late)) assertEquals(null, homeserver.text(url))
        assertEquals("each blob before its record", listOf(sharing, blobB, other, blobC, alone, blobD, late), deletedFiles())
        assertStored(v1)
        assertStored(blobA, kept)
        val posts = homeserver.posts(me).keys
        for (id in listOf(answered, shares, sharesToo, lone)) assertFalse(id.substringAfter(':') in posts)
    }

    /** A post of [pubky] with [files], as another client left it. Its composite id. */
    private suspend fun putOldPost(pubky: String, text: String, vararg files: String): String {
        val version = RustSocialObjects.createPost(pubky, text, "note", parent = null, embed = null)
        val attachments = files.joinToString(",") { """{"uri":"$it"}""" }
        wire.putPastTheApp(version.versionUrl, """{"content":"$text","kind":"image","parent":null,"embed":null,"attachments":[$attachments]}""")
        return "$pubky:${version.id}"
    }

    /** The next write that [matches] is carried out, and its answer lost. The result holds that write from then on. */
    private fun loseAnswer(matches: (TestnetWire.Write) -> Boolean): AtomicReference<TestnetWire.Write?> {
        val lost = AtomicReference<TestnetWire.Write?>()
        wire.onAnswer = { if (matches(it) && lost.compareAndSet(null, it)) throw GrantException.Network() }
        return lost
    }

    /** Picks [photo] from the photo library and [document] from the files, and waits until both are in the draft. */
    private suspend fun ComposerModel.attach(photo: ByteArray, document: ByteArray) {
        val name = if (document.contentEquals(DOCUMENT)) DOCUMENT_NAME else "Synthetic.txt"
        val app = this@TestnetAccountTest.context
        onMain {
            attach(listOf(TestProvider(app).serve(photo).content()), PickOrigin.PHOTO_LIBRARY_WITH_VIDEOS)
            attach(listOf(TestProvider(app).apply { this.name = name }.serve(document).content()), PickOrigin.DOCUMENTS)
        }
        eventually("the files are attached") { onMain { !attachments.isLoading } }
        assertEquals("both", 2 to 0, onMain { attachments.items.size to attachments.refused.size })
    }

    private fun photo(color: Int): ByteArray = TestPictures.taggedJpeg(TestPictures.jpeg(TestPictures.solid(color)))

    /** The address of a file of [pubky] that holds [bytes]. */
    private suspend fun contentAddress(pubky: String, bytes: ByteArray, mimeType: String): String {
        val file = File.createTempFile("synthetic", null, context.cacheDir).apply { writeBytes(bytes) }
        try {
            return RustMediaFiles.describe(pubky, file.path, mimeType).url
        } finally {
            file.delete()
        }
    }

    private fun assertBytes(what: String, expected: ByteArray, found: ByteArray?) =
        assertTrue("$what: ${expected.size} bytes, found ${found?.size}", expected.contentEquals(found))

    /** Home shows the post [id] once, as it is stored, with [picture] and [document]. */
    private suspend fun assertFilesShown(screens: TestnetScreens, id: String, picture: String, document: String) {
        val shown = onMain { screens.home.shown }.single { it.id == id }
        assertAsStored(shown)
        assertEquals(listOf(picture, document), shown.attachments.map { it.uri })
        assertTrue(shown.attachments.first().contentType.startsWith("image/") && !shown.attachments.last().contentType.startsWith("image/"))
    }

    // The screens' steps

    /** The account an earlier process signed in, once its feed is there. */
    private suspend fun signedIn(pubky: String): TestnetScreens {
        start()
        assertEquals(pubky, state<AccountState.SignedIn>().login.owner)
        return screens(pubky)
    }

    /** From the sign-in screen, as [signIn]. */
    private suspend fun signInAs(pubky: String): TestnetScreens {
        nexus.catchUp(pubky)
        approveSignIn()
        assertEquals(pubky, state<AccountState.SignedIn>(SIGN_IN_TIMEOUT).login.owner)
        return screens(pubky)
    }

    private suspend fun approveSignIn() {
        onMain { engine.signIn(AuthSigner.RING) }
        ask("approve ${openedLink()}")
    }

    private suspend fun screens(pubky: String): TestnetScreens {
        val feed = withTimeoutOrNull(TIMEOUT) { graph.feed!!.state.first { it.feed?.reader?.viewer == pubky } }?.feed
        return onMain { TestnetScreens(feed ?: throw AssertionError("no feed")) }
    }

    /** The composer [open] opens, with [text] typed. */
    private suspend fun TestnetScreens.compose(text: String, open: TestnetScreens.() -> Unit): ComposerModel {
        onMain {
            composers.notice?.let(composers::dismiss)
            open()
        }
        eventually("the composer is open") { onMain { composers.open } != null }
        return onMain {
            composers.open!!.also {
                it.textField.setTextAndPlaceCursorAtEnd(text)
                it.textChanged()
            }
        }
    }

    /** Taps Post and waits for what comes of it. */
    private suspend fun ComposerModel.send(): Phase {
        onMain { publish() }
        eventually("the publish has ended") { onMain { !isPublishing } }
        return onMain { phase }
    }

    /**
     * Publishes [text] from the composer [open] opens, and says which post that is. The homeserver has the bytes that were sent. With
     * [isLeftOnce] the app is left before, so that there is a draft of it to forget.
     */
    private suspend fun TestnetScreens.publish(text: String, isLeftOnce: Boolean = false, open: TestnetScreens.() -> Unit): String {
        val model = compose(text, open)
        if (isLeftOnce) leaveApp(text)
        assertEquals(Phase.Published, model.send())
        val sent = wire.posts.last()
        assertEquals("the bytes on the homeserver", sent.text, homeserver.text(sent.url))
        return compositeId(sent.url)
    }

    /**
     * Deletes the post of [card], until the homeserver has accepted it. The result is the coroutine `Composers.delete` launched for it, which
     * goes on with the post's files: the only child the account's scope has gained when that returns, as the main thread is held until then.
     */
    private suspend fun TestnetScreens.delete(card: TestnetScreens.() -> TimelinePost): Job {
        val launched = onMain {
            composers.deletion?.let(composers::dismissDeletion)
            val post = card()
            val before = accountJob.children.toSet()
            actions.delete(post)
            (accountJob.children.toSet() - before).single()
        }
        eventually("the deletion was accepted") { onMain { composers.deletion } != null }
        return launched
    }

    /** As [delete], until the app is done with the post's files too. */
    private suspend fun TestnetScreens.deleteWithFiles(card: TestnetScreens.() -> TimelinePost) {
        val launched = delete(card)
        withTimeoutOrNull(TIMEOUT) { launched.join().let { true } } ?: fail("not in $TIMEOUT: the end of the deletion")
    }

    /** What `ON_STOP` does. [text] is the draft then. */
    private suspend fun TestnetScreens.leaveApp(text: String) {
        onMain { composers.saveDraft() }
        eventually("the draft is saved") { draft(feed.reader.viewer)?.text == text }
    }

    /** The text a new composer opens with, which is a draft's if one is left. It is closed again. */
    private suspend fun TestnetScreens.openedEmpty(): String {
        onMain { composers.start(ComposeContext.Post) }
        eventually("the composer is open") { onMain { composers.open } != null }
        return onMain { composers.open!!.textField.text.toString().also { composers.close() } }
    }

    /** The viewer's posts and replies, as their profile counts them. */
    private suspend fun ownCounts(screens: TestnetScreens): Pair<Long, Long> = onMain {
        val reader = screens.feed.reader
        val user = reader.read { repository, epoch -> repository.fetchUser(reader.viewer, reader.viewer, epoch) }
        screens.feed.ownPosts.shown(user).counts.let { it.posts to it.replies }
    }

    private suspend fun offline(body: suspend () -> Unit) {
        ask("offline")
        try {
            body()
        } finally {
            ask("online")
        }
    }

    /** [post], as it is shown, is the newest version the homeserver has. */
    private suspend fun assertAsStored(post: TimelinePost) {
        val stored = homeserver.post(homeserver.posts(post.details.author).getValue(post.details.id).last())
        assertEquals(stored.content, post.details.content)
        assertEquals(stored.kind, post.details.kind)
        assertEquals(stored.parent to stored.embed, post.post.relationships.replied to post.post.relationships.reposted)
    }

    /** Its replies and reposts. */
    private val TimelinePost.counted: Pair<Long, Long> get() = post.counts.replies to post.counts.reposts

    /** Replies and reposts, as the screen first drew them after loading and once the overlay knew what that brought. */
    private fun assertCounted(expected: Pair<Long, Long>, thread: TestnetScreens.Thread) {
        assertEquals("as soon as it is loaded", expected, thread.firstPost!!.counted)
        assertEquals("after that", expected, thread.post!!.counted)
    }

    /** The same for the card of [id], right after a refresh of [listing]. */
    private suspend fun assertCounted(expected: Pair<Long, Long>, listing: TestnetScreens.Listing, id: String) = onMain {
        assertEquals("as soon as it is loaded", expected, listing.firstShown.single { it.id == id }.counted)
        assertEquals("after that", expected, listing.shown.single { it.id == id }.counted)
    }

    /** No list has brought them yet, so the app still adds its own copies. */
    private suspend fun assertOutstanding(screens: TestnetScreens, vararg ids: String) = onMain {
        assertEquals("not outstanding", emptyList<String>(), ids.filter { screens.feed.ownPosts.published.post(it) == null })
    }

    /** Nexus answered that it does not have the post, and there is no other reason that none is shown. */
    private fun assertNotInNexus(thread: TestnetScreens.Thread) {
        assertEquals(null, thread.post)
        val error = (thread.postPhase as? LoadPhase.Failed)?.error
        assertTrue("not a 404: ${thread.postPhase}", error is NexusException.NotFound)
    }

    private fun compositeId(url: String): String = SocialUri.compositeId(url, SocialUri.Domain.POSTS)!!

    // A store of the test's own, which only reads.
    private suspend fun draft(pubky: String) = ComposerDraftStore(context).read(pubky)

    private fun drafts(): List<String> = File(context.noBackupFilesDir, "composer-drafts").list().orEmpty().toList()

    // The testnet

    /** [pubky] has a profile, settings that do not blur, and one muted account. */
    private class Account(val pubky: String, val muted: String)

    private suspend fun newAccount(): Account = account("account")

    /** The one an earlier process made. */
    private suspend fun currentAccount(): Account = account("current")

    private suspend fun account(command: String): Account {
        val (pubky, muted) = ask(command).split(' ')
        return Account(pubky, muted)
    }

    private suspend fun ask(command: String): String = withContext(Dispatchers.IO) { runner.control.ask(command) }

    private suspend fun mints(): Int = ask("mints").toInt()

    // The device's records

    /** Everything the app keeps for [Account], but for a pending sign-in. Prints no secret. */
    private data class Records(
        val session: StoredSession?,
        val migration: MigrationRecord,
        val profileMarked: Boolean,
        val preferences: SavedPreferences?,
    )

    /** Null only when there is none: a record that cannot be read is a failure. */
    private suspend fun session(): StoredSession? = when (val read = sessions.read()) {
        is SessionRead.Supported -> read.session
        SessionRead.Absent -> null
        else -> throw AssertionError("the session: ${read::class.simpleName}")
    }

    /** As [session]. */
    private suspend fun pending(): PendingFlowRecord? = when (val read = pendingFlows.read()) {
        is PendingFlowRead.Found -> read.record
        PendingFlowRead.Absent -> null
        else -> throw AssertionError("the pending sign-in: ${read::class.simpleName}")
    }

    /** Neither the record, nor its file or temporary file, nor its key. */
    private suspend fun nothingPending(): Boolean =
        pending() == null && files().none { it.name.startsWith("pending-flow") } && aliases(PENDING_KEYS).isEmpty()

    private suspend fun records(account: Account) = Records(
        session(),
        MigrationRecordStore(context).read(account.pubky),
        ProfileMarkStore(context).isMarked(account.pubky),
        ViewerPreferencesStore(context).read(account.pubky),
    )

    private suspend fun assertAllRecords(account: Account): Records = records(account).also {
        assertEquals(account.pubky, it.session?.pubky)
        assertTrue("migrated", it.migration.isTrusted(RustGrantClient().migrationRevision()))
        assertTrue("the profile is marked", it.profileMarked)
        assertNotNull(it.preferences)
        assertEquals(1, aliases(SESSION_KEYS).size)
    }

    /** The homeserver answered both halves, and the copy of that answer is on disk: no read or write of it goes on. */
    private suspend fun assertPreferencesSaved(account: Account) {
        val expected =
            ViewerPreferencesState.Known(account.pubky, blursModerated = false, mutedAuthors = setOf(account.muted), isFresh = true)
        val known = withTimeoutOrNull(TIMEOUT) { graph.preferences.state.first { it == expected } }
        assertEquals(expected, known ?: graph.preferences.state.value)
        val saved = SavedPreferences(ViewerSettings(blursModerated = false, updatedAt = 1, version = 1), setOf(account.muted))
        eventually("the preferences are saved") { ViewerPreferencesStore(context).read(account.pubky) == saved }
    }

    /** What is left in the directories of the session, the pending sign-in, the migration, the profile marks and the preferences. */
    private fun files(): List<File> = listOf("session", "migration", "profile-exists", "viewer-preferences")
        .flatMap { File(context.noBackupFilesDir, it).listFiles().orEmpty().toList() }

    private fun aliases(prefix: String): List<String> =
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.aliases().toList().filter { it.startsWith(prefix) }

    // Steps and waits

    private fun step(body: suspend CoroutineScope.() -> Unit) = runBlocking(block = body)

    private suspend fun <T> onMain(action: suspend () -> T): T = withContext(Dispatchers.Main) { action() }

    private suspend fun start() = onMain { engine.start() }

    private suspend fun openedLink(): String =
        withTimeoutOrNull(TIMEOUT) { opened.receive() } ?: throw AssertionError("no wallet was asked")

    /** The first state of type [S] from now on. */
    private suspend inline fun <reified S : AccountState> state(timeout: Duration = TIMEOUT): S {
        val found = withTimeoutOrNull(timeout) { engine.state.first { it is S } }
        return found as S? ?: throw AssertionError("not ${S::class.simpleName} in $timeout: ${engine.state.value}")
    }

    private suspend fun eventually(what: String, condition: suspend () -> Boolean) {
        withTimeoutOrNull(TIMEOUT) {
            while (!condition()) delay(50.milliseconds)
            true
        } ?: fail("not in $TIMEOUT: $what")
    }

    private companion object {
        val TIMEOUT = 30.seconds
        val SIGN_IN_TIMEOUT = 60.seconds
        const val CONCURRENT_READS = 8
        const val SESSION_KEYS = "app.pubky.session."
        const val PENDING_KEYS = "app.pubky.pending-flow."

        const val PARENT = "Synthetic, answered and reposted"
        const val ANSWERED = "Synthetic answer, answered"
        const val KEPT = "Synthetic, kept as a draft"
        const val WITH_FILES = "Synthetic, with a photo and a document"
        const val SHARED_LABEL = "shared"
        const val NEWCOMER = "Synthetic newcomer"
        const val OLD_FILE = "Synthetic, from before social v1"

        /** No text, so that nothing on the way may take it for one. */
        val DOCUMENT = "%PDF-1.4\n".encodeToByteArray() + ByteArray(2_048) { it.toByte() } + "\n%%EOF\n".encodeToByteArray()
        const val DOCUMENT_NAME = "Synthetic.pdf"
        const val LATE = "Synthetic, on its way #late"

        /** What the testnet writes for every account (`SETTINGS` in device.rs). */
        const val SETTINGS = """{"privacy":{"blurCensored":false},"updatedAt":1,"version":1}"""
    }
}
