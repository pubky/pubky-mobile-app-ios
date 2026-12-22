package app.pubky.rustadapter.testhooks

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.rustadapter.ffi.testhooks.AppException
import app.pubky.rustadapter.ffi.testhooks.TestHooksHttpsResult
import app.pubky.rustadapter.ffi.testhooks.testHooksHttpsGet
import app.pubky.rustadapter.ffi.testhooks.testHooksTlsGateOpen
import kotlinx.coroutines.runBlocking
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.BeforeClass
import org.junit.FixMethodOrder
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters
import java.net.InetAddress
import kotlin.time.Duration.Companion.days

/**
 * Real TLS handshakes through rustls-platform-verifier on the device: reqwest's default TLS, through the crate's TLS
 * gate, against a loopback server this test controls. No client the app builds uses that verifier on Android any more
 * (relay requests: [RelayClientTlsTest]); this keeps its set-up tested, for one that would fall back to the default. No public network and no public CA: the server's certificates come from a CA made for this run
 * ([TestCa]) and installed as a user CA through a device owner ([DeviceOwnerCa]), the only way to make the verifier
 * trust it (see there).
 *
 * The test library's TLS gate is per process and opens once, so the first test (by name) checks the closed gate and
 * opens it; the others need it open.
 */
@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class PlatformTlsTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(120)

    @Test
    fun a_aCallBeforeInitialisationAnswersNetworkAndTheSameCallConnectsAfterALateInit() = runBlocking {
        TestHooksPlatform.load()
        assertFalse(
            "the test library's TLS gate is already open: this test must run first in its process",
            testHooksTlsGateOpen(),
        )
        LoopbackTlsServer(trusted.issue(listOf("localhost"), listOf(LOOPBACK))).use { server ->
            try {
                testHooksHttpsGet(server.url("localhost"), TIMEOUT_MS)
                fail("a request went out before initialisation")
            } catch (expected: AppException.Network) {
                // The closed gate: no client, no TLS, no crash.
            }
            TestHooksPlatform.initialize(InstrumentationRegistry.getInstrumentation().targetContext)
            assertTrue(testHooksTlsGateOpen())
            assertHandshakeCompleted(testHooksHttpsGet(server.url("localhost"), TIMEOUT_MS), server)
            // The refused call before initialisation never connected.
            assertEquals(1, server.accepted.get())
        }
    }

    @Test
    fun b_aServerCertificateForAnIpAddressIsAcceptedForThatAddress() = runBlocking {
        initialized()
        LoopbackTlsServer(trusted.issue(emptyList(), listOf(LOOPBACK))).use { server ->
            assertHandshakeCompleted(testHooksHttpsGet(server.url("127.0.0.1"), TIMEOUT_MS), server)
        }
    }

    @Test
    fun c_aCertificateFromAnUntrustedIssuerIsRefused() = runBlocking {
        initialized()
        LoopbackTlsServer(untrusted.issue(listOf("localhost"), listOf(LOOPBACK))).use { server ->
            assertRefused(testHooksHttpsGet(server.url("localhost"), TIMEOUT_MS), server, "UnknownIssuer")
        }
    }

    @Test
    fun d_aCertificateForAnotherHostIsRefused() = runBlocking {
        initialized()
        LoopbackTlsServer(trusted.issue(listOf("relay.invalid"))).use { server ->
            assertRefused(testHooksHttpsGet(server.url("localhost"), TIMEOUT_MS), server, "NotValidForName")
        }
    }

    @Test
    fun e_anExpiredCertificateIsRefused() = runBlocking {
        initialized()
        val expired = trusted.issue(listOf("localhost"), validFrom = (-2).days, validFor = 1.days)
        LoopbackTlsServer(expired).use { server ->
            assertRefused(testHooksHttpsGet(server.url("localhost"), TIMEOUT_MS), server, "Expired")
        }
    }

    private fun initialized() {
        TestHooksPlatform.initialize(InstrumentationRegistry.getInstrumentation().targetContext)
        assertTrue(testHooksTlsGateOpen())
    }

    private fun assertHandshakeCompleted(result: TestHooksHttpsResult, server: LoopbackTlsServer) {
        assertEquals("refused: ${result.errorChain}", 204.toUShort(), result.status)
        assertEquals("server failures: ${server.failures}", 1, server.handshakes.get())
    }

    private fun assertRefused(result: TestHooksHttpsResult, server: LoopbackTlsServer, reason: String) {
        assertNull("accepted with status ${result.status}", result.status)
        assertTrue("refused for another reason: ${result.errorChain}", result.errorChain.any { reason in it })
        // The client refused first; the server's side of that connection ends a moment later.
        assertTrue("the server's handshake attempt did not end", server.awaitFinished(1, SERVER_WAIT_SECONDS))
        assertEquals("connections the server accepted", 1, server.accepted.get())
        assertEquals("the server completed a handshake", 0, server.handshakes.get())
    }

    companion object {
        private const val TIMEOUT_MS = 30_000uL
        private const val SERVER_WAIT_SECONDS = 30L
        private val LOOPBACK: InetAddress = InetAddress.getByName("127.0.0.1")

        private lateinit var trusted: TestCa
        private lateinit var untrusted: TestCa
        private var installed: DeviceOwnerCa? = null

        @JvmStatic
        @BeforeClass
        fun installTheTestCa() {
            trusted = TestCa("Pubky test CA, trusted")
            untrusted = TestCa("Pubky test CA, never installed")
            installed = DeviceOwnerCa.install(trusted.certificate)
        }

        @JvmStatic
        @AfterClass
        fun removeTheTestCa() {
            installed?.close()
        }
    }
}
