package app.pubky.rustadapter

import org.junit.Assert.assertFalse
import org.junit.Test

class SignInRequestTest {
    @Test
    fun aRequestNeverPrintsItsLinks() {
        val request = SignInRequest(
            capabilities = "/pub/pubky.app/:rw",
            clientId = "pubky.app",
            relay = "https://relay.invalid/inbox",
            source = "Pubky App",
            successLink = "SENTINEL-SUCCESS",
            errorLink = "SENTINEL-ERROR",
            cancelLink = "SENTINEL-CANCEL",
        )
        for (link in listOf("SENTINEL-SUCCESS", "SENTINEL-ERROR", "SENTINEL-CANCEL")) assertFalse(link, link in "$request")
    }
}
