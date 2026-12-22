package app.pubky.rustadapter.testhooks

import android.security.NetworkSecurityPolicy
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.pubky.rustadapter.ffi.testhooks.testHooksRelayGet
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import java.net.InetAddress

/**
 * The client the crate gives pkarr for relay requests on Android (`src/relay_tls.rs`), against a loopback server whose
 * certificate has the relays' shape: a CRL over `http://` that cleartext rules block, and no OCSP responder.
 * [RelayCertificateShapeTest] shows Android's own revocation check refusing that shape.
 *
 * This class never initialises the test library: [PlatformTlsTest] must find the TLS gate closed. It does not prove that
 * the client works without `nativeInit`, because another test in the same process may have called it first.
 */
@RunWith(AndroidJUnit4::class)
class RelayClientTlsTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(120)

    @Test
    fun aCrlOnlyCertificateIsAcceptedWithoutItsCrlAndOnlyFromATrustedRoot() = runBlocking {
        TestHooksPlatform.load()
        assertFalse(NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted("localhost"))
        val ca = TestCa("Pubky test CA, relay client")
        LoopbackHttpServer(mapOf(CRL to ca.emptyCrl().encoded)).use { crls ->
            val leaf = ca.issue(
                listOf("relay.invalid"),
                listOf(InetAddress.getByName("127.0.0.1")),
                crlUrl = "http://localhost:${crls.port}$CRL",
                caIssuersUrl = "http://localhost:${crls.port}/ca.der",
            )
            LoopbackTlsServer(leaf).use { server ->
                val trusted = testHooksRelayGet(server.url("127.0.0.1"), ca.certificate.encoded, TIMEOUT_MS)
                assertEquals("refused: ${trusted.errorChain}", 204.toUShort(), trusted.status)
                assertEquals("server failures: ${server.failures}", 1, server.handshakes.get())

                // The app's own roots: a private CA is not one of them.
                val bundled = testHooksRelayGet(server.url("127.0.0.1"), null, TIMEOUT_MS)
                assertNull("accepted with status ${bundled.status}", bundled.status)
                assertTrue("${bundled.errorChain}", bundled.errorChain.any { "UnknownIssuer" in it })
            }
            assertEquals("CRL fetches", 0, crls.requests(CRL))
        }
    }

    private companion object {
        const val CRL = "/relay.crl"
        const val TIMEOUT_MS = 30_000uL
    }
}
