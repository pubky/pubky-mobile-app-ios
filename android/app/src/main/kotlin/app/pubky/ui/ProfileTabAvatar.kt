package app.pubky.ui

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import app.pubky.compose.viewerDetails
import app.pubky.navigation.TopLevelDestination
import app.pubky.nexus.NexusReader
import app.pubky.nexus.NexusUserDetails
import app.pubky.ui.theme.PubkyColors

/**
 * Whom the bottom bar's Profile shows: [reader]'s viewer, or null where there is no account. Until Nexus has told their name and picture they
 * have neither, unless they saved them in this login, which [Avatar] sees to. What could not be loaded is asked for again when another
 * destination is [selected].
 */
@Composable
internal fun viewerInBar(reader: NexusReader?, selected: TopLevelDestination?): NexusUserDetails? {
    if (reader == null) return null
    var loaded by remember(reader) { mutableStateOf<NexusUserDetails?>(null) }
    LaunchedEffect(reader, selected) {
        // The first composition has no destination yet.
        if (selected != null && loaded == null) loaded = reader.viewerDetails()
    }
    return loaded ?: remember(reader) { NexusUserDetails(id = reader.viewer, name = "", indexedAt = 0) }
}

/**
 * The [viewer]'s picture in place of Profile's icon, with iOS's ring when Profile [isSelected]. As large as the icon, so that the item, its pill
 * and its badge are where they are without it.
 */
@Composable
internal fun ProfileTabAvatar(viewer: NexusUserDetails, isSelected: Boolean) = Box {
    Avatar(
        name = viewer.name.trim().ifEmpty { null },
        size = ICON_SIZE,
        user = viewer,
        // A covered picture is a button of its own, which a keyboard would stop at.
        modifier = Modifier.testTag(TestTags.TAB_PROFILE_AVATAR).focusProperties { canFocus = false },
    )
    if (isSelected) Box(Modifier.matchParentSize().border(2.dp, PubkyColors.Foreground, CircleShape).testTag(TestTags.TAB_PROFILE_RING))
    // Takes the touches a covered picture would be shown by, in all of the 48 dp around it that Compose gives a small button. They go on to
    // the item, which opens the profile.
    Box(Modifier.matchParentSize().requiredSize(48.dp).pointerInput(Unit) {})
}

/** `NavigationBarVerticalItemTokens.IconSize`. */
private val ICON_SIZE = 24.dp
