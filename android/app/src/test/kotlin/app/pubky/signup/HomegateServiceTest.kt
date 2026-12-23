package app.pubky.signup

import app.pubky.signup.FakeHomegate.Answer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/** iOS `HomegateServiceTests`: one request per call, and what each answer means. */
class HomegateServiceTest {
    private val http = FakeHomegate()
    private val service = HomegateService(http)

    private fun availability(status: Int?) = runBlocking {
        http.info = listOf(Answer(status))
        service.smsAvailability()
    }

    private fun send(status: Int?, body: String = "") = runBlocking {
        http.send = listOf(Answer(status, body))
        service.sendCode(NUMBER)
    }

    private fun validate(status: Int?, body: String = "") = runBlocking {
        http.validate = listOf(Answer(status, body))
        service.validateCode(SMS_CODE, NUMBER)
    }

    @Test
    fun theInfoIsOneGetWithoutABody() {
        availability(200)
        val request = http.requests.single()
        assertEquals("GET", request.method)
        assertEquals("https://homegate.pubky.app/sms_verification/info", request.url)
        assertNull(request.body)
    }

    @Test
    fun onlyA403MeansTheCountryIsRefused() {
        val expected = mapOf(
            200 to SmsAvailability.AVAILABLE,
            204 to SmsAvailability.AVAILABLE,
            403 to SmsAvailability.GEOBLOCKED,
            404 to SmsAvailability.UNAVAILABLE,
            500 to SmsAvailability.UNAVAILABLE,
            null to SmsAvailability.UNAVAILABLE,
        )
        for ((status, availability) in expected) assertEquals("$status", availability, availability(status))
    }

    @Test
    fun aSendIsOnePostWithTheNumberAlone() {
        assertEquals(SendCodeOutcome.SENT, send(200))
        val request = http.requests.single()
        assertEquals("POST", request.method)
        assertEquals("https://homegate.pubky.app/sms_verification/send_code", request.url)
        assertEquals("""{"phoneNumber":"$NUMBER"}""", request.body?.decodeToString())
    }

    @Test
    fun eachAnswerToASendHasItsMeaning() {
        val expected = mapOf(
            200 to SendCodeOutcome.SENT,
            204 to SendCodeOutcome.SENT,
            403 to SendCodeOutcome.BLOCKED,
            429 to SendCodeOutcome.RATE_LIMITED,
            400 to SendCodeOutcome.FAILED,
            415 to SendCodeOutcome.FAILED,
            422 to SendCodeOutcome.FAILED,
            500 to SendCodeOutcome.FAILED,
            null to SendCodeOutcome.UNREACHABLE,
        )
        for ((status, outcome) in expected) assertEquals("$status", outcome, send(status, "what an error says is not read"))
    }

    @Test
    fun aCheckIsOnePostWithTheNumberAndTheCode() {
        validate(200, FakeHomegate.valid())
        val request = http.requests.single()
        assertEquals("POST", request.method)
        assertEquals("https://homegate.pubky.app/sms_verification/validate_code", request.url)
        assertEquals("""{"phoneNumber":"$NUMBER","code":"$SMS_CODE"}""", request.body?.decodeToString())
    }

    @Test
    fun aFailedSendOrCheckIsNotRepeated() {
        for (status in listOf(500, 503, 408, null)) {
            http.requests.clear()
            send(status)
            validate(status)
            assertEquals("$status", listOf(1, 1), listOf(http.to("send_code").size, http.to("validate_code").size))
        }
    }

    @Test
    fun aValidCodeGivesTheSignupCodeWhetherSaidAsAWordOrAValue() {
        val expected = ValidateCodeOutcome.Valid(SIGNUP_CODE)
        assertEquals(expected, validate(200, FakeHomegate.valid()))
        assertEquals(expected, validate(200, """{"valid":true,"signupCode":"$SIGNUP_CODE"}"""))
    }

    @Test
    fun aWrongCodeOrAValidOneWithoutASignupCodeIsInvalid() {
        val bodies = listOf("""{"valid":"false"}""", """{"valid":false}""", "{}", """{"valid":"true"}""", """{"valid":"true","signupCode":""}""")
        for (body in bodies) assertEquals(body, ValidateCodeOutcome.Invalid, validate(200, body))
    }

    @Test
    fun everyOtherAnswerToACheckIsAFailure() {
        for ((status, body) in listOf(422 to "", 429 to "", 500 to "", 200 to "not json", 200 to "", null to "")) {
            assertEquals("$status $body", ValidateCodeOutcome.Failed, validate(status, body))
        }
    }

    @Test
    fun nothingOnTheWayPrintsANumberOrACode() {
        validate(200, FakeHomegate.valid())
        val printed = listOf(
            http.requests.single(),
            HomegateResponse(200, FakeHomegate.valid().encodeToByteArray()),
            ValidateCodeOutcome.Valid(SIGNUP_CODE),
            INVITE,
            PendingInvite(HOMESERVER, SIGNUP_CODE, 1),
            PendingInviteRead.Found(PendingInvite(HOMESERVER, SIGNUP_CODE, 1)),
            SignupState(SignupStep.CODE, phoneInput = NUMBER, phoneNumber = NUMBER, code = SMS_CODE),
        ).joinToString()
        for (secret in listOf(NUMBER, SMS_CODE, SIGNUP_CODE)) assertFalse(printed, secret in printed)
    }
}
