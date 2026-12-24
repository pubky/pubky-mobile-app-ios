package app.pubky.settings

import android.widget.Toast
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.pubky.R
import app.pubky.auth.AuthSigner
import app.pubky.auth.WalletOpenOutcome
import app.pubky.auth.WalletOpener
import app.pubky.deletion.DeletionTags
import app.pubky.home.LabelStyle
import app.pubky.home.NameStyle
import app.pubky.home.REFLOW_FONT_SCALE
import app.pubky.home.shortPubky
import app.pubky.nexus.NexusException
import app.pubky.nexus.NexusReader
import app.pubky.nexus.NexusUserDetails
import app.pubky.posttext.PostLink
import app.pubky.preferences.ViewerPreferencesState.Known
import app.pubky.preferences.ViewerSetting
import app.pubky.profile.PillLabel
import app.pubky.profile.shownName
import app.pubky.ui.Avatar
import app.pubky.ui.Panel
import app.pubky.ui.PubkyButton
import app.pubky.ui.PubkyButtonSize
import app.pubky.ui.PubkyButtonVariant
import app.pubky.ui.TestTags
import app.pubky.ui.theme.CaptionStyle
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.Spacing
import java.util.Locale

/** iOS `AccountSettingsCard`. */
@Composable
internal fun AccountCard(signOut: (() -> Unit)?, edit: (() -> Unit)?, wallets: WalletOpener, deleteAccount: (() -> Unit)? = null) {
    SettingsCard(SettingsSection.ACCOUNT, R.string.settings_account_detail) {
        if (signOut != null) {
            Option(R.string.settings_sign_out_title, R.string.settings_sign_out_detail) {
                SettingsButton(R.string.profile_sign_out, R.drawable.ic_log_out, Modifier.testTag(TestTags.PROFILE_SIGN_OUT), signOut)
            }
            Divider()
        }
        if (edit != null) {
            Option(R.string.settings_edit_title, R.string.settings_edit_detail) {
                SettingsButton(R.string.edit_profile_title, R.drawable.ic_pencil, Modifier.testTag(SettingsTags.EDIT_PROFILE), edit)
            }
            Divider()
        }
        Option(R.string.settings_backup_title, R.string.settings_backup_detail) { OpenRing(wallets) }
        if (deleteAccount != null) {
            Divider()
            Option(R.string.delete_account_title, R.string.delete_account_detail) {
                PubkyButton(
                    text = stringResource(R.string.delete_account),
                    onClick = deleteAccount,
                    variant = PubkyButtonVariant.Destructive,
                    icon = R.drawable.ic_trash_2,
                    modifier = Modifier.testTag(DeletionTags.OPEN),
                )
            }
        }
    }
}

@Composable
private fun Option(@StringRes title: Int, @StringRes detail: Int, action: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.s3)) {
        OptionHeading(title)
        Paragraph(detail)
        action()
    }
}

/** Opens whichever Ring is installed, as a sign-in does. Where that fails iOS does nothing; here it says so and offers Ring's page in the store. */
@Composable
private fun OpenRing(wallets: WalletOpener) {
    val context = LocalContext.current
    var failure by rememberSaveable { mutableStateOf<WalletOpenOutcome?>(null) }
    SettingsButton(R.string.settings_open_ring, R.drawable.ic_lock_keyhole, Modifier.testTag(SettingsTags.OPEN_RING)) {
        failure = wallets.open(AuthSigner.RING, RING_LINK).takeIf { it != WalletOpenOutcome.OPENED }
    }
    val shown = failure ?: return
    val isMissing = shown == WalletOpenOutcome.NOT_INSTALLED
    Panel(Spacing.s2, Modifier.testTag(SettingsTags.RING_NOTICE)) {
        Text(
            text = stringResource(if (isMissing) R.string.settings_ring_missing else R.string.notice_ring_not_opened_detail),
            style = CaptionStyle,
            color = PubkyColors.Foreground,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
        if (isMissing) {
            PubkyButton(
                text = stringResource(R.string.notice_get_ring),
                onClick = {
                    if (!wallets.openPlayPage(AuthSigner.RING)) Toast.makeText(context, R.string.post_link_no_browser, Toast.LENGTH_SHORT).show()
                },
                variant = PubkyButtonVariant.Outline,
                size = PubkyButtonSize.Small,
                modifier = Modifier.testTag(SettingsTags.GET_RING),
            )
        }
    }
}

/** iOS's link: it opens Ring and asks nothing of it. */
private const val RING_LINK = "pubkyring://"

@Composable
internal fun NotificationsCard(known: Known, set: (ViewerSetting, Boolean) -> Unit) {
    SettingsCard(SettingsSection.NOTIFICATIONS, R.string.settings_notifications_detail) { Toggles(ViewerSetting.notifications, known, set) }
}

@Composable
internal fun PrivacyCard(known: Known, set: (ViewerSetting, Boolean) -> Unit) {
    SettingsCard(SettingsSection.PRIVACY, R.string.settings_privacy_detail) {
        Toggles(listOf(ViewerSetting.CONFIRMS_LINKS, ViewerSetting.BLURS_MODERATED), known, set)
    }
}

@Composable
private fun Toggles(settings: List<ViewerSetting>, known: Known, set: (ViewerSetting, Boolean) -> Unit) {
    Divider()
    Column {
        for (setting in settings) ToggleRow(setting.label, known[setting], SettingsTags.toggle(setting)) { set(setting, it) }
    }
}

private val ViewerSetting.label: Int
    get() = when (this) {
        ViewerSetting.NEW_FOLLOWER -> R.string.settings_new_follower
        ViewerSetting.NEW_FRIEND -> R.string.settings_new_friend
        ViewerSetting.POST_TAGGED -> R.string.settings_post_tagged
        ViewerSetting.PROFILE_TAGGED -> R.string.settings_profile_tagged
        ViewerSetting.MENTION -> R.string.settings_mention
        ViewerSetting.REPLY -> R.string.settings_reply
        ViewerSetting.REPOST -> R.string.settings_repost
        ViewerSetting.POST_DELETED -> R.string.settings_post_deleted
        ViewerSetting.POST_EDITED -> R.string.settings_post_edited
        ViewerSetting.CONFIRMS_LINKS -> R.string.settings_confirms_links
        ViewerSetting.BLURS_MODERATED -> R.string.settings_blurs_moderated
    }

/** iOS `MutedUsersCard`. Someone whose name Nexus does not tell is shown by their pubky alone. */
@Composable
internal fun MutedUsersCard(
    muted: Set<String>,
    reader: NexusReader,
    openProfile: (PostLink.Profile) -> Unit,
    unmute: (String) -> Unit,
    unmuteAll: () -> Unit,
) {
    val people = remember(reader) { mutableStateMapOf<String, NexusUserDetails>() }
    LaunchedEffect(reader, muted) {
        val missing = muted.filter { it !in people }
        if (missing.isEmpty()) return@LaunchedEffect
        try {
            people += reader.read { repository, epoch -> repository.fetchUserDetails(missing, reader.viewer, epoch) }
        } catch (_: NexusException) {
            // Their pubkys stand in for their names.
        }
    }
    SettingsCard(SettingsSection.MUTED_USERS, R.string.settings_muted_detail) {
        Divider()
        if (muted.isEmpty()) {
            Paragraph(R.string.settings_muted_empty, Modifier.testTag(SettingsTags.MUTED_EMPTY))
        } else {
            for (pubky in muted) key(pubky) { MutedUser(pubky, people[pubky], openProfile) { unmute(pubky) } }
            SettingsButton(R.string.settings_unmute_all, R.drawable.ic_megaphone_off, Modifier.testTag(SettingsTags.UNMUTE_ALL), unmuteAll)
        }
    }
}

@Composable
private fun MutedUser(pubky: String, user: NexusUserDetails?, openProfile: (PostLink.Profile) -> Unit, unmute: () -> Unit) {
    val short = shortPubky(pubky)
    val name = user?.let { shownName(it) }
    val spoken = stringResource(R.string.post_a11y_open_profile, name ?: short)
    val person = @Composable { modifier: Modifier ->
        Row(
            horizontalArrangement = Arrangement.spacedBy(Spacing.s2),
            verticalAlignment = Alignment.CenterVertically,
            modifier = modifier
                .testTag(SettingsTags.mutedUser(pubky))
                .clickable(role = Role.Button) { openProfile(PostLink.Profile(pubky)) }
                .semantics { contentDescription = spoken }
                .heightIn(min = 48.dp),
        ) {
            Avatar(name = user?.name?.trim()?.ifEmpty { null }, size = 40.dp, user = user)
            Column {
                val shown = short.uppercase(Locale.ROOT)
                Text(name ?: shown, style = NameStyle, color = PubkyColors.Foreground, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(shown, style = LabelStyle, color = PubkyColors.MutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
    val pill = @Composable {
        PubkyButton(
            text = stringResource(R.string.unmute),
            onClick = unmute,
            variant = PubkyButtonVariant.Secondary,
            size = PubkyButtonSize.Small,
            fullWidth = false,
            icon = R.drawable.ic_megaphone_off,
            labelStyle = PillLabel,
            modifier = Modifier.testTag(SettingsTags.unmute(pubky)),
        )
    }
    if (LocalDensity.current.fontScale >= REFLOW_FONT_SCALE) {
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.s2)) {
            person(Modifier)
            pill()
        }
    } else {
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.s4), verticalAlignment = Alignment.CenterVertically) {
            person(Modifier.weight(1f))
            pill()
        }
    }
}
