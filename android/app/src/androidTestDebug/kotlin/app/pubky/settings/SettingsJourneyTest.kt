package app.pubky.settings

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.then
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.navigation.NavHostController
import androidx.navigation.compose.rememberNavController
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.AppContainer
import app.pubky.R
import app.pubky.auth.AuthSigner
import app.pubky.auth.WalletOpener
import app.pubky.auth.WalletPlatform
import app.pubky.compose.ComposerDraftStore
import app.pubky.debug.ScriptedWrites
import app.pubky.debug.SyntheticNexus
import app.pubky.debug.SyntheticViewerPolicy
import app.pubky.debug.syntheticHomeFeed
import app.pubky.navigation.PubkyApp
import app.pubky.navigation.openProfile
import app.pubky.posttext.PostLink
import app.pubky.preferences.PreferencesPolicy
import app.pubky.preferences.ViewerPreferencesState
import app.pubky.preferences.ViewerSetting
import app.pubky.preferences.ViewerSettings
import app.pubky.ui.TestTags
import app.pubky.ui.theme.PubkyTheme
import java.io.File
import java.util.Collections
import java.util.UUID
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Settings, and Mute on a profile, over the synthetic Nexus and the homeserver of [ScriptedWrites]. */
@RunWith(AndroidJUnit4::class)
class SettingsJourneyTest {
    @get:Rule
    val compose = createComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val root = File(context.cacheDir, "settings-journey-${UUID.randomUUID()}")
    private val nexus = SyntheticNexus(
        latencyMillis = 0,
        script = SyntheticNexus.Script(newPostsPerRefresh = 0, failOlderPages = emptySet(), failReplyPages = emptySet(), failListPages = emptySet()),
        withProtected = true,
    )
    private val writes = ScriptedWrites(latencyMillis = 0)
    private val scope = MainScope()
    private val preferences = writes.preferences(File(root, "preferences"), scope)
    private val container = AppContainer(
        syntheticHomeFeed(
            root,
            nexus,
            policy = PreferencesPolicy(preferences.state, scope, before = SyntheticViewerPolicy),
            login = writes.login,
            composers = writes.composers(ComposerDraftStore(File(root, "drafts")), scope),
            preferences = preferences,
        ),
    )
    private lateinit var navigation: NavHostController

    private val ada = SyntheticNexus.ADA
    private val mo = SyntheticNexus.MO
    private val moderated = SyntheticNexus.compositeId(ada, SyntheticNexus.MODERATED)
    private val firstOfAnother = nexus.compositeIds.first { !it.startsWith(ada.id) && !it.startsWith(mo.id) }

    /** What the app asks Android to open; nothing opens. */
    private val started: MutableList<Intent> = Collections.synchronizedList(mutableListOf())
    private val monitor = object : Instrumentation.ActivityMonitor() {
        override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult {
            started += intent
            return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
        }
    }

    @Before
    fun readPreferences() {
        instrumentation.addMonitor(monitor)
        compose.runOnUiThread { preferences.load(writes.login) }
    }

    @After
    fun cleanUp() {
        instrumentation.removeMonitor(monitor)
        scope.cancel()
        root.deleteRecursively()
    }

    @Test
    fun everyNotificationIsOneSwitchThatSaysItsStateAndIsStored() {
        show()
        openSettings(SettingsSection.NOTIFICATIONS)
        for (setting in ViewerSetting.notifications) {
            val row = toggle(setting).assertIsOn()
            val config = row.fetchSemanticsNode().config
            assertEquals("$setting", Role.Switch, config[SemanticsProperties.Role])
            assertEquals("its label is part of it", 1, config[SemanticsProperties.Text].size)
            row.performClick()
            toggle(setting).assertIsOff()
        }
        waitFor { storedOff() == ViewerSetting.notifications.toSet() }
        toggle(ViewerSetting.REPLY).performClick().assertIsOn()
        waitFor { storedOff() == ViewerSetting.notifications.toSet() - ViewerSetting.REPLY }
        assertFalse(exists(TestTags.WRITE_ERROR))
    }

    @Test
    fun theBlurSwitchCoversAndUncoversWhatIsOnHomeAtOnce() {
        show()
        scrollHomeTo(moderated)
        assertEquals(1, covered(moderated))
        openSettings(SettingsSection.PRIVACY)
        toggle(ViewerSetting.BLURS_MODERATED).assertIsOn().performClick().assertIsOff()
        openHome()
        scrollHomeTo(moderated)
        assertEquals(0, covered(moderated))
        openSettings()
        toggle(ViewerSetting.BLURS_MODERATED).performClick().assertIsOn()
        openHome()
        scrollHomeTo(moderated)
        assertEquals(1, covered(moderated))
    }

    @Test
    fun theRedirectSwitchDecidesWhetherALinkAsks() {
        show()
        openProfile(ada.id)
        openAdasPage()
        waitFor { exists(TestTags.LEAVE) }
        node(TestTags.LEAVE_CANCEL).performClick()
        assertEquals(emptyList<Intent>(), started.toList())

        openSettings(SettingsSection.PRIVACY)
        toggle(ViewerSetting.CONFIRMS_LINKS).assertIsOn().performClick().assertIsOff()
        openHome()
        openAdasPage()
        waitFor { started.size == 1 }
        assertFalse(exists(TestTags.LEAVE))
    }

    @Test
    fun mutedFromTheirProfileSomeoneLeavesTheListsAndIsBackOnceUnmutedThere() {
        show()
        waitFor { hasPost(ada.id) }
        openProfile(ada.id)
        val pill = node(SettingsTags.PROFILE_MUTE).performScrollTo()
        pill.assertTextEquals(string(R.string.mute)).performClick()
        pill.assertTextEquals(string(R.string.unmute))
        node(TestTags.PROFILE_BACK).performClick()
        waitFor { exists(TestTags.HOME_LIST) && !hasPost(ada.id) }
        assertTrue(hasKey(firstOfAnother))

        openProfile(ada.id)
        node(SettingsTags.PROFILE_MUTE).performScrollTo().performClick().assertTextEquals(string(R.string.mute))
        node(TestTags.PROFILE_BACK).performClick()
        waitFor { exists(TestTags.HOME_LIST) && hasPost(ada.id) }
        assertFalse(exists(TestTags.WRITE_ERROR))
    }

    @Test
    fun mutedUsersAreNamedOpenTheirProfileAndCanBeUnmuted() {
        show()
        mute(ada.id)
        openSettings(SettingsSection.MUTED_USERS)
        for (person in listOf(mo, ada)) {
            waitFor { spoken(SettingsTags.mutedUser(person.id)) == context.getString(R.string.post_a11y_open_profile, person.name) }
        }
        node(SettingsTags.mutedUser(ada.id)).performScrollTo().performClick()
        waitFor { exists(SettingsTags.PROFILE_MUTE) }
        node(TestTags.TAB_SETTINGS).assertIsSelected()
        node(TestTags.PROFILE_BACK).performClick()
        waitFor { exists(SettingsTags.section(SettingsSection.MUTED_USERS)) }

        node(SettingsTags.unmute(ada.id)).performScrollTo().performClick()
        waitFor { !exists(SettingsTags.mutedUser(ada.id)) }
        assertTrue(exists(SettingsTags.mutedUser(mo.id)))
        openHome()
        waitFor { hasPost(ada.id) }
    }

    @Test
    fun everyoneCanBeUnmutedAtOnce() {
        show()
        mute(ada.id)
        openSettings(SettingsSection.MUTED_USERS)
        node(SettingsTags.UNMUTE_ALL).performScrollTo().performClick()
        waitFor { exists(SettingsTags.MUTED_EMPTY) }
        assertFalse(exists(SettingsTags.UNMUTE_ALL))
        waitFor { writes.deleted.count { "/mutes/" in it } == 4 }
        assertFalse(exists(TestTags.WRITE_ERROR))
    }

    @Test
    fun aRefusedChangeGoesBackAndSaysSo() {
        show()
        writes.script = ScriptedWrites.Script.REFUSE_PREFERENCE
        openSettings(SettingsSection.NOTIFICATIONS)
        toggle(ViewerSetting.REPLY).performClick().assertIsOff()
        waitFor { exists(TestTags.WRITE_ERROR) }
        compose.onNodeWithText(string(R.string.write_failed)).assertIsDisplayed()
        toggle(ViewerSetting.REPLY).assertIsOn().performClick()
        waitFor { writes.sent.size == 2 && !exists(TestTags.WRITE_ERROR) }
        toggle(ViewerSetting.REPLY).assertIsOff()
    }

    @Test
    fun aRefusedMuteGoesBackAndSaysSo() {
        show()
        openProfile(ada.id)
        writes.script = ScriptedWrites.Script.REFUSE_PREFERENCE
        node(SettingsTags.PROFILE_MUTE).performScrollTo().performClick()
        waitFor { exists(TestTags.WRITE_ERROR) }
        compose.onNodeWithText(string(R.string.write_failed)).assertIsDisplayed()
        node(SettingsTags.PROFILE_MUTE).assertTextEquals(string(R.string.mute))
    }

    @Test
    fun aSwitchThatDidNotReachTheHomeserverStaysAndIsSentAtTheNextSync() {
        show()
        writes.script = ScriptedWrites.Script.FAIL_ONCE
        openSettings(SettingsSection.NOTIFICATIONS)
        toggle(ViewerSetting.REPLY).performClick()
        waitFor { exists(TestTags.WRITE_ERROR) }
        compose.onNodeWithText(string(R.string.settings_change_kept)).assertIsDisplayed()
        toggle(ViewerSetting.REPLY).assertIsOff()
        assertEquals("not there yet", emptySet<ViewerSetting>(), storedOff())
        compose.runOnUiThread { preferences.load(writes.login) }
        waitFor { storedOff() == setOf(ViewerSetting.REPLY) }
        toggle(ViewerSetting.REPLY).assertIsOff()
    }

    /** Rotation and process recreation as the app sees them: a new composition from the saved state. */
    @Test
    fun theOpenTabSurvivesARotationAndAnotherDestination() {
        val restoration = StateRestorationTester(compose)
        restoration.setContent { PubkyTheme { PubkyApp(container, rememberNavController().also { navigation = it }) } }
        waitForStart()
        openSettings(SettingsSection.PRIVACY)
        restoration.emulateSavedInstanceStateRestore()
        waitFor { exists(SettingsTags.section(SettingsSection.PRIVACY)) }
        node(SettingsTags.tab(SettingsSection.PRIVACY)).assertIsSelected()
        openHome()
        openSettings()
        node(SettingsTags.section(SettingsSection.PRIVACY)).assertIsDisplayed()
    }

    @Test
    fun accountOpensEditProfileAndComesBackAndHasSignOutOnlyForAnAccount() {
        show()
        openSettings()
        node(SettingsTags.section(SettingsSection.ACCOUNT)).assertIsDisplayed()
        assertFalse("nobody is signed in", exists(TestTags.PROFILE_SIGN_OUT))
        node(SettingsTags.EDIT_PROFILE).performScrollTo().performClick()
        waitFor { exists(TestTags.SCREEN_EDIT_PROFILE) }
        node(TestTags.TAB_SETTINGS).assertIsSelected()
        node(TestTags.EDIT_PROFILE_BACK).performClick()
        waitFor { exists(SettingsTags.section(SettingsSection.ACCOUNT)) }
    }

    @Test
    fun anAccountSignsOutFromSettings() {
        var signOuts = 0
        compose.setContent {
            PubkyTheme { PubkyApp(container.feed(context), rememberNavController().also { navigation = it }, signOut = { signOuts++ }) }
        }
        waitForStart()
        openSettings()
        node(TestTags.PROFILE_SIGN_OUT).performScrollTo().performClick()
        assertEquals("at once, with no question, as on iOS", 1, signOuts)
    }

    @Test
    fun theBackupButtonOpensTheInstalledRingAndOffersToGetAMissingOne() {
        val wallet = FakeWallet()
        compose.setContent { PubkyTheme { AccountCard(signOut = null, edit = null, wallets = WalletOpener(wallet)) } }
        node(SettingsTags.OPEN_RING).performClick()
        waitFor { exists(SettingsTags.RING_NOTICE) }
        compose.onNodeWithText(string(R.string.settings_ring_missing)).assertIsDisplayed()
        node(SettingsTags.GET_RING).performClick()
        compose.waitForIdle()
        assertEquals(listOf(WalletOpener.playPageUrl(AuthSigner.RING) to WalletOpener.PLAY_STORE_PACKAGE), wallet.opened.toList())

        // The old app and the new one: the new one is opened, and the notice is gone.
        wallet.opened.clear()
        wallet.installed = AuthSigner.RING.packages.toSet()
        node(SettingsTags.OPEN_RING).performClick()
        waitFor { !exists(SettingsTags.RING_NOTICE) }
        assertEquals(listOf<Pair<String, String?>>("pubkyring://" to "app.pubkyring"), wallet.opened.toList())
    }

    @Test
    fun withoutAWayToWriteThereAreNeitherSettingsNorMute() {
        compose.setContent { PubkyTheme { PubkyApp(container.feed(context), rememberNavController().also { navigation = it }, composers = null) } }
        waitForStart()
        openSettings()
        assertFalse(exists(SettingsTags.tab(SettingsSection.ACCOUNT)))
        openHome()
        openProfile(ada.id)
        assertFalse(exists(SettingsTags.PROFILE_MUTE))
    }

    @Test
    fun everythingCanBeReachedOnANarrowPhoneAtTwiceTheTextSize() {
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(320.dp, 640.dp)) then DeviceConfigurationOverride.FontScale(2f)) {
                PubkyTheme { PubkyApp(container, rememberNavController().also { navigation = it }) }
            }
        }
        waitForStart()
        openSettings(SettingsSection.NOTIFICATIONS)
        for (setting in ViewerSetting.notifications) toggle(setting).assertIsDisplayed().performClick().assertIsOff()
        openSettings(SettingsSection.PRIVACY)
        toggle(ViewerSetting.BLURS_MODERATED).assertIsDisplayed()
        openSettings(SettingsSection.MUTED_USERS)
        node(SettingsTags.mutedUser(mo.id)).performScrollTo().assertIsDisplayed()
        node(SettingsTags.unmute(mo.id)).performScrollTo().assertIsDisplayed()
        node(SettingsTags.UNMUTE_ALL).performScrollTo().assertIsDisplayed().performClick()
        waitFor { exists(SettingsTags.MUTED_EMPTY) }
        openSettings(SettingsSection.ACCOUNT)
        node(SettingsTags.OPEN_RING).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun switchesWhoseLabelsHaveSeveralLinesStayApartAndOneLineKeepsItsHeight() {
        val label = R.string.settings_new_follower
        val scale = mutableFloatStateOf(1f)
        val width = mutableStateOf(320.dp)
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(scale.floatValue)) {
                PubkyTheme { Column(Modifier.width(width.value)) { for (tag in listOf("first", "second")) ToggleRow(label, true, tag) {} } }
            }
        }
        for (size in listOf(1f, 2f)) {
            scale.floatValue = size
            width.value = 600.dp
            assertEquals("one line at $size", 48f, node("first").getBoundsInRoot().height.value, 0.5f)
            val line = labels(label).first().height
            width.value = 120.dp
            val (first, second) = labels(label)
            assertTrue("several lines at $size: $first", first.height > line * 1.5f)
            assertTrue("$first $second", second.top - first.bottom >= 8.dp)
        }
    }

    private fun labels(label: Int): List<DpRect> =
        List(2) { compose.onAllNodesWithText(string(label), useUnmergedTree = true)[it].getBoundsInRoot() }

    @Test
    fun aHeadingInLargeTextOnANarrowPhoneIsNotBrokenInsideAWord() {
        // The card's room on a phone 320 dp wide.
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(2f)) {
                PubkyTheme { Column(Modifier.width(240.dp)) { for (section in SettingsSection.entries) IconHeading(section.title, section.icon) } }
            }
        }
        for (section in SettingsSection.entries) {
            val title = string(section.title)
            val layouts = mutableListOf<TextLayoutResult>()
            val config = compose.onNodeWithText(title).fetchSemanticsNode().config
            compose.runOnUiThread { checkNotNull(config[SemanticsActions.GetTextLayoutResult].action)(layouts) }
            val layout = layouts.single()
            val starts = (1 until layout.lineCount).map { layout.getLineStart(it) }
            assertTrue("$title $starts", starts.all { title[it - 1].isWhitespace() })
        }
    }

    @Test
    fun everyTabSaysItsNameAndWhetherItIsOpen() {
        show()
        openSettings()
        for (section in SettingsSection.entries) {
            node(SettingsTags.tab(section)).assertContentDescriptionEquals(string(section.title)).performClick().assertIsSelected()
            node(SettingsTags.section(section)).assertIsDisplayed()
        }
    }

    private class FakeWallet : WalletPlatform {
        var installed = emptySet<String>()
        val opened = mutableListOf<Pair<String, String?>>()

        override fun isInstalled(packageName: String) = packageName in installed

        override fun handles(packageName: String, link: String) = packageName in installed

        override fun open(link: String, packageName: String?): Boolean = opened.add(link to packageName)
    }

    private fun show() {
        compose.setContent { PubkyTheme { PubkyApp(container, rememberNavController().also { navigation = it }) } }
        waitForStart()
    }

    private fun waitForStart() {
        waitFor { exists(TestTags.HOME_LIST) && preferences.state.value is ViewerPreferencesState.Known }
        compose.waitForIdle()
    }

    private fun openHome() {
        node(TestTags.TAB_HOME).performClick()
        waitFor { exists(TestTags.SCREEN_HOME) || exists(TestTags.SCREEN_USER_PROFILE) }
        compose.waitForIdle()
    }

    /** Settings with whichever tab is open, or with [section]'s. */
    private fun openSettings(section: SettingsSection? = null) {
        node(TestTags.TAB_SETTINGS).performClick()
        waitFor { exists(TestTags.SCREEN_SETTINGS) }
        compose.waitForIdle()
        if (section == null) return
        node(SettingsTags.tab(section)).performScrollTo().performClick()
        waitFor { exists(SettingsTags.section(section)) }
    }

    private fun openProfile(pubky: String) {
        compose.runOnUiThread { navigation.openProfile(PostLink.Profile(pubky)) }
        waitFor { exists(TestTags.PROFILE_NAME) }
        compose.waitForIdle()
    }

    /** The first link of Ada's profile, a page of theirs. */
    private fun openAdasPage() {
        waitFor { exists(TestTags.PROFILE_OVERVIEW) }
        node(TestTags.PROFILE_OVERVIEW).performScrollToKey("links")
        node(TestTags.profileLink(0)).performScrollTo().performClick()
    }

    private fun mute(pubky: String) = compose.runOnUiThread { preferences.setMuted(pubky, true) }

    /** The notifications the homeserver has as switched off. */
    private fun storedOff(): Set<ViewerSetting>? = ViewerSettings.parse(writes.settingsJson.orEmpty())?.notificationsOff

    private fun toggle(setting: ViewerSetting): SemanticsNodeInteraction = node(SettingsTags.toggle(setting)).performScrollTo()

    /** Down Home's list to a post near its top. */
    private fun scrollHomeTo(id: String) {
        waitFor { hasKey(id) }
        node(TestTags.HOME_LIST).performScrollToKey(id)
        compose.waitForIdle()
    }

    private fun covered(id: String): Int = compose
        .onAllNodes(hasTestTag(TestTags.POST_MODERATED) and hasAnyAncestor(hasTestTag(TestTags.postCard(id))), useUnmergedTree = true)
        .fetchSemanticsNodes().size

    private fun hasPost(author: String) = nexus.compositeIds.any { it.startsWith(author) && hasKey(it) }

    private fun hasKey(key: Any): Boolean = compose.onAllNodesWithTag(TestTags.HOME_LIST).fetchSemanticsNodes()
        .singleOrNull()?.config?.get(SemanticsProperties.IndexForKey)?.invoke(key)?.let { it >= 0 } == true

    private fun spoken(tag: String): String? =
        compose.onAllNodesWithTag(tag).fetchSemanticsNodes().singleOrNull()?.config?.getOrNull(SemanticsProperties.ContentDescription)?.first()

    private fun string(id: Int) = context.getString(id)

    private fun node(tag: String) = compose.onNodeWithTag(tag)

    private fun exists(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()

    private fun waitFor(condition: () -> Boolean) = compose.waitUntil(timeoutMillis = 10_000L, condition = condition)
}
