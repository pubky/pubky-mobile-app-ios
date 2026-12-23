package app.pubky.rustadapter

import app.pubky.rustadapter.ffi.FlowKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class SignInRequestTest {
    @Test
    fun aRequestNeverPrintsItsLinksOrItsCode() {
        val request = request(SignUpTarget("SENTINEL-HOMESERVER", "SENTINEL-CODE"))
        val secrets = listOf("SENTINEL-SUCCESS", "SENTINEL-ERROR", "SENTINEL-CANCEL", "SENTINEL-CODE")
        for (text in secrets) assertFalse(text, text in "$request ${request.signUp}")
    }

    @Test
    fun onlyARequestWithATargetIsASignUp() {
        assertEquals(FlowKind.Signin, request(null).flowKind())
        assertEquals(FlowKind.Signup(homeserver = "homeserver", invite = "code"), request(SignUpTarget("homeserver", "code")).flowKind())
    }

    private fun request(signUp: SignUpTarget?) = SignInRequest(
        capabilities = "/pub/pubky.app/:rw",
        clientId = "pubky.app",
        relay = "https://relay.invalid/inbox",
        source = "Pubky App",
        successLink = "SENTINEL-SUCCESS",
        errorLink = "SENTINEL-ERROR",
        cancelLink = "SENTINEL-CANCEL",
        signUp = signUp,
    )
}
