package app.pubky.settings

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pubky.R
import app.pubky.acknowledgements.AcknowledgementsScreen
import app.pubky.auth.AndroidWalletPlatform
import app.pubky.auth.WalletOpener
import app.pubky.navigation.openInBrowser
import app.pubky.nexus.NexusReader
import app.pubky.posttext.PostLink
import app.pubky.posttext.WebUrl
import app.pubky.preferences.ViewerPreferences
import app.pubky.preferences.ViewerPreferencesState
import app.pubky.ui.IconTab
import app.pubky.ui.IconTabBar
import app.pubky.ui.ScreenTopBar
import app.pubky.ui.TestTags
import app.pubky.ui.pane
import app.pubky.ui.theme.Spacing

/** The tabs of Settings, iOS's `SettingsSection` in its order. */
enum class SettingsSection(val rawValue: String, @param:StringRes val title: Int, @param:DrawableRes val icon: Int) {
    ACCOUNT("account", R.string.settings_account, R.drawable.ic_user_round),
    NOTIFICATIONS("notifications", R.string.settings_notifications, R.drawable.ic_bell),
    PRIVACY("privacy", R.string.settings_privacy, R.drawable.ic_shield),
    MUTED_USERS("mutedUsers", R.string.settings_muted, R.drawable.ic_megaphone_off),
    HELP("help", R.string.settings_help, R.drawable.ic_circle_question_mark),
    LEGAL("legal", R.string.settings_legal, R.drawable.ic_lock),
}

/**
 * Settings (iOS `SettingsView`): a bar of tabs under the title, then the open tab's card. A change is [preferences]' to make, which
 * whatever it affects follows at once; one that fails is told by the shell. The open tab survives a rotation, another destination and the
 * end of the process; the scroll position is the open tab's alone, as on iOS. The licence notices take the screen's place.
 */
@Composable
fun SettingsRoute(
    preferences: ViewerPreferences,
    reader: NexusReader,
    openProfile: (PostLink.Profile) -> Unit,
    /** Null where nobody is signed in to sign out. */
    signOut: (() -> Unit)?,
    /** Null where the profile cannot be changed. */
    edit: (() -> Unit)?,
    /** Null where there is no account to delete. */
    deleteAccount: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    var section by rememberSaveable { mutableStateOf(SettingsSection.ACCOUNT) }
    var showsAcknowledgements by rememberSaveable { mutableStateOf(false) }
    // Above the way out to the acknowledgements, which leaves the page: back from them it is where it was. Another section starts at its top.
    val scroll = key(section) { rememberScrollState() }
    if (showsAcknowledgements) {
        Box(modifier.fillMaxSize().testTag(TestTags.SCREEN_SETTINGS)) { AcknowledgementsScreen(close = { showsAcknowledgements = false }) }
        return
    }
    val state by preferences.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val wallets = remember(context) { WalletOpener(AndroidWalletPlatform(context)) }
    val openPage: (SettingsPage) -> Unit = { page -> WebUrl.parse(page.url)?.let(context::openInBrowser) }
    val title = stringResource(R.string.destination_settings)
    Column(modifier.fillMaxSize().testTag(TestTags.SCREEN_SETTINGS).pane(title)) {
        ScreenTopBar(title, back = null, backTag = "")
        val tabs = SettingsSection.entries.map { IconTab(it.icon, stringResource(it.title), SettingsTags.tab(it)) }
        IconTabBar(tabs, section.ordinal) { section = SettingsSection.entries[it] }
        key(section) {
            Column(Modifier.fillMaxSize().verticalScroll(scroll).padding(horizontal = Spacing.s4, vertical = Spacing.s6)) {
                // Known as long as there is a shell, but for the moment it takes the synthetic feed to read them.
                val known = state as? ViewerPreferencesState.Known
                when (section) {
                    SettingsSection.ACCOUNT -> AccountCard(signOut, edit, wallets, deleteAccount)
                    SettingsSection.NOTIFICATIONS -> if (known != null) NotificationsCard(known, preferences::set)
                    SettingsSection.PRIVACY -> if (known != null) PrivacyCard(known, preferences::set)
                    SettingsSection.MUTED_USERS -> if (known != null) {
                        MutedUsersCard(known.mutedAuthors, reader, openProfile, unmute = { preferences.setMuted(it, false) }, unmuteAll = preferences::unmuteAll)
                    }
                    SettingsSection.HELP -> HelpCard(openPage)
                    SettingsSection.LEGAL -> LegalCard(openPage, openAcknowledgements = { showsAcknowledgements = true })
                }
            }
        }
    }
}
