package app.pubky.support

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import app.pubky.R

/** iOS `ReportIssue`: web's issues in web's order. [id] is what the report route validates and files. */
enum class ReportIssue(val id: String, @get:StringRes val label: Int, @get:DrawableRes val icon: Int) {
    PERSONAL_INFO("personal-info", R.string.report_issue_personal_info, R.drawable.ic_square_user_round),
    HATE_SPEECH("hate-speech", R.string.report_issue_hate_speech, R.drawable.ic_face_slightly_frowning),
    HARASSMENT("harassment", R.string.report_issue_harassment, R.drawable.ic_hand),
    CHILD_ABUSE("child-abuse", R.string.report_issue_child_abuse, R.drawable.ic_person_standing),
    TERRORISM("terrorism", R.string.report_issue_terrorism, R.drawable.ic_megaphone),
    VIOLENCE("violence", R.string.report_issue_violence, R.drawable.ic_shield_alert),
    ILLEGAL_SALES("illegal-sales", R.string.report_issue_illegal_sales, R.drawable.ic_shopping_basket),
    SEXUAL_CONTENT("sexual-content", R.string.report_issue_sexual_content, R.drawable.ic_flame),

    /** Sends nothing: the web app has a form of its own for it. */
    COPYRIGHT("copyright", R.string.report_issue_copyright, R.drawable.ic_copyright),
}
