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
 * error, and the TLS verifier's Kotlin component, after R8. Makes no HTTP request: the read below is refused before one.
 */
@RunWith(AndroidJUnit4::class)
class RustCrateSmokeTest {
    private val application: PubkyApplication
        get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as PubkyApplication

    @Test
    fun applicationStartInitialisedTheCrateOnce() {
        assertTrue(PubkyCore.isInitialized)
        // A second call is a no-op, not a second JNI initialisation or library load.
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
                    // Refused by the crate before any request.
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
