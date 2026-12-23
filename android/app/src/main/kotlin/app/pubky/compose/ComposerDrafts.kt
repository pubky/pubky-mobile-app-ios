package app.pubky.compose

import app.pubky.nexus.NexusReader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

/**
 * One login's draft in [store], and the only way a composer writes one. Once the login has ended ([NexusReader.isOpen]) nothing is
 * written or removed any more: an explicit sign-out ends it first and removes the drafts after ([ComposerDraftStore] runs what it is
 * asked in the order it was asked), so no write of a composer that is still there can come after the removal, or be another account's.
 *
 * [scope] outlives the activity. On the main thread.
 */
class ComposerDrafts(private val store: ComposerDraftStore, private val reader: NexusReader, private val scope: CoroutineScope) {
    suspend fun read(): ComposerDraft? = if (reader.isOpen) store.read(reader.viewer).takeIf { reader.isOpen } else null

    /** Removes the saved one when there is nothing in [draft] to keep. */
    fun save(draft: ComposerDraft) = inOrder { if (draft.hasContent) store.write(reader.viewer, draft) else store.remove(reader.viewer) }

    fun remove() = inOrder { store.remove(reader.viewer) }

    /** Undispatched, so that the store is asked before this returns. */
    private fun inOrder(change: suspend () -> Unit) {
        if (reader.isOpen) scope.launch(start = CoroutineStart.UNDISPATCHED) { change() }
    }
}
