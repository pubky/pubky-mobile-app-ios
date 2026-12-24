package app.pubky.compose

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.pubky.R
import app.pubky.home.CaptionStyle
import app.pubky.home.CardShape
import app.pubky.home.link
import app.pubky.posttext.PostLink
import app.pubky.ui.TestTags
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.Spacing
import kotlinx.coroutines.delay
import java.util.UUID

/** The short confirmation after a publish (iOS `PublishNotice`), with the post it offers to show. */
data class PublishNotice(
    val kind: Kind,
    val someTagsFailed: Boolean,
    /** The new post, a plain repost's original, or the post a reply answers; null after an edit, which is where it was, and for a profile, a collection or a saved feed. */
    val target: PostLink.Post?,
    /** Two of the same words are two notices. */
    val id: String = UUID.randomUUID().toString(),
) {
    enum class Kind(@param:StringRes val message: Int) {
        POST(R.string.publish_notice_post),
        REPLY(R.string.publish_notice_reply),
        REPOST(R.string.publish_notice_repost),
        EDIT(R.string.publish_notice_edit),
        PROFILE(R.string.publish_notice_profile),
        COLLECTION(R.string.collection_created),
        FEED_CREATED(R.string.feed_created),
        FEED_UPDATED(R.string.feed_updated),
        FEED_DELETED(R.string.feed_deleted),
    }

    val message: Int @StringRes get() = if (someTagsFailed) R.string.publish_notice_tags_failed else kind.message

    /** What to show over the post [top]: no "View" of what is there already, and nothing at all for a reply that joined it. */
    fun shown(top: PostLink.Post?): PublishNotice? = when {
        target == null || target != top -> this
        kind == Kind.REPLY && !someTagsFailed -> null
        else -> copy(target = null)
    }

    override fun toString(): String = "PublishNotice(<redacted>)"

    companion object {
        fun of(published: ComposerModel.Published, context: ComposeContext): PublishNotice {
            val (kind, target) = when (context) {
                ComposeContext.Post -> Kind.POST to published.post
                is ComposeContext.Reply -> Kind.REPLY to context.parent.link
                is ComposeContext.Repost -> Kind.REPOST to if (published.isPlainRepost) context.original.link else published.post
                is ComposeContext.Edit -> Kind.EDIT to null
            }
            return PublishNotice(kind, published.someTagsFailed, target)
        }
    }
}

/**
 * [notice] at the top of the screen for four seconds, or for as long as an accessibility service asks for (iOS `PublishNoticeBanner`).
 * [top] is the post whose screen is shown.
 */
@Composable
internal fun PublishNoticeBanner(notice: PublishNotice, top: PostLink.Post?, view: (PostLink.Post) -> Unit, dismiss: () -> Unit, modifier: Modifier = Modifier) {
    val shown = notice.shown(top)
    val haptics = LocalHapticFeedback.current
    val accessibility = LocalAccessibilityManager.current
    // Not again for a rebuilt activity.
    var felt by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(notice.id) {
        if (felt != notice.id) {
            felt = notice.id
            haptics.performHapticFeedback(HapticFeedbackType.Confirm)
        }
        if (shown != null) delay(accessibility?.calculateRecommendedTimeoutMillis(LIFETIME_MILLIS, containsText = true, containsControls = true) ?: LIFETIME_MILLIS)
        dismiss()
    }
    if (shown == null) return
    Banner(R.drawable.ic_check, PubkyColors.Brand, stringResource(shown.message), dismiss, modifier.testTag(TestTags.PUBLISH_NOTICE)) {
        shown.target?.let { post ->
            TextButton(
                onClick = {
                    dismiss()
                    view(post)
                },
                modifier = Modifier.testTag(TestTags.PUBLISH_NOTICE_VIEW),
            ) { Text(stringResource(R.string.publish_notice_view), style = MaterialTheme.typography.labelLarge, color = PubkyColors.Brand) }
        }
    }
}

/** One line at the top of the screen that is read out when it comes, with [action] and a button that closes it. */
@Composable
internal fun Banner(@DrawableRes icon: Int, tint: Color, message: String, dismiss: () -> Unit, modifier: Modifier = Modifier, action: @Composable () -> Unit = {}) {
    Surface(
        shape = CardShape,
        color = PubkyColors.Card,
        contentColor = PubkyColors.Foreground,
        border = BorderStroke(1.dp, PubkyColors.Border),
        modifier = modifier.fillMaxWidth().padding(horizontal = Spacing.s4),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.s1),
            modifier = Modifier.padding(start = Spacing.s4, top = Spacing.s1, end = Spacing.s1, bottom = Spacing.s1),
        ) {
            Icon(painterResource(icon), contentDescription = null, tint = tint, modifier = Modifier.size(16.dp))
            Text(
                text = message,
                style = CaptionStyle,
                modifier = Modifier.weight(1f).padding(horizontal = Spacing.s2, vertical = Spacing.s2).semantics { liveRegion = LiveRegionMode.Polite },
            )
            action()
            IconButton(onClick = dismiss) {
                Icon(painterResource(R.drawable.ic_x), stringResource(R.string.publish_notice_dismiss), tint = PubkyColors.MutedForeground, modifier = Modifier.size(16.dp))
            }
        }
    }
}

private const val LIFETIME_MILLIS = 4_000L
