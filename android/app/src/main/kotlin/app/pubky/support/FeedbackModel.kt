package app.pubky.support

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** iOS `FeedbackModel`: some text, then sent, and a question before unsent text is thrown away. */
class FeedbackModel(val form: SupportForm, private val close: () -> Unit) {
    /** "Do you want to close it?" is open. Not in the activity's saved state, which outlives the text it asks about. */
    var asksToDiscard by mutableStateOf(false)
        private set

    /** Cancel, and system back. While the message is on its way neither does anything. */
    fun cancel() {
        when {
            form.isSubmitting -> Unit
            form.hasContent && !form.isSent -> asksToDiscard = true
            else -> close()
        }
    }

    fun keep() {
        asksToDiscard = false
    }

    fun discard() {
        asksToDiscard = false
        close()
    }
}
