package app.pubky.signup

import app.pubky.account.AccountState
import app.pubky.account.FakeClock
import app.pubky.account.MainLikeDispatcher
import app.pubky.account.RestoreFailure
import app.pubky.auth.AuthSigner
import app.pubky.session.SessionLogin
import app.pubky.session.StoreFailure
import app.pubky.signup.FakeHomegate.Answer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.util.UUID
import kotlin.time.Duration.Companion.seconds

/** iOS `FairAccessModelTests`, over virtual time. Each test runs with both dispatchers, as the engine's do. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(Parameterized::class)
class SignupTest(private val isImmediate: Boolean) {
    private val failure = StoreFailure(StoreFailure.Source.KEYSTORE, "Fake")

    private inner class Rig(test: TestScope, saved: (now: Long) -> PendingInvite?) {
        val scope = CoroutineScope(
            SupervisorJob() + StandardTestDispatcher(test.testScheduler).let { if (isImmediate) MainLikeDispatcher(it) else it },
        )
        val clock = FakeClock { test.currentTime }
        val homegate = FakeHomegate()
        val invites = InMemoryPendingInviteStore(saved(clock.wallMillis()))
        val account = MutableStateFlow<AccountState>(AccountState.SignedOut())
        val asked = mutableListOf<Pair<AuthSigner, SignupInvite>>()
        val unsaved = mutableListOf<PendingInvite?>()
        var dismissed = 0
        val signup = Signup(
            scope = scope,
            homegate = HomegateService(homegate),
            invites = invites,
            homeserver = HOMESERVER,
            clock = clock,
            account = account,
            dismissNotice = { dismissed++ },
            signUp = { signer, invite, unsaved ->
                asked += signer to invite
                this.unsaved += unsaved
            },
        )
        val state get() = checkNotNull(signup.state.value)
    }

    private fun onRig(saved: (now: Long) -> PendingInvite? = { null }, body: suspend TestScope.(Rig) -> Unit) = runTest {
        val rig = Rig(this, saved)
        try {
            body(rig)
        } finally {
            rig.scope.cancel()
        }
    }

    private fun invite(at: Long, homeserver: String = HOMESERVER, code: String = SIGNUP_CODE) = PendingInvite(homeserver, code, at)

    private fun TestScope.open(rig: Rig) {
        rig.signup.open()
        runCurrent()
    }

    private fun TestScope.openPhone(rig: Rig) {
        open(rig)
        rig.signup.receiveCode()
        assertEquals(SignupStep.PHONE, rig.state.step)
    }

    private fun TestScope.send(rig: Rig, number: String = TYPED_NUMBER) {
        rig.signup.typePhone(number)
        rig.signup.sendCode()
        runCurrent()
    }

    private fun TestScope.openCode(rig: Rig) {
        openPhone(rig)
        send(rig)
        assertEquals(SignupStep.CODE, rig.state.step)
    }

    private fun TestScope.verify(rig: Rig, code: String = SMS_CODE) {
        rig.signup.typeCode(code)
        rig.signup.verifyCode()
        runCurrent()
    }

    private fun TestScope.openJoin(rig: Rig) {
        openCode(rig)
        verify(rig)
        assertEquals(SignupStep.JOIN, rig.state.step)
    }

    // Selection

    @Test
    fun aCodeCanBeAskedForOnceTheCheckHasAnswered() = onRig { rig ->
        assertNull(rig.signup.state.value)
        assertTrue(rig.homegate.requests.isEmpty())
        val gate = CompletableDeferred<Unit>().also { rig.homegate.gate = it }
        open(rig)
        assertEquals(1, rig.dismissed)
        assertEquals(SignupState(SignupStep.SELECTION), rig.state)
        rig.signup.receiveCode()
        assertEquals(SignupStep.SELECTION, rig.state.step)

        gate.complete(Unit)
        runCurrent()
        assertEquals(SmsAvailability.AVAILABLE, rig.state.availability)
        rig.signup.receiveCode()
        assertEquals(SignupStep.PHONE, rig.state.step)
        rig.signup.backToSelection()
        runCurrent()
        assertEquals("the answer is kept", 1, rig.homegate.requests.size)
    }

    @Test
    fun aRefusedCountryIsAnAnswerAndIsKept() = onRig { rig ->
        rig.homegate.info = listOf(Answer(403))
        open(rig)
        advanceTimeBy(60.seconds)
        assertEquals(SmsAvailability.GEOBLOCKED, rig.state.availability)
        assertEquals(1, rig.homegate.requests.size)
        rig.signup.receiveCode()
        assertEquals(SignupStep.SELECTION, rig.state.step)
    }

    @Test
    fun noAnswerIsAskedForAgainAfterOneTwoAndFourSeconds() = onRig { rig ->
        rig.homegate.info = listOf(Answer(500))
        open(rig)
        for ((wait, requests) in listOf(1 to 2, 2 to 3, 4 to 4)) {
            assertNull(rig.state.availability)
            advanceTimeBy(wait.seconds)
            runCurrent()
            assertEquals(requests, rig.homegate.requests.size)
        }
        assertEquals(SmsAvailability.UNAVAILABLE, rig.state.availability)
        advanceTimeBy(60.seconds)
        assertEquals(4, rig.homegate.requests.size)

        rig.homegate.info = listOf(Answer(200))
        rig.signup.leave()
        assertNull(rig.signup.state.value)
        open(rig)
        assertEquals(SmsAvailability.AVAILABLE, rig.state.availability)
    }

    @Test
    fun leavingStopsTheCheck() = onRig { rig ->
        rig.homegate.info = listOf(Answer(500))
        open(rig)
        rig.signup.leave()
        advanceTimeBy(60.seconds)
        assertEquals(1, rig.homegate.requests.size)
        assertNull(rig.signup.state.value)
    }

    // Phone

    @Test
    fun anInvalidNumberIsSaidOnTheTapAndSendsNothing() = onRig { rig ->
        openPhone(rig)
        rig.signup.typePhone("12015550123")
        assertNull(rig.state.message)
        rig.signup.sendCode()
        runCurrent()
        assertEquals(SignupMessage.INVALID_PHONE, rig.state.message)
        assertTrue(rig.homegate.to("send_code").isEmpty())

        rig.signup.typePhone("12015550123")
        assertEquals("the same text is no edit", SignupMessage.INVALID_PHONE, rig.state.message)
        rig.signup.typePhone(TYPED_NUMBER)
        assertNull(rig.state.message)
        assertTrue(rig.state.isPhoneValid)
    }

    @Test
    fun aSentCodeOpensTheCodeStep() = onRig { rig ->
        openCode(rig)
        assertEquals("""{"phoneNumber":"$NUMBER"}""", rig.homegate.to("send_code").single().body?.decodeToString())
        assertEquals(NUMBER, rig.state.phoneNumber)
        assertEquals(SignupState.CODE_LENGTH, SMS_CODE.length)
        assertEquals("", rig.state.code)
    }

    @Test
    fun eachRefusalOfASendStaysOnTheNumberWithItsMessage() = onRig { rig ->
        openPhone(rig)
        val refusals = listOf(
            403 to SignupMessage.BLOCKED,
            429 to SignupMessage.RATE_LIMITED,
            500 to SignupMessage.SEND_FAILED,
            null to SignupMessage.SEND_UNREACHABLE,
        )
        for ((index, refusal) in refusals.withIndex()) {
            rig.homegate.send = listOf(Answer(refusal.first))
            send(rig)
            advanceTimeBy(60.seconds)
            assertEquals(refusal.second, rig.state.message)
            assertEquals(SignupStep.PHONE, rig.state.step)
            assertFalse(rig.state.isSending)
            assertEquals("never repeated by itself", index + 1, rig.homegate.to("send_code").size)
        }
        rig.signup.backToSelection()
        assertEquals(SignupStep.SELECTION, rig.state.step)
        assertNull(rig.state.message)
    }

    @Test
    fun aSecondTapSendsNothingAndBackWaits() = onRig { rig ->
        openPhone(rig)
        val gate = CompletableDeferred<Unit>().also { rig.homegate.gate = it }
        rig.signup.typePhone(TYPED_NUMBER)
        rig.signup.sendCode()
        rig.signup.sendCode()
        runCurrent()
        rig.signup.sendCode()
        rig.signup.backToSelection()
        runCurrent()
        assertTrue(rig.state.isSending)
        assertFalse(rig.state.canGoBack)
        assertEquals(SignupStep.PHONE, rig.state.step)

        gate.complete(Unit)
        runCurrent()
        rig.signup.sendCode()
        runCurrent()
        assertEquals(SignupStep.CODE, rig.state.step)
        assertEquals(1, rig.homegate.to("send_code").size)
    }

    // Code

    @Test
    fun theCodeIsTheFirstSixDigitsAndNoFewerAreChecked() = onRig { rig ->
        openCode(rig)
        verify(rig, "12345")
        assertTrue(rig.homegate.to("validate_code").isEmpty())
        rig.signup.typeCode("12a3 45-678")
        assertEquals("123456", rig.state.code)
        rig.signup.typeCode("١٢٣")
        assertEquals("", rig.state.code)
    }

    @Test
    fun aSecondTapChecksNothing() = onRig { rig ->
        openCode(rig)
        val gate = CompletableDeferred<Unit>().also { rig.homegate.gate = it }
        rig.signup.typeCode(SMS_CODE)
        rig.signup.verifyCode()
        rig.signup.verifyCode()
        runCurrent()
        rig.signup.verifyCode()
        runCurrent()
        assertTrue(rig.state.isVerifying)
        gate.complete(Unit)
        runCurrent()
        rig.signup.verifyCode()
        runCurrent()
        assertEquals(SignupStep.JOIN, rig.state.step)
        assertEquals(1, rig.homegate.to("validate_code").size)
    }

    @Test
    fun aWrongCodeKeepsTheDigitsAndTheRightOneIsSaved() = onRig { rig ->
        openCode(rig)
        rig.homegate.validate = listOf(Answer(200, """{"valid":"false"}"""))
        verify(rig, "000000")
        assertEquals(SignupMessage.INVALID_CODE, rig.state.message)
        assertEquals("000000", rig.state.code)
        assertNull(rig.invites.saved)
        rig.signup.typeCode("000001")
        assertNull(rig.state.message)

        rig.homegate.validate = listOf(Answer(200, FakeHomegate.valid()))
        val now = rig.clock.wallMillis()
        verify(rig)
        assertEquals(SignupStep.JOIN, rig.state.step)
        assertEquals("for the configured homeserver, not the one Homegate names", invite(now), rig.invites.saved)
        assertFalse(rig.state.isVerifying)
        assertEquals("the digits are of no more use", "", rig.state.code)
    }

    @Test
    fun aFailedCheckAndACodeNoLinkCanCarrySayItCouldNotBeVerified() = onRig { rig ->
        openCode(rig)
        val answers = listOf(Answer(422), Answer(429), Answer(500), Answer(null), Answer(200, FakeHomegate.valid("AB CD")))
        for ((index, answer) in answers.withIndex()) {
            rig.homegate.validate = listOf(answer)
            verify(rig)
            advanceTimeBy(60.seconds)
            assertEquals(SignupMessage.VERIFY_FAILED, rig.state.message)
            assertEquals(SMS_CODE, rig.state.code)
            assertEquals(SignupStep.CODE, rig.state.step)
            assertNull(rig.invites.saved)
            assertEquals("never repeated by itself", index + 1, rig.homegate.to("validate_code").size)
        }
    }

    @Test
    fun resendIsLockedForSixtySecondsAsleepOrAwake() = onRig { rig ->
        openCode(rig)
        assertEquals(60, rig.state.resendSeconds)
        advanceTimeBy(29.seconds)
        runCurrent()
        assertEquals(31, rig.state.resendSeconds)
        rig.clock.asleep = 30_000
        advanceTimeBy(1.seconds)
        runCurrent()
        assertEquals(0, rig.state.resendSeconds)
        assertTrue(rig.state.canResend)
    }

    @Test
    fun resendGoesBackToTheNumberAndSendsNothingByItself() = onRig { rig ->
        openCode(rig)
        advanceTimeBy(59.seconds)
        rig.signup.resend()
        assertEquals("still locked", SignupStep.CODE, rig.state.step)
        advanceTimeBy(1.seconds)
        runCurrent()
        rig.signup.typeCode("12")
        rig.signup.resend()
        advanceTimeBy(60.seconds)
        assertEquals(SignupStep.PHONE, rig.state.step)
        assertEquals(NUMBER, rig.state.phoneInput)
        assertTrue(rig.state.isPhoneValid)
        assertEquals("", rig.state.code)
        assertEquals(1, rig.homegate.to("send_code").size)

        rig.signup.sendCode()
        runCurrent()
        assertEquals(2, rig.homegate.to("send_code").size)
        assertEquals(60, rig.state.resendSeconds)
    }

    @Test
    fun resendWaitsWhileACodeIsChecked() = onRig { rig ->
        openCode(rig)
        advanceTimeBy(61.seconds)
        val gate = CompletableDeferred<Unit>().also { rig.homegate.gate = it }
        verify(rig)
        assertFalse(rig.state.canResend)
        rig.signup.resend()
        assertEquals(SignupStep.CODE, rig.state.step)
        gate.complete(Unit)
        runCurrent()
        assertEquals(SignupStep.JOIN, rig.state.step)
    }

    // Join

    @Test
    fun theWalletGetsTheCodeForTheConfiguredHomeserver() = onRig { rig ->
        openJoin(rig)
        for (signer in AuthSigner.entries) rig.signup.continueWith(signer)
        assertEquals(AuthSigner.entries.map { it to INVITE }, rig.asked)
        assertEquals("already saved", listOf(null, null), rig.unsaved)
    }

    @Test
    fun aCodeThatCouldNotBeSavedIsStillOfferedWithItsRecordOfWhenItWasEarned() = onRig { rig ->
        rig.invites.nextWriteFailure = failure
        openJoin(rig)
        val earned = invite(rig.clock.wallMillis())
        advanceTimeBy(60.seconds)
        repeat(2) { rig.signup.continueWith(AuthSigner.RING) }
        assertEquals(listOf(INVITE, INVITE), rig.asked.map { it.second })
        assertEquals(listOf<PendingInvite?>(earned, earned), rig.unsaved)
    }

    @Test
    fun aSavedCodeReopensTheLastStepWithoutARequest() = onRig(saved = { invite(it - 60_000) }) { rig ->
        open(rig)
        assertEquals(SignupStep.JOIN, rig.state.step)
        assertTrue(rig.homegate.requests.isEmpty())
        assertEquals("kept until a session starts", SIGNUP_CODE, rig.invites.saved?.code)
        rig.signup.continueWith(AuthSigner.BITKIT)
        assertEquals(AuthSigner.BITKIT to INVITE, rig.asked.single())
    }

    @Test
    fun anOldForeignOrUnusableCodeIsDropped() {
        val unusable = listOf<(Long) -> PendingInvite>(
            { invite(it - PendingInvite.MAX_AGE_MILLIS) },
            { invite(it, homeserver = OTHER_HOMESERVER) },
            { invite(it, code = "AB CD") },
        )
        for (saved in unusable) {
            onRig(saved) { rig ->
                open(rig)
                assertEquals(SignupStep.SELECTION, rig.state.step)
                assertNull(rig.invites.saved)
            }
        }
    }

    @Test
    fun aCodeThatCannotBeReadNowIsNotDeleted() = onRig(saved = { invite(it) }) { rig ->
        rig.invites.nextRead = PendingInviteRead.Unavailable(failure)
        open(rig)
        assertEquals(SignupStep.SELECTION, rig.state.step)
        rig.signup.leave()
        open(rig)
        assertEquals(SignupStep.JOIN, rig.state.step)
    }

    @Test
    fun startingOverForgetsEverythingButTheAvailability() = onRig { rig ->
        openJoin(rig)
        rig.signup.startOver()
        runCurrent()
        assertEquals(SignupState(SignupStep.SELECTION, availability = SmsAvailability.AVAILABLE), rig.state)
        assertNull(rig.invites.saved)
        assertEquals(1, rig.homegate.to("info").size)
        rig.signup.continueWith(AuthSigner.RING)
        assertTrue(rig.asked.isEmpty())
    }

    // Beside the account

    @Test
    fun itClosesOnlyWhenASessionHasStarted() = onRig { rig ->
        openJoin(rig)
        val waiting = AccountState.WaitingForWallet(UUID.randomUUID(), AuthSigner.RING, finishing = false, isSignUp = true)
        val without = listOf(
            AccountState.Starting, waiting, AccountState.SignedOut(), AccountState.Restoring,
            AccountState.RestoreFailed(RestoreFailure.HOMESERVER_UNREACHABLE), AccountState.SignedOut(),
        )
        for (state in without) {
            rig.account.value = state
            runCurrent()
            assertEquals("$state", SignupStep.JOIN, rig.state.step)
        }
        rig.account.value = AccountState.ProfileMissing(SessionLogin("synthetic", 1))
        runCurrent()
        assertNull(rig.signup.state.value)
    }

    @Test
    fun aSignUpPickedUpAfterAProcessDeathEndsAtTheLastStep() = onRig(saved = { invite(it) }) { rig ->
        rig.account.value = AccountState.WaitingForWallet(UUID.randomUUID(), signer = null, finishing = true, isSignUp = true)
        runCurrent()
        rig.account.value = AccountState.SignedOut()
        runCurrent()
        assertEquals(SignupStep.JOIN, rig.state.step)
    }

    @Test
    fun aSignInPickedUpOpensNothing() = onRig(saved = { invite(it) }) { rig ->
        rig.account.value = AccountState.WaitingForWallet(UUID.randomUUID(), signer = null, finishing = true)
        rig.signup.open()
        runCurrent()
        assertNull(rig.signup.state.value)
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "immediate={0}")
        fun dispatching() = listOf(false, true)
    }
}
