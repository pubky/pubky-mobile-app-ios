@file:UseSerializers(StrictLongSerializer::class, StrictIntSerializer::class, StrictBooleanSerializer::class)

package app.pubky.nexus

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonTransformingSerializer

// Nexus API response types: the iPhone app's `PubkyApp/Nexus/NexusModels.swift` and `NexusUserDetails`
// (`PubkyApp/Profile/UserProfile.swift`), which mirror the web app's `nexus.types.ts`. Every wire key is spelled out
// with @SerialName. Numbers and booleans must be bare JSON values, as Swift requires (StrictJson.kt; Swift alone
// also reads an integral `1.0` as an integer). A Swift `Int` is 64-bit, so every number here is a Long. A field iOS
// decodes with a default when it is missing or null has that default here (NexusClient.json coerces a null to it); a
// Swift optional is a nullable field; every other field is required, as on iOS.

// Posts

@Serializable
data class NexusPostDetails(
    val id: String,
    val content: String,
    /** Epoch milliseconds. */
    @SerialName("indexed_at") val indexedAt: Long,
    val author: String,
    /** Post kind as a string (`short`, `long`, `image`, `video`, `link`, `file`, `collection`, v1 `note`…). */
    val kind: String,
    val uri: String,
    /** `pubky://` file URIs; null or empty when the post has no attachments. */
    val attachments: List<String>? = null,
    /** The `pubky://` URL of the lock server gating this post, when it is a lock post. */
    val lock: String? = null,
    /** Nexus's tombstone flag (see [isTombstone]). Absent from older answers. */
    val deleted: Boolean? = null,
) {
    /** `author:postId`, the composite id the web app uses everywhere. */
    val compositeId: String get() = "$author:$id"

    /**
     * A deleted post Nexus keeps because something still points at it (replies, reposts or tags): flagged
     * `deleted: true` with empty content, or, in older data, content exactly [TOMBSTONE_CONTENT]. Either counts
     * (iOS `NexusPostDetails.isTombstone`, web `isPostDeleted`).
     */
    val isTombstone: Boolean get() = deleted == true || content == TOMBSTONE_CONTENT

    companion object {
        /** iOS `PostTombstone.content`. */
        const val TOMBSTONE_CONTENT = "[DELETED]"
    }
}

@Serializable
data class NexusPostCounts(
    val tags: Long,
    @SerialName("unique_tags") val uniqueTags: Long,
    val replies: Long,
    val reposts: Long,
    /** How many collections hold the post; null from a Nexus that does not report it. */
    val collections: Long? = null,
)

@Serializable
data class NexusTag(
    val label: String,
    val taggers: List<String>,
    @SerialName("taggers_count") val taggersCount: Long,
    /** Legacy `/v0` field, omitted on `/v1`; [isTaggedBy] covers both. */
    val relationship: Boolean = false,
) {
    override fun toString(): String = "NexusTag(<redacted>)"

    /** Whether [viewer] applied this tag. */
    fun isTaggedBy(viewer: String): Boolean = relationship || viewer in taggers
}

@Serializable
data class NexusPostRelationships(
    /** URI of the post this one replies to. */
    val replied: String? = null,
    /** URI of the post this one reposts. */
    val reposted: String? = null,
    val mentioned: List<String>,
)

@Serializable
data class NexusBookmark(
    val id: String,
    @SerialName("indexed_at") val indexedAt: Long,
)

@Serializable
data class NexusPost(
    val details: NexusPostDetails,
    val counts: NexusPostCounts,
    val tags: List<NexusTag>,
    val relationships: NexusPostRelationships,
    val bookmark: NexusBookmark? = null,
)

// Users

@Serializable
data class NexusUserLink(
    val title: String,
    val url: String,
)

/** `v1/user/{id}/details`. A null or missing `bio` reads as empty, as on the web and iOS. */
@Serializable
data class NexusUserDetails(
    val id: String,
    val name: String,
    val bio: String = "",
    /** A `pubky://` file URI when the user uploaded an avatar; null means none. */
    val image: String? = null,
    val links: List<NexusUserLink>? = null,
    val status: String? = null,
    /** Epoch milliseconds; the avatar URL's cache-busting version. */
    @SerialName("indexed_at") val indexedAt: Long,
)

@Serializable
data class NexusUserCounts(
    val tagged: Long,
    val tags: Long,
    @SerialName("unique_tags") val uniqueTags: Long,
    val posts: Long,
    val replies: Long,
    val collections: Long,
    val following: Long,
    val followers: Long,
    val friends: Long,
    /** Omitted on `/v1` (bookmarks are private there); 0 then. */
    val bookmarks: Long = 0,
)

@Serializable
data class NexusUserRelationship(
    val following: Boolean,
    @SerialName("followed_by") val followedBy: Boolean,
)

@Serializable
data class NexusUser(
    val details: NexusUserDetails,
    val counts: NexusUserCounts,
    val tags: List<NexusTag>,
    val relationship: NexusUserRelationship,
    /** `new`, `networked`, `established`, or null when Nexus has no ranking. */
    @SerialName("social_graph_status") val socialGraphStatus: String? = null,
)

/**
 * What `v1/stream/posts/keys` says about a page of posts. A list paged by time is ordered and cut by the `indexed_at` a post had when it
 * was first indexed. An edit raises the one the post reports and leaves it in its place, which only [lastPostScore] tells: the last
 * post's, null for a page without posts.
 */
@Serializable
data class NexusPostKeys(@SerialName("last_post_score") val lastPostScore: Long? = null)

// Files

/**
 * CDN variants, as paths relative to `{cdn}/files/` ([NexusEndpoints.fileUrl]). Nexus sends them as an object or, on
 * current builds, as a string holding that object's JSON; both are read ([NexusFileUrlsSerializer]). Only images have
 * `feed` and `small`.
 */
@Serializable
data class NexusFileUrls(
    val main: String,
    val feed: String? = null,
    val small: String? = null,
) {
    /** The feed-sized rendition, falling back to the original. */
    val feedOrMain: String get() = feed ?: main
    val smallOrMain: String get() = small ?: main
}

/** Reads [NexusFileUrls] from an object or from a string holding its JSON (iOS `NexusFileDetails.init(from:)`). */
object NexusFileUrlsSerializer : JsonTransformingSerializer<NexusFileUrls>(NexusFileUrls.serializer()) {
    override fun transformDeserialize(element: JsonElement): JsonElement =
        if (element is JsonPrimitive && element.isString) Json.parseToJsonElement(element.content) else element
}

@Serializable
data class NexusFileDetails(
    val id: String,
    val name: String,
    val src: String,
    /** MIME type, e.g. `image/png`. */
    @SerialName("content_type") val contentType: String,
    val size: Long,
    @SerialName("created_at") val createdAt: Long,
    @SerialName("indexed_at") val indexedAt: Long,
    @SerialName("owner_id") val ownerId: String,
    val uri: String,
    @Serializable(with = NexusFileUrlsSerializer::class) val urls: NexusFileUrls,
) {
    val isImage: Boolean get() = contentType.startsWith("image/")

    /** The name can be the picked file's own, which nobody else is told. */
    override fun toString(): String = "NexusFileDetails(<redacted>)"

    companion object {
        /**
         * What a v1 public media URI alone says about the file (iOS `NexusFileDetails.v1Media(uri:)`, web
         * `FileNormalizer.toV1FileDetails`): Nexus keeps no metadata for v1 files, so the row is built from the URI.
         * The type comes from the extension, the name is the filename, size and timestamps are 0, and the variants are
         * relative paths for [NexusEndpoints.fileUrl] (`feed` and `small` for images only). Null for anything but v1
         * public media the data model accepts, which [names] decides.
         */
        fun v1Media(uri: String, names: V1MediaNames): NexusFileDetails? {
            if (!SocialUri.isV1Address(uri)) return null
            val filename = names.filename(uri) ?: return null
            val id = SocialUri.compositeId(uri, SocialUri.Domain.FILES) ?: return null
            val owner = SocialUri.parse(uri)?.authority ?: return null
            val contentType = names.mediaType(filename)
            val path = "$owner/$filename"
            val isImage = contentType.startsWith("image/")
            return NexusFileDetails(
                id = id,
                name = filename,
                src = uri,
                contentType = contentType,
                size = 0,
                createdAt = 0,
                indexedAt = 0,
                ownerId = owner,
                uri = uri,
                urls = NexusFileUrls(
                    main = "$path/main",
                    feed = if (isImage) "$path/feed" else null,
                    small = if (isImage) "$path/small" else null,
                ),
            )
        }
    }
}

/**
 * Which v1 URIs name media the data model accepts, and the type a filename stands for: the shared crate's
 * `v1_media_filename` and `media_type_for_filename` (`rust/pubky-app-specs-ffi/src/social_v1.rs`), which the iPhone app
 * calls directly. The repository takes them as this interface: [CrateV1MediaNames] in the app, a stand-in in the JVM
 * tests, which cannot load the crate.
 */
interface V1MediaNames {
    /** The `{hash}.{ext}` filename of a v1 public media URI, or null for anything else. */
    fun filename(uri: String): String?

    /** The declared type a filename's extension stands for; `application/octet-stream` when unknown. */
    fun mediaType(filename: String): String
}

// Request bodies

@Serializable
data class NexusPostsByIdsBody(
    @SerialName("post_ids") val postIds: List<String>,
    @SerialName("viewer_id") val viewerId: String?,
    @SerialName("include_attachment_metadata") val includeAttachmentMetadata: Boolean,
) {
    override fun toString(): String = "NexusPostsByIdsBody(<redacted>)"
}

@Serializable
data class NexusUsersByIdsBody(
    @SerialName("user_ids") val userIds: List<String>,
    @SerialName("viewer_id") val viewerId: String?,
    val depth: Int,
) {
    override fun toString(): String = "NexusUsersByIdsBody(<redacted>)"
}

@Serializable
data class NexusFilesByIdsBody(
    val uris: List<String>,
) {
    override fun toString(): String = "NexusFilesByIdsBody(<redacted>)"
}

/** Serializers the repository passes to [NexusClient], named once. */
internal object NexusSerializers {
    val post: KSerializer<NexusPost> = NexusPost.serializer()
    val user: KSerializer<NexusUser> = NexusUser.serializer()
    val userDetails: KSerializer<NexusUserDetails> = NexusUserDetails.serializer()
    val tag: KSerializer<NexusTag> = NexusTag.serializer()
    val file: KSerializer<NexusFileDetails> = NexusFileDetails.serializer()
}
