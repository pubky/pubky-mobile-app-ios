package app.pubky.account

import app.pubky.auth.AuthCallback
import app.pubky.auth.AuthSigner
import app.pubky.auth.RingErrorCode
import app.pubky.auth.WalletOpenOutcome
import app.pubky.rustadapter.GrantException
import app.pubky.rustadapter.PublicReadException
import app.pubky.rustadapter.SignUpTarget
import app.pubky.session.FakeSession
import app.pubky.session.PendingFlowRead
import app.pubky.session.SECRET
import app.pubky.signup.FakeHomegate
import app.pubky.signup.HOMESERVER
import app.pubky.signup.HomegateService
import app.pubky.signup.INVITE
import app.pubky.signup.PendingInvite
import app.pubky.signup.PendingInviteRead
import app.pubky.signup.SIGNUP_CODE
import app.pubky.signup.SMS_CODE
import app.pubky.signup.Signup
import app.pubky.signup.SignupInvite
import app.pubky.signup.SignupStep
import app.pubky.signup.TYPED_NUMBER
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A sign-up through the engine: the link, and that its code goes when a session starts and at no other time. */
@OptIn(ExperimentalCoroutinesApi::class)
class AccountEngineSignUpTest(dispatching: String) : EngineTest(dispatching) {
    private val link = "pubkyauth://signup_grant?secret=$SECRET&hs=$HOMESERVER&st=$SIGNUP_CODE"

    private fun TestScope.signUp(process: Process, signer: AuthSigner = AuthSigner.RING): AccountState {
        invites.saved = PendingInvite(HOMESERVER, SIGNUP_CODE, process.clock.wallMillis())
        process.engine.signUp(signer, INVITE, unsaved = null)
        runCurrent()
        return process.state
    }

    private fun signup(process: Process) = Signup(
        scope = process.scope,
        homegate = HomegateService(FakeHomegate()),
        invites = invites,
        homeserver = HOMESERVER,
        clock = process.clock,
        account = process.engine.state,
        dismissNotice = process.engine::dismissNotice,
        signUp = process.engine::signUp,
    )

    /** The steps up to the last one, where the code just earned could not be saved. */
    private fun TestScope.earnWithoutSaving(process: Process): Signup {
        launch(process)
        val signup = signup(process)
        signup.open()
        runCurrent()
        signup.receiveCode()
        signup.typePhone(TYPED_NUMBER)
        signup.sendCode()
        runCurrent()
        signup.typeCode(SMS_CODE)
        invites.nextWriteFailure = failure
        signup.verifyCode()
        runCurrent()
        assertEquals(SignupStep.JOIN, signup.state.value?.step)
        assertNull(invites.saved)
        return signup
    }

    @Test
    fun aCodeThatWasNotSavedIsBeforeItsWalletOpensAndANewProcessFindsIt() = runTest {
        val first = Process(this)
        val signup = earnWithoutSaving(first)
        var savedWhenOpening: PendingInvite? = null
        first.wallets.onOpen = { savedWhenOpening = invites.saved }
        signup.continueWith(AuthSigner.BITKIT)
        runCurrent()
        assertEquals(listOf(link), first.wallets.opened)
        assertEquals(SIGNUP_CODE, savedWhenOpening?.code)
        first.kill()

        val next = Process(this)
        val reopened = signup(next)
        assertTrue((launch(next) as AccountState.WaitingForWallet).isSignUp)
        next.engine.cancelSignIn()
        runCurrent()
        assertEquals("offered again", SignupStep.JOIN, reopened.state.value?.step)
        next.kill()
    }

    @Test
    fun aCodeThatStillCannotBeSavedOpensNoWalletAndTheNextTapTriesAgain() = onProcess { p ->
        val signup = earnWithoutSaving(p)
        repeat(2) {
            invites.nextWriteFailure = failure
            signup.continueWith(AuthSigner.RING)
            runCurrent()
            assertEquals(signedOut(SignInNotice.Failed), p.state)
            assertEquals(SignupStep.JOIN, signup.state.value?.step)
        }
        assertTrue(p.wallets.opened.isEmpty() && p.client.requests.isEmpty())
        signup.continueWith(AuthSigner.RING)
        runCurrent()
        assertEquals(listOf(link), p.wallets.opened)
        assertCodeKept("saved at last")
    }

    @Test
    fun aSecondTapWhileTheCodeIsBeingSavedDoesNothing() = onProcess { p ->
        val signup = earnWithoutSaving(p)
        val before = invites.writes
        val gate = CompletableDeferred<Unit>().also { invites.writeGate = it }
        signup.continueWith(AuthSigner.RING)
        runCurrent()
        signup.continueWith(AuthSigner.BITKIT)
        runCurrent()
        assertEquals(AccountState.Starting, p.state)
        gate.complete(Unit)
        runCurrent()
        assertEquals(1, invites.writes - before)
        assertEquals(listOf(link), p.wallets.opened)
        assertEquals(listOf<String?>("app.pubkyring"), p.wallets.packages)
    }

    private fun assertCodeKept(why: String) = assertEquals(why, SIGNUP_CODE, invites.saved?.code)

    private suspend fun TestScope.killedDuringSignUp() {
        val first = Process(this)
        launch(first)
        signUp(first)
        first.kill()
        runCurrent()
    }

    @Test
    fun eachWalletGetsTheSignUpLinkUnchangedInItsOwnApp() {
        for ((signer, app) in mapOf(AuthSigner.RING to "app.pubkyring", AuthSigner.BITKIT to "to.bitkit")) {
            onProcess { p ->
                launch(p)
                val waiting = signUp(p, signer) as AccountState.WaitingForWallet
                assertEquals(AccountState.WaitingForWallet(waiting.attempt, signer, finishing = false, isSignUp = true), waiting)
                assertEquals(SignUpTarget(HOMESERVER, SIGNUP_CODE), p.client.requests.single().signUp)
                assertEquals(listOf(link), p.wallets.opened)
                assertEquals(listOf<String?>(app), p.wallets.packages)

                val record = (pendingFlows.read() as PendingFlowRead.Found).record
                assertTrue(record.isSignUp)
                assertFalse("only a hash of the code", SIGNUP_CODE in record.inviteCodeHash.orEmpty())
                assertEquals(64, record.inviteCodeHash?.length)
                pendingFlows.delete()
            }
        }
    }

    @Test
    fun aSignInAfterASignUpAsksForNone() = onProcess { p ->
        launch(p)
        signUp(p)
        p.engine.cancelSignIn()
        runCurrent()
        assertFalse(signIn(p).isSignUp)
        assertNull(p.client.requests.last().signUp)
    }

    @Test
    fun theCodeGoesOnceTheNewAccountIsLetInWithOrWithoutAProfile() {
        for (hasProfile in listOf(true, false)) {
            onProcess { p ->
                if (!hasProfile) p.profile = { throw PublicReadException.NotFound() }
                var savedWhenLetIn: PendingInvite? = PendingInvite("unset", "unset", 0)
                p.onState = { if (it is AccountState.SignedIn || it is AccountState.ProfileMissing) savedWhenLetIn = invites.saved }
                launch(p)
                signUp(p)
                assertCodeKept("while the wallet has it")
                approve(p)
                assertEquals(hasProfile, p.state is AccountState.SignedIn)
                assertEquals(!hasProfile, p.state is AccountState.ProfileMissing)
                assertNull("gone before a screen can offer it again", savedWhenLetIn)
                p.engine.signOut()
                runCurrent()
                assertEquals(signedOut(), p.state)
            }
        }
    }

    @Test
    fun aCodeThatCannotBeRemovedDoesNotKeepTheUserOut() = onProcess { p ->
        launch(p)
        signUp(p)
        invites.nextRemoveFailure = failure
        approve(p)
        assertTrue(p.state is AccountState.SignedIn)
    }

    @Test
    fun everyAttemptThatEndsWithoutASessionKeepsTheCode() {
        val endings = mapOf<String, suspend TestScope.(Process) -> SignInNotice>(
            "cancelled" to { p -> p.engine.cancelSignIn().let { SignInNotice.Cancelled } },
            "cancelled in the wallet" to { p ->
                p.inbox.offer(AuthCallback.Cancel((p.state as AccountState.WaitingForWallet).attempt)).let { SignInNotice.Cancelled }
            },
            "declined" to { p ->
                p.inbox.offer(AuthCallback.Error((p.state as AccountState.WaitingForWallet).attempt, RingErrorCode.UNKNOWN))
                SignInNotice.WalletDeclined(RingErrorCode.UNKNOWN)
            },
            "deadline" to { advanceTimeBy(policy.attemptTimeoutMillis).let { SignInNotice.Expired } },
            "failed" to { p -> p.flow.failWith(GrantException.Network()).let { SignInNotice.Failed } },
            "approved too little" to { p ->
                p.flow.approveWith(FakeSession(capabilities = listOf("/pub/pubky.app/:rw"))).let { SignInNotice.InsufficientPermissions }
            },
            "session not saved" to { p ->
                sessions.nextWriteFailure = failure
                p.flow.approveWith(FakeSession()).let { SignInNotice.SessionNotSaved }
            },
        )
        for ((name, ending) in endings) {
            onProcess { p ->
                launch(p)
                signUp(p)
                val notice = ending(p)
                runCurrent()
                assertEquals(name, signedOut(notice), p.state)
                assertCodeKept(name)
                assertEquals(PendingFlowRead.Absent, pendingFlows.read())
            }
        }
    }

    @Test
    fun aWalletThatDoesNotOpenKeepsTheCode() = onProcess { p ->
        launch(p)
        val cases = listOf(
            Triple(AuthSigner.RING, { p.wallets.installed = false }, WalletOpenOutcome.NOT_INSTALLED),
            Triple(AuthSigner.BITKIT, { p.wallets.handles = false }, WalletOpenOutcome.CANNOT_SIGN_IN),
        )
        for ((signer, breakIt, outcome) in cases) {
            p.wallets.apply { installed = true; handles = true }
            breakIt()
            assertEquals(signedOut(SignInNotice.WalletNotOpened(signer, outcome)), signUp(p, signer))
            assertCodeKept("$outcome")
        }
    }

    @Test
    fun anApprovalThatComesAfterACancelIsRevokedAndKeepsTheCode() = onProcess { p ->
        p.client.configureFlow = { it.cancelComesTooLate = true }
        launch(p)
        signUp(p)
        p.engine.cancelSignIn()
        runCurrent()
        assertDiscarded(approve(p))
        assertEquals(signedOut(SignInNotice.Cancelled), p.state)
        assertCodeKept("the session never started")
    }

    @Test
    fun aSessionWhoseProfileCannotBeCheckedKeepsTheCodeUntilItCan() = onProcess { p ->
        p.profile = { throw PublicReadException.Unreachable() }
        launch(p)
        signUp(p)
        approve(p)
        assertEquals(AccountState.RestoreFailed(RestoreFailure.PROFILE_NOT_CHECKED), p.state)
        assertCodeKept("not let in yet")
        p.profile = { "{}" }
        p.engine.retryRestore()
        runCurrent()
        assertTrue(p.state is AccountState.SignedIn)
        assertNull(invites.saved)
    }

    @Test
    fun aSignUpTheAppWasKilledDuringGoesOn() = runTest {
        killedDuringSignUp()
        assertCodeKept("for the next process")
        val p = Process(this)
        val resumed = launch(p) as AccountState.WaitingForWallet
        assertTrue(resumed.isSignUp && resumed.finishing)
        assertEquals("no wallet is opened again", 0, p.wallets.opened.size)
        approve(p)
        assertTrue(p.state is AccountState.SignedIn)
        assertNull(invites.saved)
        p.kill()
    }

    @Test
    fun aSignUpWhoseTimeRanOutWhileTheAppWasGoneKeepsTheCode() = runTest {
        killedDuringSignUp()
        advanceTimeBy(policy.resumeWindowMillis)
        val p = Process(this)
        assertEquals(signedOut(), launch(p))
        assertTrue(p.client.restoredFlowStates.isEmpty())
        assertCodeKept("to try again")
        p.kill()
    }

    @Test
    fun aSignUpIsNotResumedWithoutItsOwnCode() = runTest {
        killedDuringSignUp()
        val record = (pendingFlows.read() as PendingFlowRead.Found).record
        for (other in listOf(null, invites.saved?.copy(code = "TEST-1111-1111"))) {
            pendingFlows.write(record)
            invites.saved = other
            val p = Process(this)
            assertEquals(signedOut(), launch(p))
            assertTrue(p.client.restoredFlowStates.isEmpty())
            assertEquals(PendingFlowRead.Absent, pendingFlows.read())
            assertEquals(other, invites.saved)
            p.kill()
        }
    }

    @Test
    fun aSignUpWhoseCodeCannotBeReadNowIsKeptForARetry() = runTest {
        killedDuringSignUp()
        invites.nextRead = PendingInviteRead.Unavailable(failure)
        val p = Process(this)
        assertEquals(AccountState.RestoreFailed(RestoreFailure.PENDING_SIGN_IN_UNAVAILABLE), launch(p))
        p.engine.retryRestore()
        runCurrent()
        assertTrue((p.state as AccountState.WaitingForWallet).isSignUp)
        p.kill()
    }

    @Test
    fun aDismissedNoticeIsGoneAndNothingElseChanges() = onProcess { p ->
        launch(p)
        signUp(p)
        p.engine.dismissNotice()
        runCurrent()
        assertTrue(p.state is AccountState.WaitingForWallet)
        p.engine.cancelSignIn()
        runCurrent()
        p.engine.dismissNotice()
        runCurrent()
        assertEquals(signedOut(), p.state)
        assertCodeKept("a dismissed notice is not a spent code")
    }

    @Test
    fun theStatePrintsNoCode() = onProcess { p ->
        launch(p)
        signUp(p)
        val printed = "${p.seen} ${p.client.requests} ${pendingFlows.read()} ${SignupInvite.of(HOMESERVER, SIGNUP_CODE)}"
        assertFalse(printed, SIGNUP_CODE in printed)
    }
}
