package app.pubky.moderation

import app.pubky.nexus.NexusTag

/** Which tags make content moderated: the iPhone app's `ModerationRules`, the web's `detectModerationFromTags`. */
data class ModerationRules(
    /** The moderation account's pubky. */
    val moderatorId: String,
    /** The labels that count when it adds them. */
    val labels: Set<String>,
) {
    /** A tag with one of [labels], exactly, that the moderation account is a tagger of. Never with an empty [moderatorId]. */
    fun isModerated(tags: List<NexusTag>): Boolean =
        moderatorId.isNotEmpty() && tags.any { it.label in labels && moderatorId in it.taggers }

    companion object {
        /** iOS's `AppConfiguration.production` (`moderationID`, `moderatedTags`), the web's runtime config. */
        val PRODUCTION = ModerationRules(
            moderatorId = "euarj183st16psbzusb44usk8i1k5foubnw7zt3n3j8h9zxg6hro",
            labels = setOf("nudity"),
        )
    }
}
