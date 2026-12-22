package app.pubky.pictures

import app.pubky.nexus.NexusConfiguration
import app.pubky.nexus.NexusEndpoints
import app.pubky.nexus.NexusFileDetails
import app.pubky.nexus.NexusUserDetails
import app.pubky.posttext.WebUrl
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Where the pictures of people and posts are, and which addresses a picture may come from at all. */
class PictureUrls(configuration: NexusConfiguration) {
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

    /** Only `https`, only the configured CDN's host and port, and no user name or password in the address. */
    fun allows(url: String): Boolean {
        val asked = url.toHttpUrlOrNull() ?: return false
        return cdn != null && asked.isHttps && asked.host == cdn.host && asked.port == cdn.port &&
            asked.encodedUsername.isEmpty() && asked.encodedPassword.isEmpty()
    }
}
