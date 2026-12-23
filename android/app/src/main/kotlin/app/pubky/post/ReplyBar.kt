package app.pubky.post

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.pubky.R
import app.pubky.compose.LocalOwnPosts
import app.pubky.home.CaptionStyle
import app.pubky.home.PostActions
import app.pubky.home.displayName
import app.pubky.nexus.NexusUserDetails
import app.pubky.nexus.TimelinePost
import app.pubky.ui.Avatar
import app.pubky.ui.TestTags
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.Spacing

/**
 * Under a post's thread (iOS `ReplyBar`, web `QuickReply`): the viewer's picture and "Reply to …", which opens the composer. It takes no
 * text itself, and lies below the list, over none of it. [post] is as Nexus gave it.
 */
@Composable
internal fun ReplyBar(post: TimelinePost, actions: PostActions, modifier: Modifier = Modifier) {
    val loaded by produceState<NexusUserDetails?>(null, actions) { value = actions.viewer() }
    val viewer = loaded?.let { LocalOwnPosts.current?.profile?.shown(it) ?: it }
    val name = displayName(post) ?: stringResource(R.string.post_reply_nameless)
    val label = stringResource(R.string.post_a11y_reply_to, name)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.s3),
        modifier = modifier
            .fillMaxWidth()
            .testTag(TestTags.POST_DETAIL_REPLY_BAR)
            .background(PubkyColors.Background)
            .clickable(role = Role.Button) { actions.replyTo(post) }
            .semantics { contentDescription = label }
            .padding(horizontal = Spacing.s4, vertical = Spacing.s2),
    ) {
        Avatar(name = viewer?.name?.trim()?.ifEmpty { null }, size = 40.dp, user = viewer)
        Box(
            contentAlignment = Alignment.CenterStart,
            modifier = Modifier
                .weight(1f)
                .background(PubkyColors.Secondary.copy(alpha = 0.6f), CircleShape)
                .border(1.dp, PubkyColors.Border, CircleShape)
                .heightIn(min = 44.dp)
                .padding(horizontal = Spacing.s4, vertical = Spacing.s3),
        ) {
            Text(
                stringResource(R.string.post_reply_to, name),
                style = CaptionStyle,
                color = PubkyColors.MutedForeground,
                modifier = Modifier.clearAndSetSemantics {},
            )
        }
    }
}
