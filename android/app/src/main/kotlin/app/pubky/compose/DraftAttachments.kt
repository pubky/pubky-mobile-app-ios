package app.pubky.compose

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.pubky.attachments.Attachment
import app.pubky.attachments.AttachmentRefusal
import app.pubky.attachments.AttachmentTools
import app.pubky.attachments.IntakeResult
import app.pubky.attachments.OriginalPicture
import app.pubky.attachments.PickOrigin
import app.pubky.attachments.PickedContent
import app.pubky.attachments.PreparedAttachment
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** One picked item of a draft, in its place from the moment it is picked. */
data class DraftAttachment(
    /** Its own within the draft. */
    val id: Int,
    private val origin: PickOrigin,
    /** Null while it loads. */
    val attachment: Attachment? = null,
    /** It still loads and is known to be a video. */
    private val isVideo: Boolean = false,
) {
    enum class Kind { IMAGE, VIDEO, AUDIO, FILE }

    val isLoading: Boolean get() = attachment == null

    /** What a loading document is, only its provider knows: it is a file until it is there. An item of the photo library is a picture until it is copied. */
    val kind: Kind get() = when (attachment) {
        is OriginalPicture -> Kind.IMAGE
        is PreparedAttachment -> when (attachment.mimeType.substringBefore('/')) {
            "image" -> Kind.IMAGE
            "video" -> Kind.VIDEO
            "audio" -> Kind.AUDIO
            else -> Kind.FILE
        }
        null -> if (isVideo) Kind.VIDEO else if (origin == PickOrigin.DOCUMENTS) Kind.FILE else Kind.IMAGE
    }

    /** A file's own; a picture has none to show, and neither has a video of the photo library, whose name is random. */
    val name: String? get() = (attachment as? PreparedAttachment)?.name?.takeIf { origin == PickOrigin.DOCUMENTS && kind != Kind.IMAGE }
}

/** So many picks were not attached, all for [reason]. */
data class RefusedPicks(val reason: AttachmentRefusal, val count: Int)

/**
 * The attachments of one composer's draft: the part of iOS's `ComposerModel` that holds them. It owns their files: one goes as its
 * item is removed, and all of them with [deleteAll], unless the published post has taken them over. On the main thread.
 *
 * Whether anything may change now is the composer's to say. [changed] tells it that what would be published is another.
 */
class DraftAttachments internal constructor(
    /** Null attaches nothing. */
    private val tools: AttachmentTools?,
    /** How many it holds: another number once the post is an article. */
    private val limit: () -> Int,
    private val scope: CoroutineScope,
    private val changed: () -> Unit,
) {
    /** In the order picked. */
    var items: List<DraftAttachment> by mutableStateOf(emptyList())
        private set

    /** What was not attached of the last picks, by reason, in the order the reasons came up. */
    var refused: List<RefusedPicks> by mutableStateOf(emptyList())
        private set

    private val loads = mutableMapOf<Int, Job>()
    private var made = 0

    val isLoading: Boolean get() = items.any { it.isLoading }

    /** How many more fit. */
    val room: Int get() = if (tools == null) 0 else maxOf(0, limit() - items.size)

    /**
     * Takes in what was picked, as much as fits, each a loading item until its file is checked. The rest is refused without being looked at.
     * Nothing changes yet for a post that is waiting to be sent again: that needs an item to be there.
     */
    internal fun add(picks: List<PickedContent>, origin: PickOrigin) {
        val tools = tools ?: return
        clearRefused()
        val room = room
        if (picks.size > room) refuse(if (room == 0) AttachmentRefusal.NO_ROOM else AttachmentRefusal.TOO_MANY)
        for (pick in picks.take(room)) {
            val id = made++
            items += DraftAttachment(id, origin)
            loads[id] = scope.launch { finish(id, tools.accept(pick, origin) { isVideo(id) }) }
        }
    }

    private fun isVideo(id: Int) {
        items = items.map { if (it.id == id) it.copy(isVideo = true) else it }
    }

    private fun finish(id: Int, result: IntakeResult) {
        loads -= id
        if (items.none { it.id == id }) {
            // Removed as its file came.
            if (result is IntakeResult.Taken) delete(result.attachment)
            return
        }
        when (result) {
            is IntakeResult.Taken -> {
                replace(id, result.attachment)
                changed()
            }
            is IntakeResult.Refused -> {
                items = items.filterNot { it.id == id }
                refuse(result.reason)
            }
        }
    }

    /** Takes the item [id] out, also one that still loads, and deletes its file. */
    internal fun remove(id: Int) {
        val removed = items.firstOrNull { it.id == id } ?: return
        items -= removed
        loads.remove(id)?.cancel()
        clearRefused()
        if (removed.attachment == null) return
        delete(removed.attachment)
        changed()
    }

    /** The post becomes an article, whose one picture is picked anew: all of them go, also those that still load, and it is said. */
    internal fun dropForArticle() {
        if (items.isEmpty()) return
        stopLoading()
        deleteAll()
        clearRefused()
        refuse(AttachmentRefusal.ARTICLE)
    }

    /** The picture of the item [id] has been sanitized; its original is deleted already. */
    internal fun prepared(id: Int, picture: PreparedAttachment) = replace(id, picture)

    private fun replace(id: Int, attachment: Attachment) {
        items = items.map { if (it.id == id) it.copy(attachment = attachment) else it }
    }

    internal fun refuse(reason: AttachmentRefusal) {
        val known = refused.any { it.reason == reason }
        refused = if (known) refused.map { if (it.reason == reason) it.copy(count = it.count + 1) else it } else refused + RefusedPicks(reason, 1)
    }

    internal fun clearRefused() {
        refused = emptyList()
    }

    internal fun stopLoading() {
        loads.values.forEach { it.cancel() }
        loads.clear()
        items = items.filterNot { it.isLoading }
    }

    /** The draft is gone, and nothing uses its files any more. */
    internal fun deleteAll() {
        items.forEach { item -> item.attachment?.let(::delete) }
        items = emptyList()
    }

    private fun delete(attachment: Attachment) {
        tools?.scratch?.remove(attachment.file)
    }
}
