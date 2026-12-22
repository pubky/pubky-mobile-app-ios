package app.pubky.rustadapter.testhooks

import android.net.http.X509TrustManagerExtensions
import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import java.net.InetAddress
import java.security.KeyStore
import java.security.cert.CertPathValidator
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateFactory
import java.security.cert.PKIXBuilderParameters
import java.security.cert.PKIXRevocationChecker
import java.security.cert.X509Certificate
import java.util.EnumSet
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * What Android's revocation check does with a server certificate shaped as Let's Encrypt's are since 2025, the shape
 * pkarr.pubky.app and pkarr.pubky.org serve: a CRL distribution point (an `http://` URL), a CA issuers URL, and no OCSP
 * responder and no stapled OCSP response.
 *
 * rustls-platform-verifier 0.7.0's Android component (`CertificateVerifier.verifyCertificateChain`, component 0.1.1)
 * checks revocation only for a chain that ends in a root of the system store, and a test CA cannot be one without
 * changing the system image; for any other root it stops before. So this runs the component's revocation step itself,
 * line for line, over a chain to a test CA: the trust manager over a key store, `checkServerTrusted`, then
 * `PKIXRevocationChecker` with `SOFT_FAIL` and `ONLY_END_ENTITY` over the chain it returned. Its failure is what the
 * component reports as `Revoked`. The CRL is served on loopback, once where the test APK's network security config
 * allows cleartext (127.0.0.1) and once where it does not (`localhost`), which is where any app that allows no cleartext
 * is, the Pubky app included.
 *
 * This is why the crate gives pkarr a relay client that does not use that verifier on Android ([RelayClientTlsTest]).
 */
@RunWith(AndroidJUnit4::class)
class RelayCertificateShapeTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(120)

    @Test
    fun aCrlOnlyCertificatePassesOnlyWhenItsCrlCanBeFetched() {
        val ca = TestCa("Pubky test CA, revocation")
        LoopbackHttpServer(mapOf(ALLOWED to ca.emptyCrl().encoded, BLOCKED to ca.emptyCrl().encoded)).use { crls ->
            fun leaf(host: String, path: String) = ca.issue(
                listOf("relay.invalid"),
                listOf(InetAddress.getByName("127.0.0.1")),
                crlUrl = "http://$host:${crls.port}$path",
                caIssuersUrl = "http://$host:${crls.port}/ca.der",
            ).chain

            val reachable = revocationFailure(ca.certificate, leaf("127.0.0.1", ALLOWED))
            val blocked = revocationFailure(ca.certificate, leaf("localhost", BLOCKED))
            report("CRL reachable: ${describe(reachable)}; fetches ${crls.requests(ALLOWED)}")
            report("CRL blocked by the network security config: ${describe(blocked)}; fetches ${crls.requests(BLOCKED)}")

            // With its CRL fetched (over cleartext HTTP) and listing nothing, the certificate passes.
            assertNull("refused with a reachable CRL: ${describe(reachable)}", reachable)
            assertEquals("CRL fetches", 1, crls.requests(ALLOWED))
            // Without it: no OCSP responder is a hard failure, the CRL fallback cannot recover it, and the component
            // would answer Revoked.
            assertTrue("passed without its CRL", blocked != null)
            assertEquals("CRL fetches that reached the server", 0, crls.requests(BLOCKED))
            assertEquals(describe(blocked), CertPathValidatorException.BasicReason.UNSPECIFIED, blocked!!.reason)
        }
    }

    /** rustls-platform-verifier's Android component from `checkServerTrusted` on, with [root] as the only anchor. */
    private fun revocationFailure(root: X509Certificate, chain: List<X509Certificate>): CertPathValidatorException? {
        val keystore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null)
            setCertificateEntry("root", root)
        }
        val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(keystore) }
        val trustManager = X509TrustManagerExtensions(factory.trustManagers.filterIsInstance<X509TrustManager>().first())
        val validChain = trustManager.checkServerTrusted(chain.toTypedArray(), "RSA", "relay.invalid")

        val parameters = PKIXBuilderParameters(keystore, null)
        val validator = CertPathValidator.getInstance("PKIX")
        val revocationChecker = validator.revocationChecker as PKIXRevocationChecker
        revocationChecker.options = EnumSet.of(
            PKIXRevocationChecker.Option.SOFT_FAIL,
            PKIXRevocationChecker.Option.ONLY_END_ENTITY,
        )
        parameters.certPathCheckers = listOf(revocationChecker)
        parameters.isRevocationEnabled = false
        return try {
            validator.validate(CertificateFactory.getInstance("X.509").generateCertPath(validChain), parameters)
            null
        } catch (error: CertPathValidatorException) {
            error
        }
    }

    private fun describe(error: CertPathValidatorException?) =
        if (error == null) "passed" else "${error.reason}: ${error.message}"

    private fun report(line: String) {
        InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply { putString("stream", "$line\n") })
    }

    private companion object {
        const val ALLOWED = "/allowed.crl"
        const val BLOCKED = "/blocked.crl"
    }
}
