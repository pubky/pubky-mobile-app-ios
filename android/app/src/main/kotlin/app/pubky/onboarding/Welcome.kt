package app.pubky.onboarding

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.pubky.R
import app.pubky.compose.LocalOwnPosts
import app.pubky.nexus.NexusUserDetails
import app.pubky.profile.CopyPubkyPill
import app.pubky.profile.FormHeading
import app.pubky.profile.ProfileSheet
import app.pubky.signup.StepCard
import app.pubky.ui.Avatar
import app.pubky.ui.PubkyButton
import app.pubky.ui.PubkyButtonSize
import app.pubky.ui.PubkyButtonVariant
import app.pubky.ui.TestTags
import app.pubky.ui.theme.CaptionStyle
import app.pubky.ui.theme.InterTight
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.Spacing

/** Over Home, once, after the onboarding (iOS `WelcomeView`). Whatever closes the sheet does so for good. */
@Composable
internal fun WelcomeSheet(arrival: Arrival, viewer: String) = ProfileSheet(stringResource(R.string.welcome_title), isOpen = arrival.showsWelcome, close = arrival::dismissWelcome) {
    // Nexus may not know the profile yet: this is the one just saved.
    val nobody = NexusUserDetails(id = viewer, name = "", indexedAt = 0)
    WelcomeContent(LocalOwnPosts.current?.profile?.shown(nobody) ?: nobody, explore = arrival::dismissWelcome)
}

/** What the sheet holds. Split from it so a test can size it. */
@Composable
internal fun WelcomeContent(profile: NexusUserDetails, explore: () -> Unit) {
    Column(
        verticalArrangement = Arrangement.spacedBy(Spacing.s6),
        modifier = Modifier
            .testTag(TestTags.SCREEN_WELCOME)
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(start = Spacing.s6, end = Spacing.s6, bottom = Spacing.s6),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.s2)) {
            FormHeading(stringResource(R.string.welcome_title))
            Text(stringResource(R.string.welcome_subtitle), style = CaptionStyle, color = PubkyColors.MutedForeground)
        }
        StepCard {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(Spacing.s4),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Avatar(name = profile.name.trim().ifEmpty { null }, size = 96.dp, user = profile)
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(Spacing.s1)) {
                    Text(
                        text = profile.name,
                        style = TextStyle(fontFamily = InterTight, fontWeight = FontWeight.Bold, fontSize = 18.sp, lineHeight = 28.sp),
                        color = PubkyColors.Foreground,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.testTag(TestTags.WELCOME_NAME),
                    )
                    if (profile.bio.isNotEmpty()) Text(profile.bio, style = CaptionStyle, color = PubkyColors.MutedForeground, textAlign = TextAlign.Center)
                }
                CopyPubkyPill(profile.id, Modifier, fullWidth = false)
            }
        }
        PubkyButton(
            text = stringResource(R.string.welcome_explore),
            onClick = explore,
            variant = PubkyButtonVariant.Action,
            size = PubkyButtonSize.Large,
            modifier = Modifier.testTag(TestTags.WELCOME_EXPLORE),
        )
    }
}
