package app.pubky.collections

import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.pubky.R
import app.pubky.attachments.PickedContent
import app.pubky.attachments.PreparedAttachment
import app.pubky.compose.ComposeRules
import app.pubky.profile.FieldError
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * One New Collection flow (iOS `NewCollectionModel`): the first-time intro, then the form, and its save. [CollectionCuration.form] while it is open,
 * so it outlives a rotation, and as on iOS not the process. On the main thread.
 *
 * The cover's file is this form's until the collection is stored; then it is shown from the device ([app.pubky.compose.OwnPosts.localFile]).
 */
class NewCollectionModel internal constructor(
    needsIntro: Boolean,
    val limits: CollectionLimits,
    /** Null offers no background. */
    private val covers: CoverPicker?,
    private val scope: CoroutineScope,
    /** Stores what the form says, in its turn: then the form is gone, or [failed]. */
    private val store: (NewCollectionModel) -> Unit,
) {
    /** "Welcome to Collections" comes first, for somebody who has none. */
    var showsIntro by mutableStateOf(needsIntro)
        private set
    var name by mutableStateOf("")
        private set
    var description by mutableStateOf("")
        private set
    var layout by mutableStateOf(CollectionLayout.GRID)
        private set

    /** As it will be uploaded ([CoverPicker]). */
    var cover: PreparedAttachment? by mutableStateOf(null)
        private set

    /** Why the last pick was refused. It holds up the save until another works or [removeCover]: the form does not have what was picked. */
    var coverError: Int? by mutableStateOf(null)
        private set
    var isPreparingCover by mutableStateOf(false)
        private set
    var isSaving by mutableStateOf(false)
        private set

    /** Why the last save failed. */
    var error: Int? by mutableStateOf(null)
        private set

    private var wasNamed by mutableStateOf(false)

    /** The last pick alone counts, and none that was dropped. */
    private var picks = 0
    private var opening: Job? = null
    private var isDiscarded = false

    /** As for a profile's picture: the system's picker was opened for this form. */
    internal var awaitsPick = false

    val canPickCover: Boolean get() = covers != null

    /** Only once a name that was typed is erased. */
    val nameError: FieldError? get() = FieldError(R.string.collection_form_title_required).takeIf { wasNamed && isUnnamed }

    val canSave: Boolean get() = !isUnnamed && !isSaving && !isPreparingCover && coverError == null

    private val isUnnamed get() = ComposeRules.trimmed(name).isEmpty()

    fun continueToForm() {
        showsIntro = false
    }

    fun typeName(typed: String) {
        if (isSaving) return
        name = typed
        if (typed.isNotEmpty()) wasNamed = true
    }

    fun typeDescription(typed: String) {
        if (!isSaving) description = typed
    }

    fun choose(layout: CollectionLayout) {
        if (!isSaving) this.layout = layout
    }

    /** A picture was picked. It takes the place of the one before once it is prepared, and that of one still being opened at once. */
    fun pick(content: PickedContent) {
        val covers = covers ?: return
        if (isSaving || isDiscarded) return
        dropPick()
        val pick = picks
        coverError = null
        isPreparingCover = true
        opening = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val taken = covers.take(content)
                if (pick != picks) {
                    (taken as? CoverPick.Taken)?.let { covers.remove(it.picture) }
                    return@launch
                }
                when (taken) {
                    is CoverPick.Taken -> {
                        dropCover()
                        cover = taken.picture
                    }
                    is CoverPick.Refused -> coverError = taken.message
                    CoverPick.NotLoaded -> Unit
                }
            } finally {
                if (pick == picks) isPreparingCover = false
            }
        }
    }

    fun removeCover() {
        if (isSaving) return
        dropPick()
        dropCover()
        coverError = null
    }

    fun save() {
        if (!canSave || isDiscarded) return
        isSaving = true
        error = null
        store(this)
    }

    /** Nothing was stored that is known of. The form and its cover stay for another try. */
    internal fun failed(@StringRes message: Int) {
        isSaving = false
        error = message
    }

    /** The form is over, and nothing was stored of it: its file goes, and what is still being opened. */
    internal fun discard() {
        isDiscarded = true
        dropPick()
        dropCover()
    }

    /** Its provider is cancelled and what it gave is deleted. */
    private fun dropPick() {
        picks += 1
        isPreparingCover = false
        opening?.cancel()
        opening = null
    }

    private fun dropCover() {
        cover?.let { covers?.remove(it) }
        cover = null
    }

    override fun toString(): String = "NewCollectionModel(<redacted>)"
}
