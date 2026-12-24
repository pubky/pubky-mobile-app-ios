package app.pubky.profile

import androidx.compose.foundation.background
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.pubky.R
import app.pubky.nexus.NexusUser
import app.pubky.social.LocalFollows
import app.pubky.ui.PubkyButton
import app.pubky.ui.PubkyButtonSize
import app.pubky.ui.PubkyButtonVariant
import app.pubky.ui.TestTags
import app.pubky.ui.theme.PubkyColors

/** What a Follow button shows and does; it is disabled while its write is on its way. */
private class FollowState(val isFollowing: Boolean, val isEnabled: Boolean, val toggle: () -> Unit)

/** Null for the viewer and where nothing can be written: there is no button then. */
@Composable
private fun followState(user: NexusUser): FollowState? {
    val pubky = user.details.id
    val follows = LocalFollows.current?.takeIf { it.canFollow(pubky) } ?: return null
    val nexus = user.relationship.following
    return FollowState(follows.isFollowing(pubky, nexus), !follows.isPending(pubky)) { follows.toggle(pubky, nexus) }
}

@Composable
private fun label(isFollowing: Boolean) = stringResource(if (isFollowing) R.string.following else R.string.follow)

@Composable
private fun hint(isFollowing: Boolean) = stringResource(if (isFollowing) R.string.follow_a11y_unfollow else R.string.follow_a11y_follow)

/** iOS `FollowButton`, the pill of a profile's header. */
@Composable
internal fun FollowPill(user: NexusUser, modifier: Modifier = Modifier) {
    val state = followState(user) ?: return
    val hint = hint(state.isFollowing)
    PubkyButton(
        text = label(state.isFollowing),
        onClick = state.toggle,
        variant = PubkyButtonVariant.Secondary,
        size = PubkyButtonSize.Small,
        enabled = state.isEnabled,
        icon = if (state.isFollowing) R.drawable.ic_user_round_check else R.drawable.ic_user_round_plus,
        labelStyle = PillLabel,
        modifier = modifier.testTag(TestTags.followButton(user.details.id)).semantics {
            selected = state.isFollowing
            // The button's own action, under this name.
            onClick(label = hint, action = null)
        },
    )
}

/** iOS `FollowButton`, the circle of a person's card: 32 dp to look at and 48 dp to touch. */
@Composable
internal fun FollowCircle(user: NexusUser, modifier: Modifier = Modifier, isLocked: Boolean = false) {
    val state = followState(user) ?: return
    val isEnabled = state.isEnabled && !isLocked
    val label = label(state.isFollowing)
    val hint = hint(state.isFollowing)
    val interactions = remember { MutableInteractionSource() }
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .testTag(TestTags.followButton(user.details.id))
            .size(48.dp)
            .alpha(if (isEnabled) 1f else 0.5f)
            .selectable(state.isFollowing, interactions, indication = null, enabled = isEnabled, role = Role.Button, onClick = state.toggle)
            .semantics {
                contentDescription = label
                onClick(label = hint, action = null)
            },
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.size(32.dp).clip(CircleShape).background(PubkyColors.Secondary).indication(interactions, ripple()),
        ) {
            Icon(
                painter = painterResource(if (state.isFollowing) R.drawable.ic_check else R.drawable.ic_user_round_plus),
                contentDescription = null,
                tint = PubkyColors.SecondaryForeground,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}
