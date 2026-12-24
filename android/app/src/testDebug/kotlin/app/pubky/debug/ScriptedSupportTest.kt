package app.pubky.debug

import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import app.pubky.account.FakeClock
import app.pubky.attachments.FakeMediaFiles
import app.pubky.compose.ComposerDraftStore
import app.pubky.compose.Composers
import app.pubky.compose.FakeSocialObjects
import app.pubky.compose.OwnPosts
import app.pubky.nexus.CrateRulesV1MediaNames
import app.pubky.nexus.NexusCache
import app.pubky.nexus.NexusClient
import app.pubky.nexus.NexusEndpoints
import app.pubky.nexus.NexusReader
import app.pubky.nexus.NexusRepository
import app.pubky.session.InMemoryPendingFlowStore
import app.pubky.session.InMemorySessionStore
import app.pubky.session.SessionLogin
import app.pubky.signup.InMemoryPendingInviteStore
import app.pubky.support.ReportIssue
import app.pubky.support.Support
import app.pubky.support.SupportForm
import app.pubky.support.SupportOutcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.util.concurrent.Executors

/**
 * The synthetic feed's messages to the support desk stay in the app. Every connection a client of this process would open goes to a proxy on
 * this machine, which refuses it and counts it: a mistake shows here, and reaches nobody.
 */
class ScriptedSupportTest {
    @get:Rule
    val disk = TemporaryFolder()
    private val proxy = MockWebServer()

    /** One thread, as the app's. What the accounts leave running on it ends with the test. */
    private val main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + main)
    private val before: ProxySelector? = ProxySelector.getDefault()

    @Before
    fun catchConnections() {
        proxy.start()
        repeat(10) { proxy.enqueue(MockResponse.Builder().code(403).build()) }
        ProxySelector.setDefault(
            object : ProxySelector() {
                override fun select(uri: URI?) = listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress(proxy.hostName, proxy.port)))

                override fun connectFailed(uri: URI?, address: SocketAddress?, error: IOException?) = Unit
            },
        )
    }

    @After
    fun letGo() {
        scope.cancel()
        main.close()
        ProxySelector.setDefault(before)
        proxy.close()
    }

    private fun supportOf(composers: Composers.Factory, login: SessionLogin): Support {
        val repository = NexusRepository(
            NexusClient(SyntheticNexus(latencyMillis = 0)),
            NexusEndpoints(SyntheticNexus.CONFIGURATION),
            CrateRulesV1MediaNames,
            NexusCache(disk.newFolder()),
        )
        val reader = NexusReader(login.owner, repository)
        return checkNotNull(composers.composers(reader, OwnPosts(reader, login), login).support)
    }

    private suspend fun SupportForm.settle() = withTimeout(10_000) { while (isSubmitting) delay(1) }

    @Test
    fun aMessageOfTheSyntheticFeedIsAnsweredInTheAppAndOpensNoConnection() = runBlocking(main) {
        val writes = ScriptedWrites(latencyMillis = 0)
        writes.support.toRefuse.set(1)
        val drafts = ComposerDraftStore(disk.newFolder(), Dispatchers.IO)
        val support = supportOf(writes.composers(drafts, scope, objects = FakeSocialObjects()), writes.login)
        support.openFeedback()
        val form = checkNotNull(support.feedback).form
        form.text.field.setTextAndPlaceCursorAtEnd("Hello")
        form.submit()
        form.settle()
        assertEquals("no connection was tried", 0, proxy.requestCount)
        assertTrue("the first is refused, as asked", form.failure is SupportOutcome.Refused)
        form.submit()
        form.settle()
        assertTrue(form.isSent)
        val message = ScriptedSupport.Message(
            "https://synthetic-web.invalid/api/feedback",
            """{"pubky":"${SyntheticNexus.VIEWER.id}","comment":"Hello","name":"${SyntheticNexus.VIEWER.name}"}""",
        )
        assertEquals(listOf(message, message), writes.support.received)
        val printed = writes.support.received.toString()
        for (secret in listOf("Hello", SyntheticNexus.VIEWER.id, SyntheticNexus.VIEWER.name)) assertFalse("what was sent is not printed", secret in printed)

        checkNotNull(support.feedback).cancel()
        support.openReport("https://pubky.app/post/a/1")
        val report = checkNotNull(support.report)
        report.choose(ReportIssue.VIOLENCE)
        report.goOn {}
        report.form.text.field.setTextAndPlaceCursorAtEnd("Hello")
        report.submit()
        report.form.settle()
        assertTrue(report.form.isSent)
        assertEquals("https://synthetic-web.invalid/api/report", writes.support.received.last().url)
        assertEquals(0, proxy.requestCount)
    }

    @Test
    fun norDoesOneOfAScriptedAccount() = runBlocking(main) {
        val account = ScriptedAccount(
            script = AccountScript.SIGN_IN,
            scope = scope,
            directory = disk.newFolder(),
            sessionStore = InMemorySessionStore(),
            pendingFlowStore = InMemoryPendingFlowStore(),
            inviteStore = InMemoryPendingInviteStore(),
            clock = FakeClock { 0 },
            ioDispatcher = Dispatchers.IO,
        )
        val support = supportOf(account.composers(FakeSocialObjects(), FakeMediaFiles(), scratch = null), SessionLogin(SyntheticNexus.VIEWER.id, epoch = 1))
        support.openFeedback()
        val form = checkNotNull(support.feedback).form
        form.text.field.setTextAndPlaceCursorAtEnd("Hello")
        form.submit()
        form.settle()
        assertEquals(0, proxy.requestCount)
        assertTrue(form.isSent)
    }
}
