package app.pubky.profile

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.dismiss
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import app.pubky.R
import app.pubky.nexus.NexusUserDetails
import app.pubky.ui.Avatar
import app.pubky.ui.TestTags

/**
 * The picture of a profile's header, or the initial in its place: a button that shows it enlarged, on any profile, as on iOS. A flagged
 * picture that is covered takes the first tap itself, which uncovers it ([Avatar]); TalkBack's opens it, still covered.
 */
@Composable
internal fun HeaderAvatar(user: NexusUserDetails) {
    val name = shownName(user)
    val hint = stringResource(R.string.profile_a11y_open_picture)
    var isEnlarged by rememberSaveable { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    var wasEnlarged by remember { mutableStateOf(isEnlarged) }
    LaunchedEffect(isEnlarged) {
        // Where a keyboard is in use. TalkBack goes back to where it was in the screen's window by itself.
        if (wasEnlarged && !isEnlarged) focus.requestFocus()
        wasEnlarged = isEnlarged
    }
    Box(
        Modifier
            .testTag(TestTags.PROFILE_AVATAR)
            .focusRequester(focus)
            .clip(CircleShape)
            .clickable(onClickLabel = hint, role = Role.Button) { isEnlarged = true }
            .semantics { contentDescription = name },
    ) { Avatar(name = user.name.trim().ifEmpty { null }, size = 64.dp, user = user) }
    if (isEnlarged) EnlargedAvatar(user, name) { isEnlarged = false }
}

/**
 * iOS `AvatarZoomView`, web `AvatarZoomModal`: the picture as a large circle over the dimmed profile. A dialog, so a window of its own, as
 * the media viewer is: system back closes it, and nothing behind it can be reached.
 */
@Composable
private fun EnlargedAvatar(user: NexusUserDetails, name: String, close: () -> Unit) = Dialog(
    onDismissRequest = close,
    properties = DialogProperties(
        usePlatformDefaultWidth = false,
        decorFitsSystemWindows = false,
        windowTitle = stringResource(R.string.profile_a11y_picture_enlarged, name),
    ),
) {
    // The content dims what is behind it, up to the screen's edges.
    val window = (LocalView.current.parent as? DialogWindowProvider)?.window
    SideEffect { window?.setDimAmount(0f) }
    EnlargedAvatarContent(user, name, close)
}

/** Split from its dialog so a test can size it: a dialog ignores a test's size. */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun EnlargedAvatarContent(user: NexusUserDetails, name: String, close: () -> Unit) {
    val spoken = stringResource(R.string.profile_a11y_picture_enlarged, name)
    BoxWithConstraints(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .fillMaxSize()
            // Another window than the app's, so it says again that tags double as resource IDs.
            .semantics { testTagsAsResourceId = true }
            .testTag(TestTags.PROFILE_AVATAR_BACKDROP)
            .background(Color.Black.copy(alpha = 0.6f))
            // Not `clickable`, which would make the whole screen a stop for the keyboard's focus.
            .pointerInput(close) { detectTapGestures { close() } }
            .windowInsetsPadding(WindowInsets.safeDrawing),
    ) {
        val size = enlargedAvatarSize(maxWidth, maxHeight)
        Box(
            Modifier
                .testTag(TestTags.PROFILE_AVATAR_ENLARGED)
                .semantics {
                    contentDescription = spoken
                    role = Role.Image
                    dismiss { close(); true }
                }
                // The corners of its square are outside the circle, so they close it too.
                .clip(CircleShape)
                .pointerInput(Unit) { detectTapGestures {} },
        ) { Avatar(name = user.name.trim().ifEmpty { null }, size = size, user = user) }
    }
}

/** Web's `min(362px, 90vw)`, as iOS has it, and no more than 90 % of the height either, for landscape. */
internal fun enlargedAvatarSize(width: Dp, height: Dp): Dp = minOf(362.dp, width * 0.9f, height * 0.9f)
