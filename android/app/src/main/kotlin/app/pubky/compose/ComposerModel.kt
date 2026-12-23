package app.pubky.compose

import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.TextRange
import app.pubky.attachments.AttachmentPublisher
import app.pubky.attachments.AttachmentRefusal
import app.pubky.attachments.AttachmentTools
import app.pubky.attachments.PickOrigin
import app.pubky.attachments.PickedContent
import app.pubky.attachments.PostOutcomeUnknownException
import app.pubky.attachments.PreparationException
import app.pubky.attachments.UploadedAttachment
import app.pubky.home.MentionNames
import app.pubky.nexus.EmbeddedPost
import app.pubky.nexus.NexusException
import app.pubky.nexus.NexusReader
import app.pubky.nexus.NexusUserDetails
import app.pubky.nexus.SocialUri.PostRef
import app.pubky.nexus.TimelinePost
import app.pubky.posttext.PostLink
import app.pubky.social.TagTarget
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.UUID

/**
 * One composer, from the first letter until the homeserver has the post: iOS's `ComposerModel`, without articles.
 *
 * The text is [textField]'s alone. The keyboard and this change it there, and nothing copies it back, so what an input method is still
 * composing is never replaced by an older text. The limit waits for it: it applies to what was put in once that is no longer being
 * composed ([textChanged]). Until then the text can be over the limit, which the counter shows and Post does not take.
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

    val textField = TextFieldState(initialTextOf(context, draft))

    /** The text at the last [textChanged], and at the last one while nothing was being composed: the limit measures against that. */
    private var known = textField.text.toString()
    private var settled = known

    /** How much of [settled] the user's edits since have left alone, from its start and from its end. What is between was replaced. */
    private var untouchedStart = Int.MAX_VALUE
    private var untouchedEnd = Int.MAX_VALUE

    /**
     * For the field of [textField]: it only reads what each edit of the user replaces, and changes nothing, which leaves a composition as it is.
     *
     * Pasting from the menu and a hardware keyboard replace what they say. Of the keyboard's edits Compose reports only what differs: where its
     * text starts or ends like the selection it replaces, the part they share counts as untouched. That shows only when the result would run
     * over the limit: the shared end stays, and what was put in is cut before it. After one edit nothing the user did not replace is lost. Of edits
     * in several places before the text has settled, all from the first place to the last counts as replaced: when the result runs over the
     * limit, untouched text between them can be cut too. Undo, redo and [TextFieldState.edit] are not
     * seen here; [ComposeRules.fittingEdit] then compares the texts.
     */
    val inputTransformation = InputTransformation {
        for (index in 0 until changes.changeCount) {
            val replaced = changes.getOriginalRange(index)
            untouchedStart = minOf(untouchedStart, replaced.min)
            untouchedEnd = minOf(untouchedEnd, originalText.length - replaced.max)
        }
    }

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
    val attachments = DraftAttachments(tools.takeUnless { context is ComposeContext.Edit }, writes.limits.attachments, scope, ::contentChanged)

    /** The homeserver has the post, so its draft is not to come back. */
    private var isAccepted = false
    private var hasEnded = false

    init {
        deriveTags()
        scope.launch { loadedAuthor = reader.viewerDetails() }
    }

    val isEdit: Boolean get() = context is ComposeContext.Edit
    private val isRepost: Boolean get() = context is ComposeContext.Repost

    val limits: ComposeLimits get() = writes.limits

    val length: Int get() = ComposeRules.length(textField.text.toString())

    /** Negative over the limit. */
    val remaining: Int get() = limits.postLength - length

    val isOverLimit: Boolean get() = remaining < 0

    val isPublishing: Boolean get() = phase == Phase.Publishing

    val isEditable: Boolean get() = phase == Phase.Editing || phase is Phase.Failed

    private val hasText: Boolean get() = ComposeRules.specsLength(textField.text.toString()) > 0

    /** An edit keeps the post's files. */
    private val keepsFiles: Boolean get() = (context as? ComposeContext.Edit)?.post?.details?.attachments.orEmpty().isNotEmpty()

    private val hasAttachments: Boolean get() = attachments.items.isNotEmpty()

    val canPublish: Boolean get() =
        isEditable && !attachments.isLoading && !isOverLimit && (hasText || hasAttachments || isRepost || keepsFiles)

    /** Whether closing would lose something. */
    val hasContent: Boolean get() = hasText || explicitTags.isNotEmpty() || tagDraft.isNotEmpty() || hasAttachments || keepsFiles

    // The text

    /**
     * [textField] changed: its text, its caret, or what is being composed. The screen calls it for every change, and this after its own.
     * While something is being composed the text is left alone, over the limit or not.
     */
    fun textChanged() {
        if (!isEditable) {
            // Typed in the moment before the field became read-only.
            if (textField.text.toString() != known) put(ComposeRules.Edited(known, known.length))
            settle(known)
            return
        }
        if (textField.composition == null) {
            val text = textField.text.toString()
            if (text != settled) {
                val replaced = if (untouchedStart == Int.MAX_VALUE) null else untouchedStart until settled.length - untouchedEnd
                val fitting = ComposeRules.fittingEdit(settled, text, textField.selection.end, limits.postLength, replaced)
                if (fitting.text != text) put(fitting)
            }
            settle(textField.text.toString())
        }
        val text = textField.text.toString()
        if (text != known) {
            known = text
            contentChanged()
            deriveTags()
        }
        mentions.update(text, textField.selection.end)
    }

    private fun settle(text: String) {
        settled = text
        untouchedStart = Int.MAX_VALUE
        untouchedEnd = Int.MAX_VALUE
    }

    /** Ends what the input method is composing and keeps it, as the keyboard itself does. */
    private fun commitComposition() {
        val composing = textField.composition ?: return
        val caret = textField.selection
        textField.edit {
            // Put in again as it is: that is what ends a composition from here.
            replace(composing.start, composing.end, asCharSequence().substring(composing.start, composing.end))
            selection = caret
        }
    }

    /** Changes only what differs, so the rest keeps its place for the keyboard. */
    private fun put(edited: ComposeRules.Edited) {
        val old = textField.text.toString()
        val start = old.commonPrefixWith(edited.text).length
        val end = old.substring(start).commonSuffixWith(edited.text.substring(start)).length
        textField.edit {
            replace(start, old.length - end, edited.text.substring(start, edited.text.length - end))
            selection = TextRange(edited.caret)
        }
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
        if (ComposeRules.length(edited.text) > limits.postLength) return false
        put(edited)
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

    private fun deriveTags() {
        derivedTags = if (isEdit) {
            emptyList()
        } else {
            val hashtags = ComposeRules.hashtagLabels(known, writes::storedLabel)
            ComposeRules.mergeTagLabels(explicitTags, hashtags, limits.tags).drop(explicitTags.size)
        }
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
        attachments.add(picks, origin)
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

    // Publishing

    /** Nothing is prepared for what it is now, and the last failure was another's. */
    private fun contentChanged() {
        prepared = null
        unanswered = null
        if (phase is Phase.Failed) phase = Phase.Editing
    }

    /** Post. Does nothing while a publish runs, so a second tap sends nothing. */
    fun publish() {
        if (!isEditable || hasEnded) return
        commitComposition()
        // Also what was typed in the moment before the tap, which the screen has not said yet.
        textChanged()
        if (!canPublish) return
        phase = Phase.Publishing
        mentions.dismiss()
        attachments.clearRefused()
        // As they were checked: the field can still change before it becomes read-only.
        val text = known
        val tags = explicitTags
        publishing = scope.launch {
            try {
                send(text, tags)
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

    private suspend fun send(text: String, explicitTags: List<String>) {
        val sent = (if (publisher != null && hasAttachments) sendWithFiles(publisher, text, explicitTags) else sendText(text, explicitTags)) ?: return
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
    private suspend fun sendText(text: String, explicitTags: List<String>): Sent? {
        val post = prepared ?: prepare(text, explicitTags).also { prepared = it }
        if (!isCurrent) return null
        writes.publish(post)
        if (!isCurrent) return null
        accepted()
        return Sent(post, if (isEdit) TagOutcome(emptyList(), emptyList()) else writes.writeTags(post))
    }

    private suspend fun sendWithFiles(publisher: AttachmentPublisher, text: String, explicitTags: List<String>): Sent {
        val items = attachments.items
        val published = unanswered?.let { publisher.resend(it, ::accepted) } ?: publisher.publish(
            attachments = items.mapNotNull { it.attachment },
            onPrepared = { index, picture -> attachments.prepared(items[index].id, picture) },
            onAccepted = ::accepted,
        ) { newPost(text, explicitTags, it) }
        return Sent(published.post, published.tags, published.uploads)
    }

    /** The homeserver has the post. Told before the tags: the app can be killed while those are written. */
    private fun accepted() {
        if (!isCurrent) return
        isAccepted = true
        if (!isEdit) drafts?.remove()
    }

    private suspend fun prepare(text: String, explicitTags: List<String>): PreparedPost =
        if (context is ComposeContext.Edit) writes.prepareEdit(context.post.ref, text) else newPost(text, explicitTags)

    private fun newPost(text: String, explicitTags: List<String>, files: List<PostAttachment> = emptyList()): PreparedPost = writes.prepare(
        content = text,
        parent = (context as? ComposeContext.Reply)?.parent?.ref,
        original = (context as? ComposeContext.Repost)?.original?.ref,
        explicitTags = explicitTags,
        attachments = files,
    )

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
        drafts?.save(ComposerDraft(target, textField.text.toString(), explicitTags, tagDraft))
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

    private companion object {
        /** A draft's or an edited post's text is kept whole, over the limit or not. The caret starts at its end. */
        fun initialTextOf(context: ComposeContext, draft: ComposerDraft?): String =
            if (context is ComposeContext.Edit) context.post.details.content else draft?.text.orEmpty()
    }
}

/** The viewer's own profile; null when Nexus has none or cannot be reached. */
internal suspend fun NexusReader.viewerDetails(): NexusUserDetails? = try {
    read { nexus, epoch -> nexus.fetchUserDetails(listOf(viewer), viewer, epoch)[viewer] }
} catch (_: NexusException) {
    null
}
