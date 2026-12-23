package app.pubky.compose

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import app.pubky.R
import app.pubky.attachments.AttachmentRefusal
import app.pubky.attachments.AttachmentTypes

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
    ARTICLE(R.string.composer_title_article, R.string.composer_placeholder_article, R.string.composer_publish_article, R.string.composer_publishing_article, R.string.composer_discard_article),
    EDIT_ARTICLE(R.string.composer_title_edit_article, R.string.composer_placeholder_article, R.string.composer_publish_article, R.string.composer_publishing_edit, R.string.composer_discard_edit),
    ;

    companion object {
        fun of(model: ComposerModel): ComposerCopy = when (model.context) {
            ComposeContext.Post -> if (model.isArticle) ARTICLE else POST
            is ComposeContext.Reply -> REPLY
            is ComposeContext.Repost -> REPOST
            is ComposeContext.Edit -> if (model.isArticle) EDIT_ARTICLE else EDIT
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
        ComposeFailure.PICTURE_TOO_LARGE -> R.string.composer_failed_picture_size
        ComposeFailure.GIF_TOO_LARGE -> R.string.composer_failed_gif_size
        ComposeFailure.CANNOT_COMPRESS -> R.string.composer_failed_compress
        ComposeFailure.UNSUPPORTED_TYPE -> R.string.composer_failed_type
    }

/** The one line over the toolbar: why the last publish failed, else what stopped the article, else what was not attached, a line for each reason. Null when there is neither. */
@Composable
internal fun inlineMessage(model: ComposerModel): String? {
    // Only the lines of a type have a place for it.
    val types = if (model.isArticle) AttachmentTypes.supportedPictures else AttachmentTypes.supportedList
    val failure = (model.phase as? ComposerModel.Phase.Failed)?.failure
    if (failure != null) return stringResource(failure.message, types)
    model.articleBlocker?.let { return stringResource(it.message) }
    return model.attachments.refused.map { it.line(types, model.limits.attachments, model.isArticle) }.joinToString("\n").ifEmpty { null }
}

/** What the user reads for the picks refused for one reason: iOS `ComposerModel.rejectionLine`. */
@Composable
private fun RefusedPicks.line(types: String, inPost: Int, isArticle: Boolean): String = when (reason) {
    AttachmentRefusal.UNSUPPORTED_TYPE -> pluralStringResource(R.plurals.composer_refused_type, count, count, types)
    AttachmentRefusal.PICTURE_TOO_LARGE -> pluralStringResource(R.plurals.composer_refused_picture_size, count, count)
    AttachmentRefusal.FILE_TOO_LARGE -> pluralStringResource(R.plurals.composer_refused_file_size, count, count)
    AttachmentRefusal.PHOTO_LOAD_FAILED -> pluralStringResource(R.plurals.composer_refused_picture_load, count, count)
    AttachmentRefusal.FILE_LOAD_FAILED -> pluralStringResource(R.plurals.composer_refused_file_load, count, count)
    AttachmentRefusal.EMPTY -> pluralStringResource(R.plurals.composer_refused_empty, count, count)
    // Once for a pick, however many were left out.
    AttachmentRefusal.TOO_MANY -> (if (isArticle) 1 else inPost).let { most -> pluralStringResource(R.plurals.composer_refused_some, most, most) }
    AttachmentRefusal.NO_ROOM ->
        if (isArticle) stringResource(R.string.article_cover_taken) else pluralStringResource(R.plurals.composer_refused_all, inPost, inPost)
    AttachmentRefusal.ARTICLE -> stringResource(R.string.article_one_cover)
}

/** What TalkBack says for a tile (iOS `ComposerAttachmentsRow.label`): by its place, and by its name if it has one to show. */
@Composable
internal fun attachmentPhrase(item: DraftAttachment, index: Int, count: Int): String {
    val place = index + 1
    if (item.isLoading) {
        val loading = when (item.kind) {
            DraftAttachment.Kind.IMAGE -> R.string.composer_a11y_loading_picture
            DraftAttachment.Kind.VIDEO -> R.string.composer_a11y_loading_video
            else -> R.string.composer_a11y_loading_file
        }
        return stringResource(loading, place, count)
    }
    val label = when (item.kind) {
        DraftAttachment.Kind.IMAGE -> return stringResource(R.string.composer_a11y_picture, place, count)
        DraftAttachment.Kind.VIDEO -> if (item.name == null) return stringResource(R.string.composer_a11y_library_video, place, count) else R.string.composer_a11y_video
        DraftAttachment.Kind.AUDIO -> R.string.composer_a11y_audio
        DraftAttachment.Kind.FILE -> R.string.composer_a11y_file
    }
    return stringResource(label, place, count, item.name.orEmpty())
}

/** What TalkBack says for the button that publishes. */
@Composable
internal fun publishPhrase(model: ComposerModel): String {
    val copy = ComposerCopy.of(model)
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
