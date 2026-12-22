package app.pubky.rustadapter

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith

/**
 * [RustGrantClient] against the real library, loaded and never initialised as in [BindingLifetimeTest]: the crate's TLS
 * gate stays closed, so nothing reaches a network and no flow or session can be made here.
 */
@RunWith(AndroidJUnit4::class)
class RustGrantClientTest {
    private val client = RustGrantClient()

    @Test
    fun capabilitiesAreComparedByTheCrate() {
        val required = "/pub/pubky.app/:rw,/priv/social/v1/:rw"
        assertTrue(client.covers(listOf("/pub/pubky.app/:rw", "/priv/social/v1/:rw"), required))
        assertTrue("a root grant covers all", client.covers(listOf("/:rw"), required))
        assertFalse(client.covers(listOf("/pub/pubky.app/:rw"), required))
        assertFalse("read only", client.covers(listOf("/pub/pubky.app/:rw", "/priv/social/v1/:r"), required))
        assertFalse("malformed", client.covers(listOf("/:rw", "not a capability"), required))
        assertFalse("not valid Unicode", client.covers(listOf("/\ud800/:rw"), required))
    }

    @Test
    fun theTransformRevisionIsTheCrates() = assertEquals(4L, client.migrationRevision())

    @Test
    fun aCrateThatIsNotInitialisedAnswersNetworkFromEveryStart() = runBlocking {
        val request = SignInRequest(
            capabilities = "/pub/pubky.app/:rw",
            clientId = "pubky.app",
            relay = "https://relay.invalid/inbox",
            source = "Pubky App",
            successLink = "synthetic://auth/success",
            errorLink = "synthetic://auth/error",
            cancelLink = "synthetic://auth/cancel",
        )
        assertNetwork { client.startSignIn(request) }
        assertNetwork { client.restoreFlow("not a saved flow") }
        assertNetwork { client.restoreSession("not a secret") }
    }

    @Test
    fun textThatIsNotUnicodeIsInvalid() = runBlocking {
        try {
            client.restoreSession("\ud800")
            fail("restored a session")
        } catch (expected: GrantException.Invalid) {
        }
    }

    private suspend fun assertNetwork(call: suspend () -> AutoCloseable) {
        try {
            call().close()
            fail("the closed gate let a call through")
        } catch (expected: GrantException.Network) {
        }
    }

    companion object {
        @JvmStatic
        @BeforeClass
        fun loadTheLibraryOnly() {
            System.loadLibrary("pubky_app_specs_ffi")
        }
    }
}
