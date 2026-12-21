package app.pubky

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.rustadapter.PubkyCore
import app.pubky.rustadapter.PublicReadException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The shared Rust crate inside the app, as the app starts it. CI runs this against the minified (R8) build on an x86_64
 * emulator: library loading, the JNI initialisation, UniFFI's contract check, an async call through JNA and its typed
 * error, the open TLS gate and a client that could be built, and the TLS verifier's Kotlin component, after R8. Makes no
 * HTTP request: the reads below are refused before one. Building the client starts the crate's DHT node, which may send
 * UDP bootstrap packets.
 */
@RunWith(AndroidJUnit4::class)
class RustCrateSmokeTest {
    private val application: PubkyApplication
        get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as PubkyApplication

    @Test
    fun applicationStartInitialisedTheCrateOnce() {
        assertTrue(PubkyCore.isInitialized)
        // PubkyCore returns early once initialised, so this second call reaches neither the JNI init nor the loader.
        PubkyCore.initialize(application)
        assertTrue(PubkyCore.isInitialized)
    }

    @Test
    fun anAsyncCallCrossesTheBindingsAndReturnsATypedError() {
        val reads = application.container.publicReads
        runBlocking {
            for (call in listOf<suspend () -> Any>({ reads.get("garbage") }, { reads.list("garbage/") })) {
                try {
                    call()
                    fail("a bad address was accepted")
                } catch (expected: PublicReadException.Invalid) {
                    // The crate builds its HTTP client before it parses the address, so reaching the parse proves the
                    // TLS gate was open and the client could be built (either failure answers Unreachable; without
                    // the INTERNET permission the client cannot be built). Refused before any request.
                }
            }
        }
    }

    @Test
    fun theTlsVerifiersKotlinComponentSurvivesR8() {
        // The Rust verifier loads this class through the application's class loader and calls this method by name.
        val verifier = Class.forName("org.rustls.platformverifier.CertificateVerifier", false, application.classLoader)
        val method = verifier.declaredMethods.single { it.name == "verifyCertificateChain" }
        assertEquals("org.rustls.platformverifier.VerificationResult", method.returnType.name)
    }
}
