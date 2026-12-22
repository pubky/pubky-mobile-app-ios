package app.pubky.pictures

import app.pubky.nexus.CrateV1MediaNames
import app.pubky.nexus.NexusConfiguration
import app.pubky.nexus.NexusEndpoints
import app.pubky.nexus.NexusFileDetails
import app.pubky.nexus.NexusUserDetails
import app.pubky.nexus.SocialUri
import app.pubky.nexus.V1MediaNames
import app.pubky.posttext.WebUrl
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Where the pictures of people and posts are, and which addresses a picture may come from at all. */
class PictureUrls(configuration: NexusConfiguration, private val names: V1MediaNames = CrateV1MediaNames) {
    private val endpoints = NexusEndpoints(configuration)
    private val cdn: HttpUrl? = configuration.cdnUrl.toHttpUrlOrNull()

    /** iOS `AvatarView`: the CDN's avatar, only for someone whose profile has a picture. */
    fun avatar(user: NexusUserDetails?): String? =
        if (user?.image == null) null else endpoints.avatarUrl(user.id, user.indexedAt)

    /** A picture attachment as a post draws it: the `feed` variant, else `main`. */
    fun attachment(file: NexusFileDetails): String = endpoints.fileUrl(file.urls.feedOrMain)

    /** A file as it was uploaded, which the full-screen viewer shows: the `main` variant. */
    fun full(file: NexusFileDetails): String = endpoints.fileUrl(file.urls.main)

    /** Where a file opens in the browser: [full], and only where a picture could come from too; else null. */
    fun download(file: NexusFileDetails): WebUrl? = full(file).takeIf(::allows)?.let(WebUrl::parse)

    /** What the address [uri] alone says about a v1 file; null for any other address. */
    fun v1File(uri: String): NexusFileDetails? = NexusFileDetails.v1Media(uri, names)

    /** The `feed` variant of a file of the 0.x layout, `pubky://{owner}/pub/pubky.app/files/{id}`; null for any other address. */
    fun legacyFile(uri: String): String? {
        val parts = SocialUri.parse(uri) ?: return null
        val id = parts.path.removePrefix("/pub/pubky.app/files/")
        return if (id == parts.path || id.isEmpty() || '/' in id || '.' in id) null else endpoints.fileUrl("${parts.authority}/$id/feed")
    }

    /** Only `https`, only the configured CDN's host and port, and no user name or password in the address. */
    fun allows(url: String): Boolean {
        val asked = url.toHttpUrlOrNull() ?: return false
        return cdn != null && asked.isHttps && asked.host == cdn.host && asked.port == cdn.port &&
            asked.encodedUsername.isEmpty() && asked.encodedPassword.isEmpty()
    }
}
