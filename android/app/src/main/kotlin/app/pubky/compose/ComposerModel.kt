package app.pubky.compose

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.pubky.attachments.AttachmentPublisher
import app.pubky.attachments.AttachmentRefusal
import app.pubky.attachments.AttachmentTools
import app.pubky.attachments.PickOrigin
import app.pubky.attachments.PickedContent
import app.pubky.attachments.PostOutcomeUnknownException
import app.pubky.attachments.PreparationException
import app.pubky.attachments.UploadedAttachment
import app.pubky.home.MentionNames
import app.pubky.home.articleOf
import app.pubky.nexus.EmbeddedPost
import app.pubky.nexus.NexusException
import app.pubky.nexus.NexusReader
import app.pubky.nexus.NexusUserDetails
import app.pubky.nexus.SocialUri.PostRef
import app.pubky.nexus.TimelinePost
import app.pubky.posttext.ArticleContent
import app.pubky.posttext.PostLink
import app.pubky.posttext.PostTextCache
import app.pubky.social.TagTarget
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.UUID

/**
 * One composer, from the first letter until the homeserver has the post: iOS's `ComposerModel`. A new post can become an article
 * ([startArticle]), and then has an [article] beside its text, which is the body.
 *
 * The text is [textField]'s, and the limit waits for what is still being composed ([LimitedText]). Until then the text can be over the
 * limit, which the counter shows and Post does not take.
 *
 * A publish makes one [PreparedPost] and keeps it until it is accepted, so trying again sends the same post and never a second one.
 * A change of the text, the tags or the attachments drops it. With attachments ([DraftAttachments]) it is kept only while it may have been
 * stored ([PostOutcomeUnknownException]); a try that failed for certain has left nothing, and the next one uploads again.
 *
 * It belongs to [reader]'s login and is over with it ([end]): no further step of a publish starts, and nothing that answers late is
 * recorded. On the main thread, in [scope], which outlives the activity.
 */
class ComposerModel(
    val context: ComposeContext,
    private val writes: PostWrites,
    private val reader: NexusReader,
    private val ownPosts: OwnPosts,
    private val scope: CoroutineScope,
    /** Null keeps none. */
    private val drafts: ComposerDrafts? = null,
    draft: ComposerDraft? = null,
    /** Null attaches nothing. */
    tools: AttachmentTools? = null,
    /** Where the body of an article is read, which can be long. */
    private val reading: CoroutineDispatcher = Dispatchers.Default,
    /** The post was accepted, and is shown as [OwnPosts] has it: this composer is done. */
    private val onPublished: (Published) -> Unit = {},
) {
    sealed interface Phase {
        data object Editing : Phase

        data object Publishing : Phase

        /** The text is as it was, and Post tries again. */
        data class Failed(val failure: ComposeFailure) : Phase

        data object Published : Phase
    }

    /** What was published, and whether all of its tags were written. */
    data class Published(val post: PostLink.Post, val someTagsFailed: Boolean, val isPlainRepost: Boolean = false) {
        override fun toString(): String = "Published(<redacted>)"
    }

    /** Why the last tag was not added. */
    enum class TagProblem { INVALID, TOO_MANY }

    /** The article an edit opens; null for any other post, and for a malformed one, which is edited as text. */
    private val editedArticle: ArticleContent? = (context as? ComposeContext.Edit)?.let { articleOf(it.post.details, PostTextCache.shared) }

    /** Null for anything but an article. */
    var article: ArticleDraft? by mutableStateOf(
        (editedArticle?.title ?: draft?.articleTitle.takeIf { context == ComposeContext.Post })?.let(::newArticle),
    )
        private set

    private val text = LimitedText(initialText(draft)) { textLimit }

    val textField: TextFieldState get() = text.field

    /** For the field of [textField]. */
    val inputTransformation get() = text.inputTransformation

    val mentions = MentionSearch(reader, scope)

    /** Of the people the post that is answered or reposted mentions. */
    val mentionNames = MentionNames(reader, scope)

    var phase: Phase by mutableStateOf(Phase.Editing)
        private set

    /** The tags the user added, as they are stored. */
    var explicitTags: List<String> by mutableStateOf(draft?.tags.orEmpty())
        private set

    /** Those of the hashtags in the text that will be written too, as far as there is room beside [explicitTags]. */
    var derivedTags: List<String> by mutableStateOf(emptyList())
        private set

    private var typedTag by mutableStateOf(tidiedTag(draft?.tagDraft.orEmpty()))

    var tagProblem: TagProblem? by mutableStateOf(null)
        private set

    private var loadedAuthor: NexusUserDetails? by mutableStateOf(null)

    /** The viewer, once known, as they last saved themselves: nothing waits for it. */
    val author: NexusUserDetails? get() = loadedAuthor?.let(ownPosts.profile::shown)

    private var prepared: PreparedPost? = null
    private var publishing: Job? = null

    /** Names it in the saved state of the activity, for what is picked while another activity is built. */
    val id: String = UUID.randomUUID().toString()

    private val publisher = tools?.publisher

    /** The post with attachments that may have been stored: the next try sends it again. */
    private var unanswered: PostOutcomeUnknownException? = null

    /** An edit has none: it leaves the post's files as they are. */
    val attachments =
        DraftAttachments(tools.takeUnless { context is ComposeContext.Edit }, limit = { if (isArticle) 1 else limits.attachments }, scope, ::contentChanged)

    /** The hashtags in the text, as they are stored. */
    private var hashtags: List<String> = emptyList()
    private var readingHashtags: Job? = null

    /** Why the last publish of the article did nothing, until the next edit. */
    var articleBlocker: ArticleRules.Blocker? by mutableStateOf(null)
        private set

    /** The homeserver has the post, so its draft is not to come back. */
    private var isAccepted = false
    private var hasEnded = false

    init {
        readHashtags()
        scope.launch { loadedAuthor = reader.viewerDetails() }
    }

    val isEdit: Boolean get() = context is ComposeContext.Edit
    private val isRepost: Boolean get() = context is ComposeContext.Repost
    val isArticle: Boolean get() = article != null

    val limits: ComposeLimits get() = writes.limits

    /** Of a post, or of an article's body. */
    private val textLimit: Int get() = if (isArticle) limits.articleBody else limits.postLength

    val length: Int get() = ComposeRules.length(textField.text.toString())

    /** Negative over the limit. */
    val remaining: Int get() = textLimit - length

    val isOverLimit: Boolean get() = remaining < 0

    val isPublishing: Boolean get() = phase == Phase.Publishing

    val isEditable: Boolean get() = phase == Phase.Editing || phase is Phase.Failed

    private val hasText: Boolean get() = ComposeRules.specsLength(textField.text.toString()) > 0

    /** An edit keeps the post's files. */
    private val keepsFiles: Boolean get() = (context as? ComposeContext.Edit)?.post?.details?.attachments.orEmpty().isNotEmpty()

    private val hasAttachments: Boolean get() = attachments.items.isNotEmpty()

    private val title: String? get() = article?.title?.field?.text?.toString()

    val canPublish: Boolean get() {
        if (!isEditable || attachments.isLoading) return false
        title?.let { return ArticleRules.canPublish(it, textField.text.toString(), limits) }
        return !isOverLimit && (hasText || hasAttachments || isRepost || keepsFiles)
    }

    /** Whether closing would lose something. */
    val hasContent: Boolean get() = hasText || title?.let { ComposeRules.trimmed(it).isNotEmpty() } == true || explicitTags.isNotEmpty() || tagDraft.isNotEmpty() || hasAttachments || keepsFiles

    // The text

    /**
     * [textField] changed: its text, its caret, or what is being composed. The screen calls it for every change, and this after its own.
     */
    fun textChanged() {
        // Typed in the moment before the field became read-only.
        if (!isEditable) return text.revert()
        if (text.changed()) {
            contentChanged()
            readHashtags()
        }
        // An article has no mentions, as on iOS.
        if (!isArticle) mentions.update(text.text, textField.selection.end)
    }

    // Mentions

    /** Writes [user] over the mention being typed. One that would run over the limit changes nothing, as on web and iOS. Whether it landed. */
    fun choose(user: NexusUserDetails): Boolean {
        if (!isEditable) return false
        val edited = MentionRules.complete(user.id, textField.text.toString(), textField.selection.end)
        mentions.dismiss()
        return insert(edited)
    }

    /** The toolbar's `@`, in place of what is selected, and apart from a word before it. Whether it landed. */
    fun startMention(): Boolean {
        if (!isEditable) return false
        val text = textField.text.toString()
        val at = textField.selection.min
        val inserted = if (MentionRules.needsSpace(text, at)) " @" else "@"
        return insert(ComposeRules.Edited(text.replaceRange(at, textField.selection.max, inserted), at + inserted.length))
    }

    /** All of it or nothing. */
    private fun insert(edited: ComposeRules.Edited): Boolean {
        if (ComposeRules.length(edited.text) > textLimit) return false
        text.put(edited)
        textChanged()
        return true
    }

    // Tags

    /** What is typed as the next tag, without what no tag can hold. */
    var tagDraft: String
        get() = typedTag
        set(value) {
            val tidied = tidiedTag(value)
            if (tidied == typedTag || !isEditable) return
            typedTag = tidied
            tagProblem = null
        }

    /** Adds [tagDraft] to the tags. One that is there already only clears it; one that cannot be added stays, with [tagProblem]. */
    fun addTag() {
        if (!isEditable) return
        if (ComposeRules.trimmed(tagDraft).isNotEmpty()) {
            val label = writes.storedLabel(tagDraft)
            tagProblem = when {
                label == null -> TagProblem.INVALID
                label !in explicitTags && explicitTags.size >= limits.tags -> TagProblem.TOO_MANY
                else -> null
            }
            if (label == null || tagProblem != null) return
            if (label !in explicitTags) setTags(explicitTags + label)
        }
        typedTag = ""
    }

    fun removeTag(label: String) {
        if (!isEditable) return
        tagProblem = null
        setTags(explicitTags - label)
    }

    private fun setTags(tags: List<String>) {
        explicitTags = tags
        contentChanged()
        deriveTags()
    }

    /** An article's body can be long: it is read in the background, once it has not changed for a moment. A publish reads it itself. */
    private fun readHashtags() {
        readingHashtags?.cancel()
        // An edit writes no tags.
        if (isEdit) return
        if (!isArticle || '#' !in text.text) {
            hashtags = if (isArticle) emptyList() else ComposeRules.hashtagLabels(text.text, writes::storedLabel)
            deriveTags()
            return
        }
        readingHashtags = scope.launch {
            delay(HASHTAGS_MILLIS)
            val body = text.text
            hashtags = withContext(reading) { ArticleRules.hashtagLabels(body, writes::storedLabel) }
            deriveTags()
        }
    }

    private fun deriveTags() {
        derivedTags = ComposeRules.mergeTagLabels(explicitTags, hashtags, limits.tags).drop(explicitTags.size)
    }

    // Attachments

    /** Whether this composer attaches files at all. */
    val attachesFiles: Boolean = tools != null && !isEdit

    val canAttach: Boolean get() = isEditable && attachments.room > 0

    /** What a picker gave; nothing when it was closed. */
    fun attach(picks: List<PickedContent>, origin: PickOrigin) {
        if (!attachesFiles || !isEditable || hasEnded || picks.isEmpty()) return
        // What was not attached takes the place of the failure. A post that waits to be sent again still does.
        if (phase is Phase.Failed) phase = Phase.Editing
        articleBlocker = null
        // A cover is a picture, whatever it was picked with.
        attachments.add(picks, if (isArticle) PickOrigin.PHOTO_LIBRARY else origin)
    }

    /** This device has no such picker. */
    internal fun pickerFailed(refusal: AttachmentRefusal) {
        attachments.clearRefused()
        attachments.refuse(refusal)
    }

    fun removeAttachment(id: Int) {
        if (!isEditable) return
        if (phase is Phase.Failed) phase = Phase.Editing
        attachments.remove(id)
    }

    // The article

    /** "Add article" is for a new post, and there is no way back to one. */
    val offersArticle: Boolean get() = context == ComposeContext.Post && !isArticle

    /** The post becomes an article, and what was typed its body. Its attachments go, which is said: an article has one cover image. */
    fun startArticle() {
        if (!offersArticle || !isEditable || hasEnded) return
        text.commitComposition()
        attachments.dropForArticle()
        article = newArticle("")
        mentions.dismiss()
        // Its limit and its tags are an article's now.
        text.changed()
        contentChanged()
        readHashtags()
    }

    private fun newArticle(title: String) = ArticleDraft(title, limits, ArticleSection.entries.filter { it != ArticleSection.HEADER || !isEdit })

    fun show(section: ArticleSection) {
        val article = article ?: return
        // The field goes, and with it the keyboard's place in it.
        commit()
        article.section = section
    }

    /** As [textChanged], for the field of the [article]'s title. */
    fun titleChanged() {
        val title = article?.title ?: return
        if (!isEditable) title.revert() else if (title.changed()) contentChanged()
    }

    /** Takes what is being composed, and what the screen has not said yet. */
    private fun commit() {
        text.commitComposition()
        textChanged()
        article?.title?.commitComposition()
        titleChanged()
    }

    // Publishing

    /** Nothing is prepared for what it is now, and the last failure was another's. */
    private fun contentChanged() {
        prepared = null
        unanswered = null
        articleBlocker = null
        if (phase is Phase.Failed) phase = Phase.Editing
    }

    /** What a publish sends, as it was checked: the fields can still change before they become read-only. */
    private class Written(
        /** An article's. */
        val title: String?,
        val text: String,
        val tags: List<String>,
    )

    /** Post. Does nothing while a publish runs, so a second tap sends nothing. */
    fun publish() {
        if (!isEditable || hasEnded) return
        commit()
        if (!canPublish) return
        phase = Phase.Publishing
        mentions.dismiss()
        attachments.clearRefused()
        articleBlocker = null
        val written = Written(article?.title?.text, text.text, explicitTags)
        publishing = scope.launch {
            try {
                val blocker = if (written.title == null) null else writes.articleBlocker(written.text, keptSlots)
                if (blocker == null) send(written) else stop(blocker)
            } catch (error: WriteException) {
                fail(ComposeFailure.of(error, context))
            } catch (error: PreparationException) {
                fail(ComposeFailure.of(error, context))
            } catch (error: PostOutcomeUnknownException) {
                unanswered = error
                fail(ComposeFailure.of(error.failure, context))
            }
        }
    }

    private val isCurrent: Boolean get() = !hasEnded && reader.isOpen

    private fun fail(failure: ComposeFailure) {
        if (isCurrent) phase = Phase.Failed(failure)
    }

    /** Nothing was sent. */
    private fun stop(blocker: ArticleRules.Blocker) {
        if (!isCurrent) return
        phase = Phase.Editing
        articleBlocker = blocker
    }

    /** The attachments of an edited post, which its body may go on showing. */
    private val keptSlots: Int get() = (context as? ComposeContext.Edit)?.post?.details?.attachments.orEmpty().size

    private suspend fun send(written: Written) {
        if (!isCurrent) return
        val sent = (if (publisher != null && hasAttachments) sendWithFiles(publisher, written) else sendText(written)) ?: return
        if (!isCurrent) return
        val (post, tags) = sent
        record(post, tags, sent.uploads)
        if (!isCurrent) return
        prepared = null
        unanswered = null
        phase = Phase.Published
        onPublished(Published(PostLink.Post(post.login.owner, post.version.id), someTagsFailed = tags.failed.isNotEmpty(), post.isPlainRepost))
    }

    private data class Sent(val post: PreparedPost, val tags: TagOutcome, val uploads: List<UploadedAttachment> = emptyList()) {
        override fun toString(): String = "Sent(<redacted>)"
    }

    /** Null when the composer was over before the tags. */
    private suspend fun sendText(written: Written): Sent? {
        val post = prepared ?: prepare(written).also { prepared = it }
        if (!isCurrent) return null
        writes.publish(post)
        if (!isCurrent) return null
        accepted()
        return Sent(post, if (isEdit) TagOutcome(emptyList(), emptyList()) else writes.writeTags(post))
    }

    private suspend fun sendWithFiles(publisher: AttachmentPublisher, written: Written): Sent {
        val items = attachments.items
        val published = unanswered?.let { publisher.resend(it, ::accepted) } ?: publisher.publish(
            attachments = items.mapNotNull { it.attachment },
            onPrepared = { index, picture -> attachments.prepared(items[index].id, picture) },
            onAccepted = ::accepted,
        ) { newPost(written, it) }
        return Sent(published.post, published.tags, published.uploads)
    }

    /** The homeserver has the post. Told before the tags: the app can be killed while those are written. */
    private fun accepted() {
        if (!isCurrent) return
        isAccepted = true
        if (!isEdit) drafts?.remove()
    }

    private suspend fun prepare(written: Written): PreparedPost = when {
        context !is ComposeContext.Edit -> newPost(written)
        written.title != null -> writes.prepareArticleEdit(context.post.ref, written.title, written.text)
        else -> writes.prepareEdit(context.post.ref, written.text)
    }

    /** The one file of an article is its cover. */
    private suspend fun newPost(written: Written, files: List<PostAttachment> = emptyList()): PreparedPost =
        if (written.title != null) {
            writes.prepareArticle(written.title, written.text, files.singleOrNull(), written.tags)
        } else {
            writes.prepare(
                content = written.text,
                parent = (context as? ComposeContext.Reply)?.parent?.ref,
                original = (context as? ComposeContext.Repost)?.original?.ref,
                explicitTags = written.tags,
                attachments = files,
            )
        }

    private suspend fun record(post: PreparedPost, tags: TagOutcome, uploads: List<UploadedAttachment>) {
        // A post of its own is recorded with its tags.
        if (post.isPlainRepost) TagTarget.ofPost(post.tagTarget)?.let { ownPosts.tags.showWritten(tags.written, it) }
        when (context) {
            is ComposeContext.Edit -> ownPosts.edited.record(post, context.post)
            else -> ownPosts.published.record(
                post = post,
                writtenTags = tags.written,
                author = author,
                parentReplyCount = (context as? ComposeContext.Reply)?.parent?.post?.counts?.replies,
                original = (context as? ComposeContext.Repost)?.original?.let { EmbeddedPost(it.post, it.author, it.attachments) },
                uploads = uploads,
            )
        }
    }

    private val TimelinePost.ref: PostRef get() = PostRef(details.author, details.id)

    // Leaving

    /** The app leaves the foreground: what is here is kept for the next launch, or the kept one forgotten when there is nothing. */
    fun saveDraft() {
        if (isAccepted || hasEnded) return
        val target = context.draftTarget ?: return
        drafts?.save(ComposerDraft(target, textField.text.toString(), explicitTags, tagDraft, title))
    }

    /** The user closes it, and what is in it goes. An edit leaves the draft of another post alone. */
    fun discard() {
        if (!isEdit) drafts?.remove()
        end()
    }

    /**
     * Closed, or its login has ended: nothing more is sent, saved or shown. The files of its attachments are deleted, those a publish still
     * uses once it has stopped; those of a published post are [OwnPosts]'s by then.
     */
    fun end() {
        hasEnded = true
        mentions.dismiss()
        readingHashtags?.cancel()
        attachments.stopLoading()
        val running = publishing
        running?.cancel()
        if (running == null) deleteFiles() else running.invokeOnCompletion { deleteFiles() }
    }

    private fun deleteFiles() {
        if (phase != Phase.Published) attachments.deleteAll()
    }

    private fun tidiedTag(text: String): String {
        val tidied = text.lowercase(Locale.ROOT).filterNot { ComposeRules.isWhiteSpace(it) || it == ',' || it == ':' }
        val length = tidied.codePointCount(0, tidied.length)
        return if (length <= limits.tagLength) tidied else tidied.substring(0, tidied.offsetByCodePoints(0, limits.tagLength))
    }

    /** A draft's or an edited post's text is kept whole, over the limit or not. The caret starts at its end. */
    private fun initialText(draft: ComposerDraft?): String =
        if (context is ComposeContext.Edit) editedArticle?.body ?: context.post.details.content else draft?.text.orEmpty()

    private companion object {
        const val HASHTAGS_MILLIS = 300L
    }
}

/** The viewer's own profile; null when Nexus has none or cannot be reached. */
internal suspend fun NexusReader.viewerDetails(): NexusUserDetails? = try {
    read { nexus, epoch -> nexus.fetchUserDetails(listOf(viewer), viewer, epoch)[viewer] }
} catch (_: NexusException) {
    null
}
