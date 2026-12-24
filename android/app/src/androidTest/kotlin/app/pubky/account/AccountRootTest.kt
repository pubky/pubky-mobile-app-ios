package app.pubky.account

import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onChild
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.then
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.pubky.R
import app.pubky.auth.AuthSigner
import app.pubky.auth.RingErrorCode
import app.pubky.auth.WalletOpenOutcome
import app.pubky.migration.MigrationScreen
import app.pubky.migration.MigrationStage
import app.pubky.preferences.ViewerPreferencesState
import app.pubky.session.SessionLogin
import app.pubky.signup.RecordingSignup
import app.pubky.signup.SignupState
import app.pubky.signup.SignupStep
import app.pubky.ui.TestTags
import app.pubky.ui.theme.PubkyTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/** The account's screens alone, over each state they can be given. */
@RunWith(AndroidJUnit4::class)
class AccountRootTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private var state by mutableStateOf<AccountState>(AccountState.Launching)
    private var preferences by mutableStateOf<ViewerPreferencesState>(known("pubky"))
    private var signingUp by mutableStateOf<SignupState?>(null)
    private val done = mutableListOf<String>()
    private val signup = RecordingSignup(done)
    private lateinit var inputMode: InputModeManager

    private fun show(override: DeviceConfigurationOverride? = null) = compose.setContent {
        val screens = @Composable {
            inputMode = LocalInputModeManager.current
            PubkyTheme {
                AccountRoot(
                    state = state,
                    preferences = preferences,
                    signingUp = signingUp,
                    signup = signup,
                    signIn = { done += "sign in $it" },
                    getWallet = { done += "get $it" },
                    openLink = { done += it },
                    act = { done += it.name },
                    migration = { MigrationScreen(MigrationStage.Confirm, {}, {}, {}, {}) },
                    shell = { Text("shell", Modifier.testTag(TestTags.SCREEN_HOME)) },
                )
            }
        }
        if (override == null) screens() else DeviceConfigurationOverride(override, screens)
    }

    private fun go(to: AccountState) {
        compose.runOnIdle { state = to }
        compose.waitForIdle()
    }

    private fun known(pubky: String) = ViewerPreferencesState.Known(pubky, true, emptySet(), isFresh = true)

    private fun text(id: Int, vararg arguments: Any): String = compose.activity.getString(id, *arguments)

    private fun press(tag: String) {
        compose.onNodeWithTag(tag).performScrollTo().performClick()
        compose.waitForIdle()
    }

    private fun assertAbsent(vararg tags: String) = tags.forEach { compose.onNodeWithTag(it).assertDoesNotExist() }

    private fun waiting(signer: AuthSigner?, finishing: Boolean = false, isSignUp: Boolean = false) =
        AccountState.WaitingForWallet(ATTEMPT, signer, finishing, isSignUp)

    private val missingRing =
        AccountState.SignedOut(SignInNotice.WalletNotOpened(AuthSigner.RING, WalletOpenOutcome.NOT_INSTALLED))

    @Test
    fun everyStateHasItsScreen() {
        show()
        val screens = mapOf(
            AccountState.Launching to TestTags.SCREEN_RESTORING,
            AccountState.SignedOut() to TestTags.SCREEN_SIGN_IN,
            AccountState.Starting to TestTags.SCREEN_SIGN_IN,
            waiting(AuthSigner.RING) to TestTags.SCREEN_WAITING,
            AccountState.Restoring to TestTags.SCREEN_RESTORING,
            AccountState.Migrating("pubky", MigrationStage.Confirm) to TestTags.SCREEN_MIGRATION,
            AccountState.RestoreFailed(RestoreFailure.HOMESERVER_UNREACHABLE) to TestTags.SCREEN_RESTORE_FAILED,
            AccountState.UnusableSession(UnusableReason.UNSUPPORTED) to TestTags.SCREEN_UNUSABLE_SESSION,
            AccountState.ProfileMissing(SessionLogin("pubky", 1)) to TestTags.SCREEN_HOME,
            AccountState.SignedIn(SessionLogin("pubky", 1)) to TestTags.SCREEN_HOME,
        )
        for ((at, screen) in screens) {
            go(at)
            compose.onNodeWithTag(screen).assertIsDisplayed()
            assertAbsent(*(screens.values.toSet() - screen).toTypedArray())
        }
    }

    @Test
    fun eachWalletSignsInAndNeitherCanBePressedWhileOneStarts() {
        show()
        go(AccountState.SignedOut())
        press(TestTags.SIGN_IN_RING)
        press(TestTags.SIGN_IN_BITKIT)
        assertEquals(listOf("sign in RING", "sign in BITKIT"), done)
        assertAbsent(TestTags.SIGN_IN_NOTICE)

        go(AccountState.Starting)
        for (tag in listOf(TestTags.SIGN_IN_RING, TestTags.SIGN_IN_BITKIT)) {
            compose.onNodeWithTag(tag).assertIsNotEnabled().assertTextEquals(text(R.string.sign_in_preparing))
        }
        go(AccountState.SignedOut(SignInNotice.Failed))
        compose.onNodeWithTag(TestTags.SIGN_IN_RING).assertIsEnabled().assertTextEquals(text(R.string.sign_in_ring))
    }

    /** It stays in place of the sign-in screen while its wallet is being prepared, and gives way to every other state. */
    @Test
    fun newHereOpensTheSignUpWhichStandsInForTheSignInScreen() {
        show()
        go(AccountState.SignedOut())
        press(TestTags.SIGN_IN_NEW_HERE)
        assertEquals(listOf("open"), done)
        go(AccountState.Starting)
        compose.onNodeWithTag(TestTags.SIGN_IN_NEW_HERE).assertIsNotEnabled()

        compose.runOnIdle { signingUp = SignupState(SignupStep.JOIN) }
        for (at in listOf(AccountState.SignedOut(), AccountState.Starting, missingRing)) {
            go(at)
            compose.onNodeWithTag(TestTags.SCREEN_JOIN).assertIsDisplayed()
            assertAbsent(TestTags.SCREEN_SIGN_IN)
        }
        go(waiting(AuthSigner.BITKIT, isSignUp = true))
        assertAbsent(TestTags.SCREEN_JOIN)
        compose.onNodeWithTag(TestTags.STATUS_BODY)
            .assertTextEquals(text(R.string.waiting_body_sign_up_bitkit, text(R.string.wallet_bitkit)))
    }

    @Test
    fun aNoticeSaysWhatHappenedAndOnlyAMissingWalletCanBeFetched() {
        show()
        go(AccountState.SignedOut(SignInNotice.WalletDeclined(RingErrorCode.UNKNOWN)))
        compose.onNodeWithTag(TestTags.SIGN_IN_NOTICE_TITLE).assertTextEquals(text(R.string.notice_declined_title))
        compose.onNodeWithTag(TestTags.SIGN_IN_NOTICE_DETAIL).assertTextEquals(text(R.string.notice_declined_error_detail))
        assertAbsent(TestTags.SIGN_IN_GET_WALLET)

        go(AccountState.SignedOut(SignInNotice.WalletNotOpened(AuthSigner.BITKIT, WalletOpenOutcome.CANNOT_SIGN_IN)))
        compose.onNodeWithTag(TestTags.SIGN_IN_NOTICE_DETAIL)
            .assertTextEquals(text(R.string.notice_bitkit_cannot_sign_in_detail))
        assertAbsent(TestTags.SIGN_IN_GET_WALLET)

        go(missingRing)
        compose.onNodeWithTag(TestTags.SIGN_IN_GET_WALLET).assertTextEquals(text(R.string.notice_get_ring))
        press(TestTags.SIGN_IN_GET_WALLET)
        go(AccountState.SignedOut(SignInNotice.WalletNotOpened(AuthSigner.BITKIT, WalletOpenOutcome.NOT_INSTALLED)))
        compose.onNodeWithTag(TestTags.SIGN_IN_GET_WALLET).assertTextEquals(text(R.string.notice_get_bitkit))
        press(TestTags.SIGN_IN_GET_WALLET)
        assertEquals(listOf("get RING", "get BITKIT"), done)
    }

    @Test
    fun theFooterOpensItsLinksAndExplainsTheAgeLimit() {
        show()
        go(AccountState.SignedOut())
        val legal = compose.onNodeWithTag(TestTags.SIGN_IN_LEGAL).performScrollTo().fetchSemanticsNode()
        val copy = legal.config[SemanticsProperties.Text].single()
        val links = copy.getLinkAnnotations(0, copy.length)
        val names = links.map { copy.substring(it.start, it.end) }
        assertEquals(
            listOf(R.string.sign_in_legal_terms, R.string.sign_in_legal_privacy, R.string.sign_in_legal_age, R.string.sign_in_legal_core)
                .map { text(it) },
            names,
        )
        fun follow(index: Int) {
            val link = links[index].item as LinkAnnotation.Clickable
            compose.runOnUiThread { link.linkInteractionListener?.onClick(link) }
            compose.waitForIdle()
        }
        follow(0)
        follow(1)
        follow(3)
        val outside = listOf(FooterLink.SYNONYM, FooterLink.TETHER, FooterLink.GITHUB, FooterLink.X, FooterLink.TELEGRAM)
        outside.forEach { press(TestTags.signInFooterLink(it.name)) }
        assertEquals((listOf(FooterLink.TERMS, FooterLink.PRIVACY, FooterLink.PUBKY_CORE) + outside).map { it.url }, done)

        follow(2)
        compose.onNodeWithTag(TestTags.SIGN_IN_AGE).assertIsDisplayed()
        compose.onNodeWithTag(TestTags.SIGN_IN_AGE_OK).performClick()
        compose.waitForIdle()
        assertAbsent(TestTags.SIGN_IN_AGE)
    }

    @Test
    fun waitingNamesItsWalletAndCanBeCancelledThroughout() {
        show()
        go(waiting(AuthSigner.BITKIT))
        val bitkit = text(R.string.wallet_bitkit)
        compose.onNodeWithTag(TestTags.STATUS_TITLE).assertTextEquals(text(R.string.waiting_title, bitkit))
        compose.onNodeWithTag(TestTags.STATUS_BODY).assertTextEquals(text(R.string.waiting_body, bitkit))
        press(TestTags.statusButton(StatusAction.CANCEL_SIGN_IN.name))
        go(waiting(signer = null, finishing = true))
        compose.onNodeWithTag(TestTags.STATUS_TITLE).assertTextEquals(text(R.string.finishing_title))
        press(TestTags.statusButton(StatusAction.CANCEL_SIGN_IN.name))
        assertEquals(listOf("CANCEL_SIGN_IN", "CANCEL_SIGN_IN"), done)
    }

    @Test
    fun aFailedRestoreCanBeRetriedOrLeft() {
        show()
        for (failure in RestoreFailure.entries) {
            done.clear()
            go(AccountState.RestoreFailed(failure))
            compose.onNodeWithTag(TestTags.STATUS_BODY).assertTextEquals(text(copyOf(failure).body!!))
            press(TestTags.statusButton(StatusAction.RETRY.name))
            press(TestTags.statusButton(StatusAction.SIGN_OUT.name))
            assertEquals("$failure", listOf("RETRY", "SIGN_OUT"), done)
        }
        // The last button starts over where there is no session to sign out of.
        go(AccountState.RestoreFailed(RestoreFailure.PENDING_SIGN_IN_UNAVAILABLE))
        compose.onNodeWithTag(TestTags.statusButton(StatusAction.SIGN_OUT.name))
            .assertTextEquals(text(R.string.pending_failed_start_over))
    }

    @Test
    fun anUnusableSessionCanOnlyBeLeft() {
        show()
        go(AccountState.UnusableSession(UnusableReason.KEY_LOST))
        compose.onNodeWithTag(TestTags.STATUS_BODY).assertTextEquals(text(R.string.unusable_unreadable))
        assertAbsent(TestTags.statusButton(StatusAction.RETRY.name))
        press(TestTags.statusButton(StatusAction.SIGN_OUT.name))
        assertEquals(listOf("SIGN_OUT"), done)
    }

    @Test
    fun theShellWaitsForTheAccountsOwnPreferences() {
        show()
        val shell = TestTags.SCREEN_HOME
        fun prefer(to: ViewerPreferencesState) {
            compose.runOnIdle { preferences = to }
            compose.waitForIdle()
        }
        prefer(ViewerPreferencesState.NotKnown)
        go(AccountState.SignedIn(SessionLogin("pubky", 1)))
        compose.onNodeWithTag(TestTags.SCREEN_RESTORING).assertIsDisplayed()
        assertAbsent(shell)
        prefer(known("another"))
        compose.onNodeWithTag(TestTags.SCREEN_RESTORING).assertIsDisplayed()
        assertAbsent(shell)

        prefer(ViewerPreferencesState.Unavailable)
        compose.onNodeWithTag(TestTags.SCREEN_PREFERENCES_UNAVAILABLE).assertIsDisplayed()
        compose.onNodeWithTag(TestTags.STATUS_TITLE).assertTextEquals(text(R.string.preferences_unavailable_title))
        assertAbsent(shell)
        press(TestTags.statusButton(StatusAction.RETRY.name))
        press(TestTags.statusButton(StatusAction.SIGN_OUT.name))
        assertEquals(listOf("RETRY", "SIGN_OUT"), done)

        prefer(known("pubky"))
        compose.onNodeWithTag(shell).assertIsDisplayed()
        assertAbsent(TestTags.SCREEN_PREFERENCES_UNAVAILABLE)
    }

    @Test
    fun screensAreNamedTitlesAreHeadingsAndChangesAreAnnounced() {
        show()
        val heading = SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)
        val announced = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
        go(missingRing)
        compose.onNodeWithTag(TestTags.SCREEN_SIGN_IN)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, text(R.string.sign_in_pane)))
        compose.onNodeWithTag(TestTags.SIGN_IN_TITLE).assert(heading)
        compose.onNodeWithTag(TestTags.SIGN_IN_NOTICE_TITLE).assert(announced)
        compose.onNodeWithTag(TestTags.SIGN_IN_NOTICE_DETAIL).assert(announced)

        go(AccountState.UnusableSession(UnusableReason.KEY_LOST))
        compose.onNodeWithTag(TestTags.SCREEN_UNUSABLE_SESSION)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, text(R.string.unusable_title)))
        compose.onNodeWithTag(TestTags.STATUS_TITLE).assert(heading)
        compose.onNodeWithTag(TestTags.STATUS_BODY).assert(announced)
    }

    @Test
    fun aNoticeThatAppearsLeavesTheFocusWhereItWas() {
        show()
        go(AccountState.SignedOut())
        // A button takes no focus in touch mode.
        compose.runOnIdle { inputMode.requestInputMode(InputMode.Keyboard) }
        compose.onNodeWithTag(TestTags.SIGN_IN_BITKIT).performSemanticsAction(SemanticsActions.RequestFocus)
        compose.onNodeWithTag(TestTags.SIGN_IN_BITKIT).assertIsFocused()
        val before = compose.onNodeWithTag(TestTags.SIGN_IN_BITKIT).fetchSemanticsNode().id
        go(missingRing)
        compose.onNodeWithTag(TestTags.SIGN_IN_BITKIT).assertIsFocused()
        // TalkBack follows the node, so it must be the same one, also after the button was disabled for a while.
        go(AccountState.Starting)
        go(AccountState.SignedOut(SignInNotice.Failed))
        assertEquals(before, compose.onNodeWithTag(TestTags.SIGN_IN_BITKIT).fetchSemanticsNode().id)
    }

    @Test
    fun systemBackLeavesTheAppAndAnswersNothing() {
        show()
        for (at in listOf(AccountState.SignedOut(), waiting(AuthSigner.RING), AccountState.ProfileMissing(SessionLogin("pubky", 1)))) {
            go(at)
            // Nothing here takes it, so it goes to the system, which leaves the app.
            assertFalse("$at", compose.runOnUiThread { compose.activity.onBackPressedDispatcher.hasEnabledCallbacks() })
        }
        assertEquals(emptyList<String>(), done)
    }

    @Test
    fun everythingCanBeReachedOnASmallScreenAtTwiceTheFontSize() {
        show(DeviceConfigurationOverride.ForcedSize(DpSize(320.dp, 480.dp)) then DeviceConfigurationOverride.FontScale(2f))
        go(missingRing)
        val signIn = listOf(
            TestTags.SIGN_IN_TITLE, TestTags.SIGN_IN_NOTICE_DETAIL, TestTags.SIGN_IN_GET_WALLET, TestTags.SIGN_IN_RING,
            TestTags.SIGN_IN_BITKIT, TestTags.signInFooterLink(FooterLink.TETHER.name),
            TestTags.signInFooterLink(FooterLink.TELEGRAM.name),
        )
        for (tag in signIn) compose.onNodeWithTag(tag).performScrollTo().assertIsDisplayed()

        compose.runOnIdle { preferences = ViewerPreferencesState.Unavailable }
        val statuses = listOf(
            AccountState.RestoreFailed(RestoreFailure.PROFILE_CHECK_TIMED_OUT) to copyOf(RestoreFailure.PROFILE_CHECK_TIMED_OUT),
            AccountState.RestoreFailed(RestoreFailure.PENDING_SIGN_IN_UNAVAILABLE) to copyOf(RestoreFailure.PENDING_SIGN_IN_UNAVAILABLE),
            AccountState.UnusableSession(UnusableReason.KEY_LOST) to copyOf(UnusableReason.KEY_LOST),
            AccountState.SignedIn(SessionLogin("pubky", 1)) to preferencesUnavailableCopy,
        )
        for ((at, copy) in statuses) {
            go(at)
            compose.onNodeWithTag(copy.tag).assertIsDisplayed()
            val buttons = copy.buttons.map { TestTags.statusButton(it.action.name) }
            for (tag in listOfNotNull(TestTags.STATUS_TITLE, TestTags.STATUS_BODY, TestTags.STATUS_NOTE.takeIf { copy.note != null })) {
                compose.onNodeWithTag(tag).performScrollTo().assertIsDisplayed()
                assertNotCutOff(tag)
            }
            for (tag in buttons) compose.onNodeWithTag(tag).performScrollTo().assertIsDisplayed().assertHasClickAction()
        }
        go(waiting(AuthSigner.RING))
        press(TestTags.statusButton(StatusAction.CANCEL_SIGN_IN.name))
        assertEquals(listOf("CANCEL_SIGN_IN"), done)
    }

    @Test
    fun theFooterKeepsItsDistanceFromTheButtonsWhereASmallScreenScrolls() = footerKeepsItsDistance(DpSize(320.dp, 568.dp), fontScale = 1f)

    @Test
    fun theFooterKeepsItsDistanceFromTheButtonsAtTwiceTheFontSize() = footerKeepsItsDistance(DpSize(411.dp, 731.dp), fontScale = 2f)

    /** iOS's `Spacer(minLength: 32)`, with a notice and without, whether or not the screen has room to spare. */
    private fun footerKeepsItsDistance(size: DpSize, fontScale: Float) {
        show(DeviceConfigurationOverride.ForcedSize(size) then DeviceConfigurationOverride.FontScale(fontScale))
        for (at in listOf(AccountState.SignedOut(), AccountState.SignedOut(SignInNotice.Failed), missingRing)) {
            go(at)
            val buttons = compose.onNodeWithTag(TestTags.SIGN_IN_NEW_HERE).getUnclippedBoundsInRoot().bottom
            val footer = compose.onNodeWithTag(TestTags.SIGN_IN_FOOTER).getUnclippedBoundsInRoot().top
            assertTrue("$at: ${footer - buttons} between them", (footer - buttons).value >= 31.5f)
        }
    }

    @Test
    fun theLinkToAMissingWalletStartsWhereTheNoticesTextDoes() {
        show()
        go(missingRing)
        val detail = compose.onNodeWithTag(TestTags.SIGN_IN_NOTICE_DETAIL).getUnclippedBoundsInRoot().left
        val link = compose.onNodeWithTag(TestTags.SIGN_IN_GET_WALLET, useUnmergedTree = true).onChild().getUnclippedBoundsInRoot().left
        assertEquals(detail.value, link.value, 0.5f)
    }

    /** A text squeezed into less height than it needs can still count as displayed. */
    private fun assertNotCutOff(tag: String) {
        val node = compose.onNodeWithTag(tag).fetchSemanticsNode()
        val layouts = mutableListOf<TextLayoutResult>()
        compose.runOnUiThread { node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts) }
        val layout = layouts.single()
        val needed = layout.multiParagraph.height
        assertFalse("$tag overflows its height", layout.didOverflowHeight)
        assertTrue("$tag is ${node.size.height} px high and needs $needed", node.size.height >= needed)
        assertEquals("$tag is laid out to its end", layout.layoutInput.text.length, layout.getLineEnd(layout.lineCount - 1))
    }

    private companion object {
        val ATTEMPT: UUID = UUID.randomUUID()
    }
}
