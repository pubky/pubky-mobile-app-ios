package app.pubky.compose

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.pubky.nexus.NexusReader
import app.pubky.session.SessionLogin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * The one composer of a login that can be open, and the notice after it: iOS's `ComposePresenter` and `PublishNoticeCenter`. Part of the
 * login's [app.pubky.Feed], and over with it ([end]).
 *
 * It lives in [scope], which outlives the activity: a rebuilt activity finds the composer as it was, also one that is publishing, so
 * nothing of it is in the activity's saved state. Only the end of the process ends it, and what is left then is the draft
 * ([saveDraft], whenever the app leaves the foreground), which the next process opens again ([restore]). On the main thread.
 */
class Composers(
    private val writes: PostWrites,
    private val reader: NexusReader,
    private val ownPosts: OwnPosts,
    store: ComposerDraftStore,
    private val scope: CoroutineScope,
) {
    /** Makes those of a feed, of which there is one for each login. */
    fun interface Factory {
        fun composers(reader: NexusReader, ownPosts: OwnPosts, login: SessionLogin): Composers
    }

    private val drafts = ComposerDrafts(store, reader, scope)

    /** The composer on screen. */
    var open: ComposerModel? by mutableStateOf(null)
        private set

    /** What was published last, until it is dismissed. */
    var notice: PublishNotice? by mutableStateOf(null)
        private set

    private var restoring: Job? = null
    private var hasEnded = false

    /**
     * Opens the composer that was open when the last process was left, with what was typed. Once: the first call decides, and one that is
     * open by then stays.
     */
    fun restore() {
        if (restoring != null) return
        restoring = scope.launch {
            val draft = drafts.read()?.takeIf { it.hasContent } ?: return@launch
            open(ComposeContext.of(draft.target), draft)
        }
    }

    /** Opens a composer, unless one is open. While the draft is still being read it waits: a new composer would write over it. */
    fun start(context: ComposeContext) {
        restore()
        val read = checkNotNull(restoring)
        if (read.isCompleted) {
            open(context, draft = null)
        } else {
            scope.launch {
                read.join()
                open(context, draft = null)
            }
        }
    }

    private fun open(context: ComposeContext, draft: ComposerDraft?) {
        if (open != null || hasEnded || !reader.isOpen) return
        open = ComposerModel(context, writes, reader, ownPosts, scope, drafts, draft) { published ->
            open = null
            notice = PublishNotice.of(published, context)
        }
    }

    /** The user has closed the composer. */
    fun close() {
        open?.end()
        open = null
    }

    /** The app leaves the foreground. */
    fun saveDraft() {
        open?.saveDraft()
    }

    /** [shown] goes, unless a newer one has taken its place. */
    fun dismiss(shown: PublishNotice) {
        if (notice == shown) notice = null
    }

    /** The login has ended: its composer closes, and nothing opens or is told any more. */
    fun end() {
        hasEnded = true
        close()
        notice = null
    }
}
