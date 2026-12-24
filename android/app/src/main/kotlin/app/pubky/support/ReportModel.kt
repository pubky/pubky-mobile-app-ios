package app.pubky.support

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** iOS `ReportPostModel`: an issue, then a reason, then sent. As there, no step leads back and nothing asks before the text is thrown away. */
class ReportModel(
    form: (send: suspend (reason: String, name: String) -> SupportOutcome) -> SupportForm,
    send: suspend (issue: ReportIssue, reason: String, name: String) -> SupportOutcome,
    private val close: () -> Unit,
) {
    enum class Step { ISSUE, REASON, SENT }

    var issue: ReportIssue? by mutableStateOf(null)
        private set

    private var asksForReason by mutableStateOf(false)

    val form = form { reason, name -> send(checkNotNull(issue), reason, name) }

    val step: Step
        get() = when {
            form.isSent -> Step.SENT
            asksForReason -> Step.REASON
            else -> Step.ISSUE
        }

    fun choose(issue: ReportIssue) {
        if (step == Step.ISSUE) this.issue = issue
    }

    /** "Continue". Copyright Infringement closes the form and opens web's own with [open]. */
    fun goOn(open: (address: String) -> Unit) {
        when (issue) {
            null -> Unit
            ReportIssue.COPYRIGHT -> {
                close()
                open(COPYRIGHT_URL)
            }
            else -> asksForReason = true
        }
    }

    /** Sends the report, once there is a reason. */
    fun submit() {
        if (step == Step.REASON) form.submit()
    }

    /** Cancel, "You're welcome!" and system back. While the report is on its way none does anything. */
    fun cancel() {
        if (!form.isSubmitting) close()
    }

    companion object {
        const val COPYRIGHT_URL = "${SupportService.WEB_URL}/copyright"
    }
}
