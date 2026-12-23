package app.pubky.compose

import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.pubky.R

/** The parts of the article editor, shown one at a time, as iOS's segments and the web's tabs on a phone. */
enum class ArticleSection(@param:StringRes val label: Int) {
    CONTENT(R.string.article_section_content),
    TITLE(R.string.article_section_title),

    /** The cover's place. */
    HEADER(R.string.article_section_header),
    PREVIEW(R.string.article_section_preview),
}

/**
 * What a composer that writes an article has beside a post's: its title, and which part of the editor is shown. The composer's text is
 * the body, and its one attachment the cover. As the composer it outlives the activity.
 */
class ArticleDraft internal constructor(
    title: String,
    limits: ComposeLimits,
    /** Without [ArticleSection.HEADER] for an edit, which leaves the cover as it is. */
    val sections: List<ArticleSection>,
) {
    val title = LimitedText(title, refusesWhole = true) { limits.articleTitle }

    var section: ArticleSection by mutableStateOf(ArticleSection.CONTENT)
        internal set

    override fun toString(): String = "ArticleDraft(<redacted>)"
}
