@file:UseSerializers(StrictLongSerializer::class)

package app.pubky.notifications

import app.pubky.nexus.StrictLongSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers

/**
 * An entry of `v1/user/{id}/notifications`: iOS `NexusNotification`. Only the time and the type are required, so a type this version
 * does not know still decodes.
 */
@Serializable
data class NexusNotification(
    /** Epoch milliseconds. */
    val timestamp: Long,
    val body: Body,
) {
    @Serializable
    data class Body(
        val type: String,
        @SerialName("followed_by") val followedBy: String? = null,
        @SerialName("unfollowed_by") val unfollowedBy: String? = null,
        @SerialName("tagged_by") val taggedBy: String? = null,
        @SerialName("untagged_by") val untaggedBy: String? = null,
        @SerialName("tag_label") val tagLabel: String? = null,
        @SerialName("post_uri") val postUri: String? = null,
        @SerialName("post_kind") val postKind: String? = null,
        @SerialName("replied_by") val repliedBy: String? = null,
        @SerialName("reply_uri") val replyUri: String? = null,
        @SerialName("parent_post_uri") val parentPostUri: String? = null,
        @SerialName("reposted_by") val repostedBy: String? = null,
        @SerialName("repost_uri") val repostUri: String? = null,
        @SerialName("embed_uri") val embedUri: String? = null,
        @SerialName("mentioned_by") val mentionedBy: String? = null,
        @SerialName("deleted_by") val deletedBy: String? = null,
        @SerialName("deleted_uri") val deletedUri: String? = null,
        @SerialName("edited_by") val editedBy: String? = null,
        @SerialName("edited_uri") val editedUri: String? = null,
    ) {
        override fun toString(): String = "NexusNotification.Body(<redacted>)"
    }

    /** Who did it. */
    val actor: String?
        get() = with(body) {
            followedBy ?: unfollowedBy ?: taggedBy ?: untaggedBy ?: repliedBy ?: repostedBy ?: mentionedBy ?: deletedBy ?: editedBy
        }

    /** Also what it is about: one person can tag two posts, or one post twice, in the same millisecond. */
    val id: String
        get() {
            val subject = with(body) { listOfNotNull(postUri, tagLabel, replyUri, repostUri, embedUri, deletedUri, editedUri) }
            return "$timestamp:${body.type}:${actor.orEmpty()}:${subject.joinToString("|")}"
        }

    override fun toString(): String = "NexusNotification(<redacted>)"
}
