package app.pubky.support

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.pubky.compose.ComposeRules
import app.pubky.compose.LimitedText
import app.pubky.nexus.NexusUserDetails
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch

/**
 * Who sends a message, as its form shows them and sends their name: iOS `ViewerNameLookup`. The name saved in this login goes first, else
 * Nexus's.
 */
class SupportViewer(
    val pubky: String,
    private val scope: CoroutineScope,
    private val savedName: () -> String?,
    /** Null when Nexus has none or cannot be reached. */
    private val load: suspend () -> NexusUserDetails?,
) {
    /** For the picture. */
    var details: NexusUserDetails? by mutableStateOf(null)
        private set

    /** Null until one that is not blank is known. */
    val name: String? get() = usable(savedName()) ?: usable(details?.name)

    private var reading: Deferred<NexusUserDetails?>? = null

    /** The name to send. A read under way is waited for, and one that failed is made again. */
    suspend fun resolveName(): String? {
        if (name == null) read()
        return name
    }

    suspend fun read() {
        val read = reading ?: scope.async { load() }.also { reading = it }
        val found = read.await()
        if (reading === read) reading = null
        if (found != null) details = found
    }

    private fun usable(name: String?) = name?.takeIf { it.trimmedAsOnIos().isNotEmpty() }
}

/**
 * The text of one message and its sending: what iOS's `FeedbackModel` and `ReportPostModel` have in common. It lives in [scope], which outlives
 * the activity, so a rotation changes nothing. It is never saved: as on iOS, the end of the process drops the text. On the main thread.
 */
class SupportForm(
    val viewer: SupportViewer,
    private val scope: CoroutineScope,
    /** Whether the login goes on. Nothing is sent after it. */
    private val isOpen: () -> Boolean,
    private val send: suspend (text: String, name: String) -> SupportOutcome,
) {
    /** Counts UTF-16 units as web's field does. */
    val text = LimitedText("") { MAX_LENGTH }

    var isSubmitting by mutableStateOf(false)
        private set

    var isSent by mutableStateOf(false)
        private set

    /** Why the last try failed, until the next. */
    var failure: SupportOutcome.Failed? by mutableStateOf(null)
        private set

    val hasContent: Boolean get() = trimmed.isNotEmpty()

    val canSubmit: Boolean get() = hasContent && !isSubmitting && !isSent

    /** Code points, as web counts them for the eye. */
    val characterCount: Int get() = text.field.text.let { Character.codePointCount(it, 0, it.length) }

    private val trimmed get() = text.field.text.toString().trimmedAsOnIos()

    init {
        // So that the form shows the viewer, and mostly need not ask when it is sent.
        scope.launch { viewer.read() }
    }

    /** Sends the text once: a tap while it is on its way, or after it arrived, does nothing. */
    fun submit() {
        if (!canSubmit) return
        // What the keyboard is still composing counts too, and only then is held to the limit.
        text.commitComposition()
        text.changed()
        val message = trimmed
        if (message.isEmpty()) return
        failure = null
        isSubmitting = true
        scope.launch {
            try {
                val name = viewer.resolveName()
                val outcome = if (name == null || !isOpen()) SupportOutcome.NoName() else send(message, name)
                if (outcome is SupportOutcome.Failed) failure = outcome else isSent = true
            } finally {
                isSubmitting = false
            }
        }
    }

    companion object {
        const val MAX_LENGTH = 1_000
    }
}

/** Swift's `.whitespacesAndNewlines`, which has the zero-width space too. */
private fun String.trimmedAsOnIos(): String = trim { ComposeRules.isWhiteSpace(it) || it == '\u200B' }
