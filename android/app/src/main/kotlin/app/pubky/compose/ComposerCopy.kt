package app.pubky.compose

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import app.pubky.R

/** The words of a composer that depend on what it writes (iOS `ComposerModel`'s copy). */
internal enum class ComposerCopy(
    @param:StringRes val title: Int,
    @param:StringRes val placeholder: Int,
    @param:StringRes val publish: Int,
    @param:StringRes val publishing: Int,
    @param:StringRes val discard: Int,
) {
    POST(R.string.composer_title_post, R.string.composer_placeholder_post, R.string.composer_publish_post, R.string.composer_publishing_post, R.string.composer_discard_post),
    REPLY(R.string.composer_title_reply, R.string.composer_placeholder_reply, R.string.composer_publish_post, R.string.composer_publishing_post, R.string.composer_discard_reply),
    REPOST(R.string.composer_title_repost, R.string.composer_placeholder_repost, R.string.composer_publish_repost, R.string.composer_publishing_repost, R.string.composer_discard_repost),
    EDIT(R.string.composer_title_edit, R.string.composer_placeholder_edit, R.string.composer_publish_edit, R.string.composer_publishing_edit, R.string.composer_discard_edit),
    ;

    companion object {
        fun of(context: ComposeContext): ComposerCopy = when (context) {
            ComposeContext.Post -> POST
            is ComposeContext.Reply -> REPLY
            is ComposeContext.Repost -> REPOST
            is ComposeContext.Edit -> EDIT
        }
    }
}

/** The one table from a failure to what the user reads. */
internal val ComposeFailure.message: Int
    @StringRes get() = when (this) {
        ComposeFailure.SESSION_EXPIRED -> R.string.composer_failed_session
        ComposeFailure.STORAGE_FULL -> R.string.composer_failed_storage
        ComposeFailure.POST -> R.string.composer_failed_post
        ComposeFailure.REPLY -> R.string.composer_failed_reply
        ComposeFailure.REPOST -> R.string.composer_failed_repost
        ComposeFailure.EDIT -> R.string.composer_failed_edit
    }

/** What TalkBack says for the button that publishes. */
@Composable
internal fun publishPhrase(model: ComposerModel): String {
    val copy = ComposerCopy.of(model.context)
    val label = stringResource(if (model.isPublishing) copy.publishing else copy.publish)
    return if (model.isOverLimit) stringResource(R.string.composer_a11y_publish_over, label, counterPhrase(model)) else label
}

/** What TalkBack says for the counter. */
@Composable
internal fun counterPhrase(model: ComposerModel): String {
    val remaining = model.remaining
    return if (remaining < 0) {
        pluralStringResource(R.plurals.composer_a11y_over, -remaining, -remaining)
    } else {
        pluralStringResource(R.plurals.composer_a11y_remaining, remaining, remaining)
    }
}
