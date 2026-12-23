package app.pubky.social

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import app.pubky.compose.WriteException
import app.pubky.compose.compositeIdOf
import app.pubky.compose.forget
import app.pubky.nexus.NexusReader
import app.pubky.nexus.NexusRepository.Key
import app.pubky.nexus.NexusTag
import app.pubky.nexus.TimelinePost
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

/** What a tag is on: the post [postId] of [pubky], or without one their profile. */
data class TagTarget(val pubky: String, val postId: String? = null) {
    override fun toString(): String = "TagTarget(<redacted>)"

    companion object {
        fun of(post: TimelinePost) = TagTarget(post.details.author, post.details.id)

        /** The post at [url]; null when it is none. */
        fun ofPost(url: String): TagTarget? = compositeIdOf(url)?.let { TagTarget(it.substringBefore(':'), it.substringAfter(':')) }
    }
}

/** Why a tag was not changed. Every failure is another object, so that each is told. */
sealed class TagFailure {
    /** What was typed is no valid label. Nothing was sent. */
    class NotAllowed : TagFailure()

    class Refused(val error: WriteException) : TagFailure()
}

/**
 * The viewer's tags on posts and profiles, over what Nexus says: the state of iOS's `TagModel`. A change shows at once wherever the target
 * is drawn and is taken back when the homeserver refuses it; accepted, it holds for the rest of the login, as Nexus follows seconds to
 * minutes later.
 *
 * Part of the login's [app.pubky.compose.OwnPosts], as a deletion depends on it; [Tagging] writes. Once the login has ended
 * ([NexusReader.isOpen]) nothing here is shown any more, and a late answer changes nothing. On the main thread.
 *
 * What is moderated is judged by Nexus's tags alone, never by [shown].
 */
class OwnTags internal constructor(private val reader: NexusReader) {
    private data class Tag(val target: TagTarget, val label: String) {
        override fun toString(): String = "Tag(<redacted>)"
    }

    /** What the viewer chose: whether they have the tag on the target. In the order they first chose it. */
    private var chosen by mutableStateOf(emptyMap<Tag, Boolean>())

    /** Whose write is on its way. */
    private var pending by mutableStateOf(emptySet<Tag>())

    private var failure: TagFailure? by mutableStateOf(null)

    /** Why the last change failed, until the next one or [dismissError]. */
    val lastError: TagFailure? get() = failure?.takeIf { reader.isOpen }

    /** [nexus], the tags Nexus gave for [target], with what the viewer changed; new labels at the end. The same list when nothing applies. */
    fun shown(target: TagTarget, nexus: List<NexusTag>): List<NexusTag> {
        if (chosen.isEmpty() || !reader.isOpen) return nexus
        val own = chosen.entries.filter { it.key.target == target }.associate { it.key.label to it.value }
        if (own.isEmpty()) return nexus
        val changed = nexus.map { tag ->
            val mine = own[tag.label]
            when {
                mine == null || mine == isOwn(tag) -> tag
                mine -> tag.copy(taggers = tag.taggers + reader.viewer, taggersCount = tag.taggersCount + 1, relationship = true)
                else -> tag.copy(taggers = tag.taggers - reader.viewer, taggersCount = maxOf(0, tag.taggersCount - 1), relationship = false)
            }
        }
        val known = nexus.mapTo(HashSet()) { it.label }
        return changed + own.filter { (label, mine) -> mine && label !in known }.keys
            .map { NexusTag(it, taggers = listOf(reader.viewer), taggersCount = 1, relationship = true) }
    }

    /** Whether [tag] is the viewer's too. */
    fun isOwn(tag: NexusTag): Boolean = tag.isTaggedBy(reader.viewer)

    fun isPending(target: TagTarget, label: String): Boolean = Tag(target, label) in pending

    /** [labels] were written on [target] with a post: they show there at once. Nothing is sent. */
    fun showWritten(labels: List<String>, target: TagTarget) {
        chosen += labels.map { Tag(target, it) to true }
    }

    fun dismissError() {
        failure = null
    }

    internal fun refuse() {
        failure = TagFailure.NotAllowed()
    }

    /** Whether the viewer has the tag [label] on [target], for which Nexus last gave [nexus]. */
    internal fun has(target: TagTarget, label: String, nexus: List<NexusTag>): Boolean =
        chosen[Tag(target, label)]?.takeIf { reader.isOpen } ?: isNexusOwn(label, nexus)

    private fun isNexusOwn(label: String, nexus: List<NexusTag>): Boolean = nexus.any { it.label == label && isOwn(it) }

    /** Shows the tag as [isTagged] and asks [request] to make it so. Nothing while its last write is on its way. */
    internal suspend fun change(target: TagTarget, label: String, isTagged: Boolean, nexus: List<NexusTag>, request: suspend () -> Unit) {
        val tag = Tag(target, label)
        if (!reader.isOpen || tag in pending) return
        val was = has(target, label, nexus)
        failure = null
        pending += tag
        chosen += tag to isTagged
        var isAccepted = false
        try {
            request()
            isAccepted = true
        } catch (error: WriteException) {
            failure = TagFailure.Refused(error)
        } finally {
            pending -= tag
            // Back to Nexus's word where that is what was shown, so that its next one counts again.
            if (!isAccepted) chosen = if (was == isNexusOwn(label, nexus)) chosen - tag else chosen + (tag to was)
        }
        if (isAccepted) reader.forget(listOf(cacheKey(target)))
    }

    /** What the cache has of [target] and its tags (iOS `TagModel.invalidate`). */
    private fun cacheKey(target: TagTarget): String =
        if (target.postId == null) Key.userView(target.pubky, reader.viewer) else Key.post("${target.pubky}:${target.postId}", reader.viewer)
}

/**
 * Adds and removes the viewer's tags: what iOS's `TagModel` does over its state, [own]. Part of the login's [app.pubky.compose.Composers]. The
 * writes run in [scope], which outlives a screen and a rotation. On the main thread.
 */
class Tagging(
    val own: OwnTags,
    /** Of the login: what the panel of a card reads the tags with. */
    val reader: NexusReader,
    private val writes: SocialWrites,
    private val scope: CoroutineScope,
    /** A label as it is stored; null when it is not a valid one. */
    private val storedLabel: (String) -> String?,
) {
    /** Adds the viewer's tag [label] to [target], or removes it when they have it there. [nexus] is what Nexus last gave for [target]. */
    fun toggle(target: TagTarget, label: String, nexus: List<NexusTag>) = change(target, label, isTagged = !own.has(target, label, nexus), nexus)

    /** Adds what was typed. One that is no valid label is not sent, and said so ([OwnTags.lastError]); nothing typed is nothing to add. */
    fun add(target: TagTarget, typed: String, nexus: List<NexusTag>) {
        if (typed.isBlank()) return
        val label = storedLabel(typed)
        when {
            label == null -> own.refuse()
            !own.has(target, label, nexus) -> change(target, label, isTagged = true, nexus)
        }
    }

    private fun change(target: TagTarget, label: String, isTagged: Boolean, nexus: List<NexusTag>) {
        // Undispatched: two presses in one frame are one write.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            own.change(target, label, isTagged, nexus) { if (isTagged) writes.tag(target, label) else writes.untag(target, label) }
        }
    }
}

/** The login's [Tagging]; null where nothing can be written, and tags are labels there. */
val LocalTagging = staticCompositionLocalOf<Tagging?> { null }
