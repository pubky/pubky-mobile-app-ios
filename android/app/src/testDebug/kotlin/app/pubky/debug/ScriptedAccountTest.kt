package app.pubky.debug

import app.pubky.account.AccountFeed
import app.pubky.account.AccountState
import app.pubky.account.FakeClock
import app.pubky.account.RestoreFailure
import app.pubky.account.SignInNotice
import app.pubky.account.UnusableReason
import app.pubky.attachments.FakeMediaFiles
import app.pubky.auth.AuthSigner
import app.pubky.auth.RingErrorCode
import app.pubky.auth.WalletOpenOutcome
import app.pubky.auth.WalletOpener
import app.pubky.compose.FakeSocialObjects
import app.pubky.migration.MigrationStage
import app.pubky.nexus.CrateRulesV1MediaNames
import app.pubky.nexus.NexusCache
import app.pubky.nexus.NexusClient
import app.pubky.nexus.NexusEndpoints
import app.pubky.nexus.NexusRepository
import app.pubky.onboarding.Onboarding
import app.pubky.onboarding.SuggestionsModel
import app.pubky.session.InMemoryPendingFlowStore
import app.pubky.session.InMemorySessionStore
import app.pubky.signup.InMemoryPendingInviteStore
import app.pubky.signup.SignupMessage
import app.pubky.signup.SignupState
import app.pubky.signup.SignupStep
import app.pubky.signup.SmsAvailability
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.time.Duration.Companion.seconds

/** Every script reaches the screen it is for, and goes on from there as android/README.md says. */
@OptIn(ExperimentalCoroutinesApi::class)
class ScriptedAccountTest {
    @get:Rule
    val disk = TemporaryFolder()
    private val sessions = InMemorySessionStore()
    private val flows = InMemoryPendingFlowStore()
    private val invites = InMemoryPendingInviteStore()

    private fun TestScope.account(script: AccountScript): ScriptedAccount {
        val dispatcher = StandardTestDispatcher(testScheduler)
        return ScriptedAccount(
            script = script,
            scope = CoroutineScope(SupervisorJob() + dispatcher),
            directory = disk.root,
            sessionStore = sessions,
            pendingFlowStore = flows,
            inviteStore = invites,
            clock = FakeClock { currentTime },
            ioDispatcher = dispatcher,
        )
    }

    /** Longer than any script takes, but for the profile that comes too late. */
    private fun TestScope.settle(account: ScriptedAccount): AccountState {
        advanceTimeBy(10.seconds)
        return account.engine.state.value
    }

    private fun play(script: AccountScript, body: suspend TestScope.(ScriptedAccount) -> Unit) = runTest {
        val account = account(script)
        try {
            account.start(fresh = true)
            body(account)
        } finally {
            account.close()
        }
    }

    private fun TestScope.signIn(account: ScriptedAccount, signer: AuthSigner = AuthSigner.RING): AccountState {
        assertEquals(AccountState.SignedOut(), settle(account))
        account.engine.signIn(signer)
        return settle(account)
    }

    private fun assertSignedIn(state: AccountState) = assertTrue("$state", state is AccountState.SignedIn)

    @Test
    fun everyScriptThatSignsInEndsWhereItsNameSays() {
        val expected = mapOf(
            AccountScript.STARTING to AccountState.Starting,
            AccountScript.NOT_STARTED to AccountState.SignedOut(SignInNotice.Failed),
            AccountScript.CANCELLED to AccountState.SignedOut(SignInNotice.Cancelled),
            AccountScript.DECLINED to AccountState.SignedOut(SignInNotice.WalletDeclined(RingErrorCode.AUTH_FAILED)),
            AccountScript.NO_WALLET to
                AccountState.SignedOut(SignInNotice.WalletNotOpened(AuthSigner.RING, WalletOpenOutcome.NOT_INSTALLED)),
            AccountScript.WALLET_BROKEN to
                AccountState.SignedOut(SignInNotice.WalletNotOpened(AuthSigner.RING, WalletOpenOutcome.NOT_AVAILABLE)),
            AccountScript.PERMISSIONS_MISSING to AccountState.SignedOut(SignInNotice.InsufficientPermissions),
        )
        for ((script, state) in expected) play(script) { assertEquals("$script", state, signIn(it)) }
        play(AccountScript.SIGN_IN) { assertSignedIn(signIn(it)) }
        play(AccountScript.BITKIT_CANNOT_SIGN_IN) {
            val notice = SignInNotice.WalletNotOpened(AuthSigner.BITKIT, WalletOpenOutcome.CANNOT_SIGN_IN)
            assertEquals(AccountState.SignedOut(notice), signIn(it, AuthSigner.BITKIT))
            it.engine.signIn(AuthSigner.RING)
            assertSignedIn(settle(it))
        }
    }

    @Test
    fun aSilentWalletWaitsUntilItIsToldToApprove() = play(AccountScript.WAITING) {
        assertTrue(signIn(it) is AccountState.WaitingForWallet)
        assertEquals(AuthSigner.RING.packages.take(1), it.opened)
        it.approve()
        assertSignedIn(settle(it))
    }

    @Test
    fun everyScriptThatFailsToRestoreWorksWhenRetried() {
        val expected = mapOf(
            AccountScript.OFFLINE to RestoreFailure.HOMESERVER_UNREACHABLE,
            AccountScript.NOT_CHECKED to RestoreFailure.SESSION_NOT_CHECKED,
            AccountScript.STORE_UNAVAILABLE to RestoreFailure.SESSION_STORE_UNAVAILABLE,
            AccountScript.MIGRATION_NOT_CHECKED to RestoreFailure.MIGRATION_NOT_CHECKED,
            AccountScript.PROFILE_NOT_CHECKED to RestoreFailure.PROFILE_NOT_CHECKED,
        )
        for ((script, reason) in expected) {
            play(script) {
                assertEquals("$script", AccountState.RestoreFailed(reason), settle(it))
                it.engine.retryRestore()
                assertSignedIn(settle(it))
            }
        }
        play(AccountScript.PROFILE_LATE) {
            settle(it)
            assertEquals(AccountState.RestoreFailed(RestoreFailure.PROFILE_CHECK_TIMED_OUT), settle(it))
            it.engine.retryRestore()
            assertSignedIn(settle(it))
        }
        play(AccountScript.SIGN_IN_UNAVAILABLE) {
            assertEquals(AccountState.RestoreFailed(RestoreFailure.PENDING_SIGN_IN_UNAVAILABLE), settle(it))
            it.engine.signOut()
            assertEquals(AccountState.SignedOut(), settle(it))
        }
    }

    @Test
    fun theOtherScriptsShowTheirScreens() {
        play(AccountScript.SIGNED_IN) { assertSignedIn(settle(it)) }
        play(AccountScript.RESTORING) { assertEquals(AccountState.Restoring, settle(it)) }
        val unusable = mapOf(
            AccountScript.OTHER_VERSION to UnusableReason.UNSUPPORTED,
            AccountScript.KEY_LOST to UnusableReason.KEY_LOST,
        )
        for ((script, reason) in unusable) {
            play(script) {
                assertEquals(AccountState.UnusableSession(reason), settle(it))
                it.engine.signOut()
                assertEquals(AccountState.SignedOut(), settle(it))
            }
        }
        play(AccountScript.MIGRATION) {
            assertEquals(MigrationStage.Confirm, (settle(it) as AccountState.Migrating).stage)
            it.engine.startMigration()
            assertTrue((settle(it) as AccountState.Migrating).stage is MigrationStage.Summary)
            it.engine.acknowledgeMigrationSummary()
            assertSignedIn(settle(it))
        }
        play(AccountScript.NO_PROFILE) {
            assertTrue(settle(it) is AccountState.ProfileMissing)
            it.homeserver.write("pubky://${ScriptedAccount.NEW_PUBKY}/pub/social/v1/profile.json", "{}")
            it.engine.retryRestore()
            assertSignedIn(settle(it))
        }
    }

    /** Over the synthetic Nexus, with everything between the app's; only the crate, which the JVM cannot load, is made up. */
    private fun onboard(script: AccountScript, body: suspend TestScope.(ScriptedAccount, Onboarding) -> Unit) = runTest {
        val account = account(script)
        val io = StandardTestDispatcher(testScheduler)
        val fails = SyntheticNexus.Script(
            failHot = if (script.onboarding == ScriptedOnboarding.INTERESTS_FAIL) 1 else 0,
            failSuggestions = if (script.onboarding == ScriptedOnboarding.SUGGESTIONS_FAIL) 1 else 0,
        )
        val repository = NexusRepository(
            NexusClient(SyntheticNexus(latencyMillis = 0, script = fails), io),
            NexusEndpoints(SyntheticNexus.CONFIGURATION),
            CrateRulesV1MediaNames,
            NexusCache(disk.newFolder(), ioDispatcher = io),
        )
        account.feed = AccountFeed(repository, SyntheticNexus.CONFIGURATION.moderation, pictures = null, composers = account.composers(FakeSocialObjects(), FakeMediaFiles(), scratch = null))
        try {
            account.start(fresh = true)
            settle(account)
            body(account, checkNotNull(account.feed?.state?.value?.onboarding))
        } finally {
            account.close()
        }
    }

    private fun TestScope.createProfile(account: ScriptedAccount, onboarding: Onboarding) {
        onboarding.profile.typeName("New Name")
        onboarding.continueFromProfile()
        settle(account)
    }

    @Test
    fun anAccountWithoutAProfileFinishesItsOnboardingWhateverFailsOnce() {
        for (script in AccountScript.entries.filter { it.record == ScriptedRecord.NEW_SESSION }) {
            onboard(script) { account, onboarding ->
                createProfile(account, onboarding)
                if (script.onboarding == ScriptedOnboarding.PROFILE_FAILS) {
                    assertEquals(Onboarding.Step.PROFILE, onboarding.step)
                    assertEquals(true, onboarding.notice?.isError)
                    createProfile(account, onboarding)
                }
                assertEquals("$script", Onboarding.Step.INTERESTS, onboarding.step)

                onboarding.interests.loadPopular()
                settle(account)
                assertEquals("$script", script.onboarding == ScriptedOnboarding.INTERESTS_FAIL, onboarding.interests.popular.isEmpty())
                onboarding.interests.loadPopular()
                settle(account)
                assertTrue("synthetic" in onboarding.interests.popular)
                onboarding.interests.toggle("synthetic")
                onboarding.continueFromInterests()

                val suggestions = onboarding.suggestions
                suggestions.load(onboarding.interests.selected)
                settle(account)
                assertEquals("$script", script.onboarding == ScriptedOnboarding.SUGGESTIONS_FAIL, suggestions.phase == SuggestionsModel.Phase.FAILED)
                suggestions.load(onboarding.interests.selected)
                settle(account)
                assertEquals(listOf(SyntheticNexus.ADA, SyntheticNexus.BO, SyntheticNexus.CY).map { it.id }, suggestions.unfollowed.map { it.pubky })

                onboarding.followAll()
                settle(account)
                assertEquals("$script", if (script.onboarding == ScriptedOnboarding.FOLLOW_FAILS) 1 else 0, suggestions.unfollowed.size)
                onboarding.followAll()
                settle(account)
                assertTrue(suggestions.unfollowed.isEmpty())

                onboarding.finish()
                assertSignedIn(settle(account))
                assertTrue(checkNotNull(account.feed?.state?.value?.feed).arrival.showsWelcome)
            }
        }
    }

    private fun TestScope.signUp(account: ScriptedAccount, code: String = ScriptedHomegateTransport.CODE): SignupState? {
        settle(account)
        val signup = account.signup
        signup.open()
        settle(account)
        signup.receiveCode()
        signup.typePhone("+12015550123")
        signup.sendCode()
        settle(account)
        signup.typeCode(code)
        signup.verifyCode()
        settle(account)
        return signup.state.value
    }

    @Test
    fun aSignUpTakesOneCodeAndEndsWithoutAProfile() {
        play(AccountScript.SIGN_UP) {
            assertEquals(SignupMessage.INVALID_CODE, signUp(it, code = "654321")?.message)
            it.signup.typeCode(ScriptedHomegateTransport.CODE)
            it.signup.verifyCode()
            settle(it)
            assertEquals(SignupStep.JOIN, it.signup.state.value?.step)
            it.signup.continueWith(AuthSigner.BITKIT)
            assertEquals(ScriptedAccount.NEW_PUBKY, (settle(it) as AccountState.ProfileMissing).login.owner)
            assertEquals(listOf("info", "send_code", "validate_code", "validate_code"), it.homegate.calls)
            assertNull("spent", invites.saved)
        }
    }

    @Test
    fun ringMakesANewPubkyAndABitkitThatHasOneApprovesWithIt() {
        val signedIn = mapOf(AuthSigner.RING to ScriptedAccount.NEW_PUBKY, AuthSigner.BITKIT to ScriptedAccount.EXISTING_PUBKY)
        for ((signer, pubky) in signedIn) {
            play(AccountScript.SIGN_IN) {
                assertEquals(SignupStep.JOIN, signUp(it)?.step)
                it.signup.continueWith(signer)
                assertEquals("$signer", pubky, (settle(it) as AccountState.SignedIn).login.owner)
                assertNull("$signer: spent", invites.saved)
            }
        }
    }

    /** The scripted session says whose it is, also once it is restored. */
    @Test
    fun aNewPubkyIsStillTheOneSignedInAfterAProcessDeath() {
        play(AccountScript.SIGN_IN) {
            signUp(it)
            it.signup.continueWith(AuthSigner.RING)
            settle(it)
        }
        runTest {
            val again = account(AccountScript.SIGN_IN)
            again.start(fresh = false)
            assertEquals(ScriptedAccount.NEW_PUBKY, (settle(again) as AccountState.SignedIn).login.owner)
            again.close()
        }
    }

    /** Which wallet has the request outlives the process, as it would on a phone: Bitkit answers with the pubky it has, Ring with a new one. */
    @Test
    fun bitkitStillHasItsPubkyAfterAProcessDeath() {
        for ((signer, pubky) in listOf(AuthSigner.BITKIT to ScriptedAccount.EXISTING_PUBKY, AuthSigner.RING to ScriptedAccount.NEW_PUBKY)) {
            runTest {
                val first = account(AccountScript.SIGN_IN)
                first.start(fresh = true)
                signUp(first)
                first.signup.continueWith(signer)
                advanceTimeBy(1.seconds)
                assertTrue("$signer", first.engine.state.value is AccountState.WaitingForWallet)
                first.close()
                val again = account(AccountScript.SIGN_IN)
                again.start(fresh = false)
                assertEquals("$signer", pubky, (settle(again) as AccountState.SignedIn).login.owner)
                again.close()
            }
        }
    }

    @Test
    fun everyScriptThatRefusesASignUpSaysWhy() {
        val availability = mapOf(
            AccountScript.SIGN_UP_GEOBLOCKED to SmsAvailability.GEOBLOCKED,
            AccountScript.SIGN_UP_UNAVAILABLE to SmsAvailability.UNAVAILABLE,
        )
        for ((script, answer) in availability) play(script) { assertEquals("$script", answer, signUp(it)?.availability) }
        val messages = mapOf(
            AccountScript.SIGN_UP_NUMBER_REFUSED to SignupMessage.BLOCKED,
            AccountScript.SIGN_UP_TOO_MANY to SignupMessage.RATE_LIMITED,
            AccountScript.SIGN_UP_SEND_FAILS to SignupMessage.SEND_FAILED,
            AccountScript.SIGN_UP_OFFLINE to SignupMessage.SEND_UNREACHABLE,
        )
        for ((script, message) in messages) {
            play(script) {
                assertEquals("$script", message, signUp(it)?.message)
                it.signup.sendCode()
                settle(it)
                assertEquals("$script", SignupStep.CODE, it.signup.state.value?.step)
            }
        }
    }

    /** The Play page is only noted, and an activity rebuilt after a process death keeps what that process saved. */
    @Test
    fun nothingLeavesTheAppAndOnlyAFreshStartResetsTheRecords() {
        play(AccountScript.SIGN_IN) { assertSignedIn(signIn(it)) }
        runTest {
            val again = account(AccountScript.SIGN_IN)
            again.start(fresh = false)
            assertSignedIn(settle(again))
            again.close()
        }
        play(AccountScript.NO_WALLET) {
            signIn(it)
            assertTrue(it.openPlayPage(AuthSigner.BITKIT))
            assertEquals(listOf(WalletOpener.playPageUrl(AuthSigner.BITKIT)), it.opened)
        }
    }

    @Test
    fun everyScriptIsFoundByItsNameAndNoOther() {
        for (script in AccountScript.entries) assertEquals(script, AccountScript.named(script.value))
        assertNull(AccountScript.named("other"))
    }
}
