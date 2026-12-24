package app.pubky.support

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import app.pubky.compose.viewerDetails
import app.pubky.nexus.NexusReader
import app.pubky.profile.SavedProfile
import kotlinx.coroutines.CoroutineScope

/**
 * The form to Pubky's support desk that is open, if any: iOS `SupportPresenter`. Part of the login's [app.pubky.compose.Composers], and over with
 * it: a message on its way then still arrives, as on iOS, but nobody is told of it. On the main thread.
 */
class Support(
    private val service: SupportService,
    private val reader: NexusReader,
    private val saved: SavedProfile,
    private val scope: CoroutineScope,
) {
    var feedback: FeedbackModel? by mutableStateOf(null)
        private set

    var report: ReportModel? by mutableStateOf(null)
        private set

    private var hasEnded = false

    /** "Send feedback". */
    fun openFeedback() {
        if (!canOpen) return
        feedback = FeedbackModel(form { text, name -> service.sendFeedback(reader.viewer, text, name) }) { feedback = null }
    }

    /** "Report post", of the post whose page on the web is [postUrl]. */
    fun openReport(postUrl: String) {
        if (!canOpen) return
        report = ReportModel(::form, send = { issue, reason, name -> service.sendReport(reader.viewer, postUrl, issue, reason, name) }) { report = null }
    }

    private val canOpen get() = !hasEnded && feedback == null && report == null

    /** A new one each time, so what was thrown away or sent never comes back. */
    private fun form(send: suspend (text: String, name: String) -> SupportOutcome) = SupportForm(
        SupportViewer(reader.viewer, scope, savedName = { saved.shown(emptyMap())[reader.viewer] }, load = reader::viewerDetails),
        scope,
        isOpen = { !hasEnded && reader.isOpen },
        send,
    )

    /** The login has ended. */
    fun end() {
        hasEnded = true
        feedback = null
        report = null
    }
}

/** The login's; null where nobody can send anything, and no way to is shown. */
val LocalSupport = staticCompositionLocalOf<Support?> { null }
