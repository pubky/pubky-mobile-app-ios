package app.pubky.debug

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * The made-up viewer's notifications in [SyntheticNexus], newest first, eleven minutes apart from its origin back: [COUNT], which is two full
 * pages and a short one. The first page has every type the app knows but one, about a post, a collection and an article, one it does not know,
 * and an entry that is malformed; the later ones are follows and mentions. The third page alone has a removed profile tag ([RARE_TYPE]), so that a filter for
 * it has to page on. They name people and posts of the feed.
 */
class SyntheticNotifications(private val origin: Long) {
    private val entries: List<JsonObject> by lazy {
        val first = firstPage()
        first.mapIndexed { index, (type, fields) -> entry(index, type, fields) } +
            (first.size until COUNT).map { index ->
                when {
                    index == COUNT - 2 -> entry(index, RARE_TYPE, mapOf("untagged_by" to BO, "tag_label" to "synthetic"))
                    index % 2 == 0 -> entry(index, "follow", mapOf("followed_by" to CY))
                    else -> entry(index, "mention", mapOf("mentioned_by" to ADA, "post_uri" to SyntheticNexus.postUri(SyntheticNexus.ADA, 1)))
                }
            }
    }

    /** The mark that leaves the first [NEW] of them new. */
    val readUntil: Long = timeOf(NEW)

    /** The JSON of a page of [limit], from [start] back or, when that is null, from the newest. */
    fun page(start: Long?, limit: Int): String = buildJsonArray {
        entries.filterIndexed { index, _ -> start == null || timeOf(index) <= start }.take(limit).forEach { add(it) }
    }.toString()

    private fun timeOf(index: Int): Long = origin - index * STEP_MILLIS

    private fun entry(index: Int, type: String, fields: Map<String, String>): JsonObject = buildJsonObject {
        // As text it is no time to Nexus's readers, so the entry is malformed.
        if (type == MALFORMED) put("timestamp", "soon") else put("timestamp", timeOf(index))
        putJsonObject("body") {
            put("type", type)
            fields.forEach { (name, value) -> put(name, value) }
        }
    }

    private fun firstPage(): List<Pair<String, Map<String, String>>> {
        val post = SyntheticNexus.postUri(SyntheticNexus.ADA, 10)
        val collection = SyntheticNexus.postUri(SyntheticNexus.ADA, SyntheticNexus.COLLECTIONS_FROM + 1)
        val article = SyntheticNexus.postUri(SyntheticNexus.BO, 31)
        return listOf(
            "reply" to mapOf("replied_by" to ADA, "parent_post_uri" to post, "reply_uri" to SyntheticNexus.postUri(SyntheticNexus.BO, 9)),
            "follow" to mapOf("followed_by" to BO),
            "post_deleted" to mapOf("deleted_by" to CY, "deleted_uri" to post),
            // Somebody without a profile.
            "tag_post" to mapOf("tagged_by" to SyntheticNexus.UNINDEXED.id, "tag_label" to "synthetic", "post_uri" to post),
            MALFORMED to mapOf("followed_by" to BO),
            "synthetic_type" to mapOf("followed_by" to ADA),
            "new_friend" to mapOf("followed_by" to ADA),
            "tag_profile" to mapOf("tagged_by" to BO, "tag_label" to "synthetic"),
            "repost" to mapOf("reposted_by" to CY, "repost_uri" to SyntheticNexus.postUri(SyntheticNexus.CY, 11), "embed_uri" to post),
            "mention" to mapOf("mentioned_by" to ADA, "post_uri" to post),
            "post_edited" to mapOf("edited_by" to BO, "edited_uri" to article),
            "unfollow" to mapOf("unfollowed_by" to CY),
            "lost_friend" to mapOf("unfollowed_by" to CY),
            "untag_post" to mapOf("untagged_by" to BO, "tag_label" to "synthetic", "post_uri" to post),
            "tag_post" to mapOf("tagged_by" to BO, "tag_label" to "synthetic", "post_uri" to collection, "post_kind" to "collection"),
            "reply" to mapOf("replied_by" to BO, "parent_post_uri" to article, "reply_uri" to post, "post_kind" to "long"),
            "repost" to mapOf("reposted_by" to ADA, "repost_uri" to post, "embed_uri" to collection, "post_kind" to "collection"),
            "mention" to mapOf("mentioned_by" to BO, "post_uri" to article, "post_kind" to "article"),
            "post_deleted" to mapOf("deleted_by" to ADA, "deleted_uri" to article, "post_kind" to "article"),
            "follow" to mapOf("followed_by" to SyntheticNexus.NAMELESS.id),
        )
    }

    companion object {
        const val COUNT = 46

        /** How many come later than [readUntil]; the malformed one is not among them. */
        const val NEW = 4

        /** The malformed one is left out of what the app loads. */
        const val FIRST_PAGE = 19

        const val RARE_TYPE = "untag_profile"
        private const val MALFORMED = "malformed"
        private const val STEP_MILLIS = 11 * 60 * 1000L
        private val ADA = SyntheticNexus.ADA.id
        private val BO = SyntheticNexus.BO.id
        private val CY = SyntheticNexus.CY.id
    }
}
