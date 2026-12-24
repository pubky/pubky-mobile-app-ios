package app.pubky.support

/** The test tags of the forms to Pubky's support desk, named as iOS's identifiers; [app.pubky.ui.TestTags] has all others. */
object SupportTags {
    /** Under Settings' FAQ. */
    const val SEND_FEEDBACK = "settings.sendFeedback"

    const val FEEDBACK = "screen.feedback"
    const val FEEDBACK_TEXT = "feedback.text"
    const val FEEDBACK_COUNTER = "feedback.counter"
    const val FEEDBACK_SEND = "feedback.send"
    const val FEEDBACK_ERROR = "feedback.error"
    const val FEEDBACK_CANCEL = "feedback.cancel"
    const val FEEDBACK_DISCARD = "feedback.discard"
    const val FEEDBACK_KEEP = "feedback.keep"
    const val FEEDBACK_DONE = "feedback.done"

    /** In the "More" menu of a post. */
    const val POST_MENU_REPORT = "post.menu.report"

    const val REPORT = "screen.reportPost"
    const val REPORT_CONTINUE = "report.continue"
    const val REPORT_CANCEL = "report.cancel"
    const val REPORT_REASON = "report.reason"
    const val REPORT_COUNTER = "report.counter"
    const val REPORT_SUBMIT = "report.submit"
    const val REPORT_ERROR = "report.error"
    const val REPORT_DONE = "report.done"

    fun reportIssue(issue: ReportIssue): String = "report.issue.${issue.id}"
}
