package app.pubky.rustadapter

import app.pubky.rustadapter.ffi.SpecsException
import app.pubky.rustadapter.ffi.SpecsUserLink
import app.pubky.rustadapter.ffi.V1Attachment
import app.pubky.rustadapter.ffi.V1CollectionItem
import app.pubky.rustadapter.ffi.V1FeedConfig
import app.pubky.rustadapter.ffi.V1PostObject
import app.pubky.rustadapter.ffi.createTag
import app.pubky.rustadapter.ffi.postUri
import app.pubky.rustadapter.ffi.userUri
import app.pubky.rustadapter.ffi.v1BookmarkFilename
import app.pubky.rustadapter.ffi.v1BookmarkTarget
import app.pubky.rustadapter.ffi.v1CreateArticle
import app.pubky.rustadapter.ffi.v1CreateBookmark
import app.pubky.rustadapter.ffi.v1CreateCollection
import app.pubky.rustadapter.ffi.v1CreateFeed
import app.pubky.rustadapter.ffi.v1CreateFollow
import app.pubky.rustadapter.ffi.v1CreateMute
import app.pubky.rustadapter.ffi.v1CreatePost
import app.pubky.rustadapter.ffi.v1CreateTag
import app.pubky.rustadapter.ffi.v1CreateUser
import app.pubky.rustadapter.ffi.v1DeletionPaths
import app.pubky.rustadapter.ffi.v1EditArticle
import app.pubky.rustadapter.ffi.v1EditCollection
import app.pubky.rustadapter.ffi.v1EditPost
import app.pubky.rustadapter.ffi.v1ParseUri
import app.pubky.rustadapter.ffi.v1PlanPostDelete
import app.pubky.rustadapter.ffi.v1PostUri
import app.pubky.rustadapter.ffi.v1UserUri
import app.pubky.rustadapter.ffi.v1ValidateTagLabel
import app.pubky.rustadapter.ffi.v1ValidationLimitsJson
import java.nio.charset.CharacterCodingException

/** The crate refused to build an object from what it was given. Without the crate's text, which can quote a post. */
class InvalidObjectException : Exception()

/** One version of a post, ready to store: [json] goes to [versionUrl], and to nowhere else. */
data class PostVersion(
    val id: String,
    /** The version: [id] itself for a new post, a later timestamp for an edit. */
    val editId: String,
    /** The post whatever its version, `pubky://{author}/pub/social/v1/posts/{id}`: what tags, replies and reposts name. */
    val url: String,
    /** `pubky://{author}/pub/social/v1/posts/{id}/{editId}.json`. */
    val versionUrl: String,
    val json: String,
) {
    override fun toString(): String = "PostVersion(<redacted>)"
}

/** A file a post has: its address, and the name it is shown under. */
data class PostFile(val url: String, val name: String) {
    override fun toString(): String = "PostFile(<redacted>)"
}

/** A collection as its post says it. [description] and [cover] are null for none; [layout] is the specs' name of it. */
data class CollectionValue(
    val name: String,
    val description: String?,
    val items: List<Item>,
    val cover: String?,
    val layout: String,
) {
    /** A post that is in it, and what its curator noted of it. */
    data class Item(val uri: String, val note: String? = null) {
        override fun toString(): String = "Item(<redacted>)"
    }

    override fun toString(): String = "CollectionValue(<redacted>)"
}

/**
 * A tag, ready to store: [json], which holds the time it was made, goes to [url]. Its target and label alone decide that, so a
 * tag written twice is one file.
 */
data class TagObject(val url: String, val json: String) {
    override fun toString(): String = "TagObject(<redacted>)"
}

/** A follow, ready to store: [json], which holds the time it was made, goes to [url], which only the followed pubky decides. */
data class FollowObject(val url: String, val json: String) {
    override fun toString(): String = "FollowObject(<redacted>)"
}

/** A mute, ready to store: [json], which holds the time it was made, goes to [url], a private file only the muted pubky decides. */
data class MuteObject(val url: String, val json: String) {
    override fun toString(): String = "MuteObject(<redacted>)"
}

/** A bookmark, ready to store: [json], which holds the time it was made, goes to [url], a private file only the saved post decides. */
data class BookmarkObject(val url: String, val json: String) {
    override fun toString(): String = "BookmarkObject(<redacted>)"
}

/** What a saved feed lists, in the specs' own values. A list of tags is null for none, never empty. */
data class FeedConfigValue(
    val tags: List<String>?,
    val domainTags: List<String>?,
    val reach: String,
    val layout: String,
    val sort: String,
    val content: String?,
) {
    override fun toString(): String = "FeedConfigValue(<redacted>)"
}

/** A saved feed, ready to store: [json], which holds the time it was made, goes to [url], a private file. Its config alone decides [id]. */
data class FeedObject(val id: String, val url: String, val json: String) {
    override fun toString(): String = "FeedObject(<redacted>)"
}

/** A link of a profile, as `profile.json` holds it. */
data class ProfileLinkValue(val title: String, val url: String) {
    override fun toString(): String = "ProfileLinkValue(<redacted>)"
}

/** What the app knows of a `profile.json`; null for what it does not have. */
data class ProfileValue(
    val name: String,
    val bio: String?,
    val image: String?,
    val links: List<ProfileLinkValue>?,
    val status: String?,
) {
    override fun toString(): String = "ProfileValue(<redacted>)"
}

/** A profile, ready to store: [json] replaces the whole file at [url]. */
data class ProfileObject(val url: String, val json: String) {
    override fun toString(): String = "ProfileObject(<redacted>)"
}

/**
 * The social v1 objects the app writes, as `pubky-social-specs` builds and checks them (`src/social_v1.rs` in the crate):
 * their ids, paths and JSON are the crate's alone. Pure: no network, no session, and no initialisation needed. An interface
 * so that tests can stand in for the crate; the app's is [RustSocialObjects].
 */
interface SocialObjects {
    /** The crate's limits, as its JSON object of names and values. */
    fun validationLimitsJson(): String

    /** `pubky://{author}/pub/social/v1/posts/{id}`. */
    fun postUrl(author: String, id: String): String

    /** `pubky://{pubky}/pub/social/v1/profile.json`. */
    fun profileUrl(pubky: String): String

    /** Where a post's private versions would be, `pubky://{author}/priv/social/v1/posts/{id}`. */
    fun privatePostUrl(author: String, id: String): String

    /**
     * A new post, its text trimmed. Every call makes another id, so a post that has to be sent again is kept, not made again.
     * [kind] is the v1 name (`note`, `link`, …); [parent] and [embed] are [postUrl]s; [files] keep their order. Throws
     * [InvalidObjectException].
     */
    fun createPost(
        author: String,
        content: String,
        kind: String,
        parent: String?,
        embed: String?,
        files: List<PostFile> = emptyList(),
    ): PostVersion

    /**
     * The next version of a post: [storedJson], which is its version [headEditId], with another text. Everything else in it is
     * kept, what the crate does not know included. Throws [InvalidObjectException].
     */
    fun editPost(author: String, id: String, headEditId: String, storedJson: String, content: String): PostVersion

    /** A new article: its title trimmed, its [body] as it is, and the address of its [cover]. As [createPost], every call makes another. */
    fun createArticle(author: String, title: String, body: String, cover: String?): PostVersion

    /**
     * The next version of an article, as [editPost]'s of a post, with another title and body, **and with [cover] for its cover**: null
     * takes away the one it had. What the crate does not know is kept, in the post and in its envelope.
     */
    fun editArticle(
        author: String,
        id: String,
        headEditId: String,
        storedJson: String,
        title: String,
        body: String,
        cover: String?,
    ): PostVersion

    /** A new collection. As [createPost], every call makes another. */
    fun createCollection(author: String, collection: CollectionValue): PostVersion

    /**
     * The next version of a collection, as [editPost]'s of a post, holding what [collection] says. What the crate does not know is kept: in
     * the post, in its envelope, and in each item whose address stays as it is.
     */
    fun editCollection(author: String, id: String, headEditId: String, storedJson: String, collection: CollectionValue): PostVersion

    /** [label] on the post or profile at [target]. Throws [InvalidObjectException]. */
    fun createTag(author: String, target: String, label: String): TagObject

    /**
     * What to delete, one after the other, for [author]'s tag [label] to be gone from the post [postId] of [tagged], or without one
     * from their profile: the 0.x files, named after the target's address of either layout, then the v1 one, whether or not there are
     * any. Throws [InvalidObjectException].
     */
    fun tagDeletion(author: String, tagged: String, postId: String?, label: String): List<String>

    /** [label] as it is stored, trimmed and in ASCII lowercase; null when it is no valid label. */
    fun tagLabel(label: String): String?

    /** [author] follows [followee]. Throws [InvalidObjectException] when either is no pubky. */
    fun createFollow(author: String, followee: String): FollowObject

    /**
     * What to delete, one after the other, for [author] to follow [followee] no longer: the 0.x file, whether or not there is
     * one, then the v1 one. Throws [InvalidObjectException] when [followee] is no pubky.
     */
    fun followDeletion(author: String, followee: String): List<String>

    /** [author] mutes [mutee]. Throws [InvalidObjectException] when either is no pubky. */
    fun createMute(author: String, mutee: String): MuteObject

    /** As [followDeletion], for [author] to mute [mutee] no longer. */
    fun muteDeletion(author: String, mutee: String): List<String>

    /** [author] saves the post at [target], a [postUrl]. Throws [InvalidObjectException] when that is no public address. */
    fun createBookmark(author: String, target: String): BookmarkObject

    /** What to delete, one after the other, for [author] to have [target] saved no longer. Throws as [createBookmark]. */
    fun bookmarkDeletion(author: String, target: String): List<String>

    /**
     * The address that the bookmark file [filename], without its `.json`, saves; null when it saves none. Most names hold the address
     * themselves and need no [json]; one that starts with `~` is a hash, and only its [json] says.
     */
    fun bookmarkTarget(filename: String, json: String? = null): String?

    /** [author]'s first `profile.json`, trimmed as [editProfile] does it. The same [profile] makes the same JSON. Throws [InvalidObjectException]. */
    fun createProfile(author: String, profile: ProfileValue): ProfileObject

    /**
     * [author]'s saved feed. The crate trims the [name] and sorts the tags. Throws [InvalidObjectException], also for a
     * value of [config] that the specs do not know.
     */
    fun createFeed(author: String, name: String, icon: String, config: FeedConfigValue): FeedObject

    /**
     * What to delete, one after the other, for [author]'s saved feed [id] to be gone: a published copy, whether or not there is one, then
     * the private file. Throws [InvalidObjectException] when [id] is none of a feed.
     */
    fun feedDeletion(author: String, id: String): List<String>

    /**
     * [author]'s `profile.json` with [profile] in it. What [storedJson], the file it replaces, holds besides is kept: every member of
     * the profile itself that the crate does not know, but not those of a single link. The crate trims the name, bio, status and link titles.
     * Throws [InvalidObjectException].
     */
    fun editProfile(author: String, storedJson: String, profile: ProfileValue): ProfileObject

    /** Which version of the post [id] the file at [url] is; null when it is none. */
    fun editId(url: String, id: String): String?

    /**
     * What to delete, one after the other, for a post to be gone: its 0.x file, whether or not there is one, then its versions
     * from the oldest, a public copy before the private one. [publicUrls] and [privateUrls] are the listings of its two
     * directories. Throws [InvalidObjectException], also when they hold anything that is no version of the post.
     */
    fun postDeletion(author: String, id: String, publicUrls: List<String>, privateUrls: List<String>): List<String>
}

object RustSocialObjects : SocialObjects {
    override fun validationLimitsJson(): String = v1ValidationLimitsJson()

    override fun postUrl(author: String, id: String): String = built { v1PostUri(author, id) }

    override fun profileUrl(pubky: String): String = built { v1UserUri(pubky) }

    /** The crate names the public one only; that it takes this one for a version's directory is the contract tests' to show. */
    override fun privatePostUrl(author: String, id: String): String =
        postUrl(author, id).replaceFirst("pubky://$author/pub/", "pubky://$author/priv/")

    override fun createPost(
        author: String,
        content: String,
        kind: String,
        parent: String?,
        embed: String?,
        files: List<PostFile>,
    ): PostVersion = built {
        val attachments = files.map { V1Attachment(uri = it.url, alt = null, name = it.name) }
        v1CreatePost(author, content, kind, parent, embed, attachments, lock = null).toVersion()
    }

    override fun editPost(author: String, id: String, headEditId: String, storedJson: String, content: String): PostVersion =
        built { v1EditPost(author, id, headEditId, storedJson, content).toVersion() }

    override fun createArticle(author: String, title: String, body: String, cover: String?): PostVersion =
        built { v1CreateArticle(author, title, body, cover, attachments = emptyList(), lock = null).toVersion() }

    override fun editArticle(
        author: String,
        id: String,
        headEditId: String,
        storedJson: String,
        title: String,
        body: String,
        cover: String?,
    ): PostVersion = built { v1EditArticle(author, id, headEditId, storedJson, title, body, cover).toVersion() }

    override fun createCollection(author: String, collection: CollectionValue): PostVersion = built {
        with(collection) { v1CreateCollection(author, name, description, items.toCrate(), cover, layout) }.toVersion()
    }

    override fun editCollection(author: String, id: String, headEditId: String, storedJson: String, collection: CollectionValue): PostVersion = built {
        with(collection) { v1EditCollection(author, id, headEditId, storedJson, name, description, items.toCrate(), cover, layout) }.toVersion()
    }

    private fun List<CollectionValue.Item>.toCrate() = map { V1CollectionItem(it.uri, it.note) }

    override fun createTag(author: String, target: String, label: String): TagObject =
        built { v1CreateTag(author, target, label).let { TagObject(it.url, it.json) } }

    override fun tagDeletion(author: String, tagged: String, postId: String?, label: String): List<String> {
        val current = if (postId == null) profileUrl(tagged) else postUrl(tagged, postId)
        val old = orNull { if (postId == null) userUri(tagged) else postUri(tagged, postId) }
        // What 0.x would not have built it never stored.
        val legacy = listOfNotNull(old, current).mapNotNull { target -> orNull { createTag(author, uri = target, label = label).url } }
        return legacy.distinct() + createTag(author, target = current, label = label).url
    }

    override fun tagLabel(label: String): String? = orNull { v1ValidateTagLabel(label) }

    override fun createFollow(author: String, followee: String): FollowObject =
        built { v1CreateFollow(author, followee).let { FollowObject(it.url, it.json) } }

    override fun followDeletion(author: String, followee: String): List<String> =
        built { v1DeletionPaths("follow", followee, listings = emptyList()) }.map { "pubky://$author$it" }

    override fun createMute(author: String, mutee: String): MuteObject =
        built { v1CreateMute(author, mutee).let { MuteObject(it.url, it.json) } }

    override fun muteDeletion(author: String, mutee: String): List<String> =
        built { v1DeletionPaths("mute", mutee, listings = emptyList()) }.map { "pubky://$author$it" }

    override fun createBookmark(author: String, target: String): BookmarkObject =
        built { v1CreateBookmark(author, target).let { BookmarkObject(it.url, it.json) } }

    override fun bookmarkDeletion(author: String, target: String): List<String> =
        built { v1DeletionPaths("bookmark", v1BookmarkFilename(target), listings = emptyList()) }.map { "pubky://$author$it" }

    override fun bookmarkTarget(filename: String, json: String?): String? = orNull { v1BookmarkTarget(filename, json ?: NAMED_BOOKMARK) }

    override fun createFeed(author: String, name: String, icon: String, config: FeedConfigValue): FeedObject = built {
        val filters = V1FeedConfig(config.tags, config.domainTags, config.reach, config.layout, config.sort, config.content)
        v1CreateFeed(author, name, icon, filters).let { FeedObject(it.id, it.url, it.json) }
    }

    override fun feedDeletion(author: String, id: String): List<String> =
        built { v1DeletionPaths("feed", id, listings = emptyList()) }.map { "pubky://$author$it" }

    override fun createProfile(author: String, profile: ProfileValue): ProfileObject = profileObject(author, storedJson = null, profile)

    override fun editProfile(author: String, storedJson: String, profile: ProfileValue): ProfileObject = profileObject(author, storedJson, profile)

    private fun profileObject(author: String, storedJson: String?, profile: ProfileValue): ProfileObject = built {
        val links = profile.links?.map { SpecsUserLink(it.title, it.url) }
        v1CreateUser(author, profile.name, profile.bio, profile.image, links, profile.status, storedJson).let { ProfileObject(it.url, it.json) }
    }

    override fun editId(url: String, id: String): String? = orNull { v1ParseUri(url) }
        ?.takeIf { it.resource == "posts" && it.resourceId == id }
        ?.editId?.takeIf { it.isNotEmpty() }

    override fun postDeletion(author: String, id: String, publicUrls: List<String>, privateUrls: List<String>): List<String> {
        val owner = "pubky://$author"
        fun paths(urls: List<String>) = urls.map { url ->
            url.removePrefix(owner).also { if (!it.startsWith('/')) throw InvalidObjectException() }
        }
        val plan = built {
            v1PlanPostDelete(
                owner = author,
                postId = id,
                legacyPaths = listOf("/pub/pubky.app/posts/$id"),
                v1PublicPaths = paths(publicUrls),
                v1PrivatePaths = paths(privateUrls),
                versionJsons = emptyList(),
            )
        }
        return plan.deletes.map { owner + it }
    }

    /** The least the crate takes for a bookmark's content. The time is not looked at. */
    private const val NAMED_BOOKMARK = """{"created_at":0}"""

    private fun V1PostObject.toVersion() = PostVersion(id, editId, url, versionUrl, json)

    private inline fun <T> built(build: () -> T): T = orNull(build) ?: throw InvalidObjectException()

    /** Null when the crate refuses, or for text that is not valid Unicode, which never reaches it. */
    private inline fun <T> orNull(call: () -> T): T? = try {
        call()
    } catch (_: SpecsException) {
        null
    } catch (_: CharacterCodingException) {
        null
    }
}
