package app.pubky.signup

import app.pubky.auth.AuthSigner

/** Writes down in [done] what the sign-up's screens ask for. */
class RecordingSignup(private val done: MutableList<String>) : SignupActions {
    override fun open() { done += "open" }
    override fun leave() { done += "leave" }
    override fun receiveCode() { done += "receive" }
    override fun typePhone(text: String) { done += "phone $text" }
    override fun backToSelection() { done += "back" }
    override fun sendCode() { done += "send" }
    override fun typeCode(text: String) { done += "code $text" }
    override fun verifyCode() { done += "verify" }
    override fun resend() { done += "resend" }
    override fun continueWith(signer: AuthSigner) { done += "continue $signer" }
    override fun startOver() { done += "start over" }
}
