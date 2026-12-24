package app.pubky.feeds

import app.pubky.compose.ComposeLimits
import app.pubky.compose.ComposeRules
import app.pubky.compose.v1Kind
import app.pubky.rustadapter.FeedConfigValue
import java.util.Locale

/** What the viewer wants a saved feed to be (iOS `CustomFeedDraft`): the raw values a stored one has. The defaults are a new feed's. */
data class FeedDraft(
    val name: String = "",
    val icon: String = FeedRules.DEFAULT_ICON,
    val tags: List<String> = emptyList(),
    val domainTags: List<String> = emptyList(),
    val reach: String = "all",
    val sort: String = "recent",
    val layout: String = "columns",
    /** A post kind, null for all. */
    val content: String? = null,
) {
    override fun toString(): String = "FeedDraft(<redacted>)"

    companion object {
        /** All that [feed] has, so that an edit keeps what the form does not offer. */
        fun of(feed: CustomFeed) = FeedDraft(
            name = feed.name,
            icon = feed.icon ?: FeedRules.DEFAULT_ICON,
            tags = feed.config.tags.orEmpty(),
            domainTags = feed.config.domainTags.orEmpty(),
            reach = feed.config.reach,
            sort = feed.config.sort,
            layout = feed.config.layout,
            content = feed.config.content,
        )
    }
}

/** The rules of saving a feed (iOS `CustomFeedRules`, from the web). The form keeps to them, and says none of them. */
class FeedRules(private val limits: ComposeLimits) {
    /** Whether [draft] has a post or a profile tag, not too many of either, and profile tags only where the reach takes them. */
    fun admits(draft: FeedDraft): Boolean {
        val tags = normalized(draft.tags)
        val domainTags = normalized(draft.domainTags)
        return (tags.isNotEmpty() || domainTags.isNotEmpty()) && tags.size <= limits.tags && domainTags.size <= limits.tags &&
            (domainTags.isEmpty() || draft.reach in PROFILE_TAG_REACHES)
    }

    /** What the crate is given: no tags as null, which it wants, and the profile tags sorted by UTF-16 unit, as on the web. */
    fun configOf(draft: FeedDraft) = FeedConfigValue(
        tags = normalized(draft.tags).ifEmpty { null },
        domainTags = normalized(draft.domainTags).sorted().ifEmpty { null },
        reach = draft.reach,
        layout = draft.layout,
        sort = draft.sort,
        content = draft.content?.let(::v1Kind),
    )

    /** [icon], one this app does not have included; what is no icon's name becomes the default instead of failing the write. */
    fun iconOf(icon: String): String = ComposeRules.trimmed(icon).lowercase(Locale.ROOT)
        .takeIf { it.length <= limits.feedIcon && KEBAB_CASE.matches(it) } ?: DEFAULT_ICON

    /** As the specs store them, without the empty and repeated ones, in order. */
    private fun normalized(tags: List<String>): List<String> = tags
        .map { tag -> ComposeRules.trimmed(tag).map { if (it in 'A'..'Z') it.lowercaseChar() else it }.joinToString("") }
        .filter { it.isNotEmpty() }
        .distinct()

    companion object {
        const val DEFAULT_ICON = "activity"

        /** `network` is Home's name for `wot`. */
        private val PROFILE_TAG_REACHES = setOf("network", "wot", "following", "friends", "me")
        private val KEBAB_CASE = Regex("[a-z0-9]+(?:-[a-z0-9]+)*")
    }
}
