package app.pubky.compose

import app.pubky.home.FakeNexus
import app.pubky.nexus.CrateRulesV1MediaNames
import app.pubky.nexus.EmbeddedPost
import app.pubky.nexus.Fixtures
import app.pubky.nexus.NexusCache
import app.pubky.nexus.NexusClient
import app.pubky.nexus.NexusConfiguration
import app.pubky.nexus.NexusEndpoints
import app.pubky.nexus.NexusPost
import app.pubky.nexus.NexusReader
import app.pubky.nexus.NexusRepository
import app.pubky.nexus.NexusTag
import app.pubky.nexus.NexusTransport
import app.pubky.nexus.NexusUser
import app.pubky.nexus.SocialUri
import app.pubky.nexus.TimelinePost
import app.pubky.rustadapter.PostVersion
import app.pubky.session.SessionLogin
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.serialization.builtins.serializer
import java.io.File

internal const val VIEWER = Fixtures.VIEWER
internal const val FRIEND = Fixtures.AUTHOR_A
internal const val MINUTE = 60_000L

/** One login's [OwnPosts] over the real cache in [directory], with the test's clock. */
internal class OwnPostsRig(directory: File, io: CoroutineDispatcher, transport: NexusTransport = FakeNexus()) {
    var time = 1_800_000_000_000L
    val cache = NexusCache(directory, now = { time }, ioDispatcher = io)
    val repository = NexusRepository(
        NexusClient(transport, io),
        NexusEndpoints(NexusConfiguration.PRODUCTION),
        CrateRulesV1MediaNames,
        cache,
    )
    val reader = NexusReader(VIEWER, repository)
    val login = SessionLogin(VIEWER, epoch = 1)
    val posts = OwnPosts(reader, login) { time }
    val published get() = posts.published
    val edited get() = posts.edited
    val deleted get() = posts.deleted

    fun prepared(
        id: String,
        content: String = "post $id",
        parent: String? = null,
        reposted: String? = null,
        kind: PostKind = PostKind.NOTE,
        tags: List<String> = emptyList(),
        login: SessionLogin = this.login,
    ): PreparedPost {
        val url = uri("${login.owner}:$id")
        return PreparedPost(login, PostVersion(id, id, url, "$url/$id.json", "{}"), content, kind, parent?.let(::uri), reposted?.let(::uri), emptyList(), tags)
    }

    /** What is cached under [keys] now, each filled first. */
    suspend fun fill(keys: Collection<String>) = reader.read { _, epoch ->
        for (key in keys) cache.write(key, String.serializer(), key, epoch)
    }

    suspend fun left(keys: Collection<String>): Set<String> = keys.filterTo(mutableSetOf()) { cache.read(it, String.serializer()) != null }

    /** The viewer's profile is cached, with these counts. */
    suspend fun cacheProfile(posts: Long, replies: Long) {
        val user = NexusClient.json.decodeFromString(NexusUser.serializer(), Fixtures.userJson(VIEWER, "Viewer"))
        val counted = user.copy(counts = user.counts.copy(posts = posts, replies = replies))
        reader.read { _, epoch -> cache.write(NexusRepository.Key.userView(VIEWER, VIEWER), NexusUser.serializer(), counted, epoch) }
    }
}

/** The address of the post `author:id`. */
internal fun uri(compositeId: String): String = compositeId.split(':').let { (author, id) -> "pubky://$author/pub/social/v1/posts/$id" }

/** A post as Nexus gives it. */
internal fun nexusPost(
    id: String,
    author: String = VIEWER,
    content: String = "post $id",
    indexedAt: Long = 1_799_999_000_000,
    replies: Long = 0,
    reposts: Long = 0,
    tags: List<NexusTag> = emptyList(),
    parent: String? = null,
    original: TimelinePost? = null,
    kind: String = "short",
    isDeleted: Boolean? = null,
): TimelinePost {
    val json = Fixtures.postJson(author, id, indexedAt, content, reposted = original?.let { uri(it.id) }, replied = parent?.let(::uri))
    val post = NexusClient.json.decodeFromString(NexusPost.serializer(), json)
    return TimelinePost(
        post.copy(
            details = post.details.copy(kind = kind, deleted = isDeleted),
            counts = post.counts.copy(replies = replies, reposts = reposts, tags = tags.size.toLong()),
            tags = tags,
        ),
        attachments = emptyList(),
        original = original?.embedded(),
    )
}

internal fun TimelinePost.embedded() = EmbeddedPost(post, author, attachments)

internal fun List<TimelinePost>.ids(): List<String> = map { checkNotNull(SocialUri.post(it.details.uri)).id }
