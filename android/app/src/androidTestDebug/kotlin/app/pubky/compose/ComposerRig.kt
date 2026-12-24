package app.pubky.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.AppContainer
import app.pubky.attachments.AttachmentScratch
import app.pubky.attachments.AttachmentTools
import app.pubky.debug.SyntheticNexus
import app.pubky.debug.syntheticHomeFeed
import app.pubky.moderation.LocalProtections
import app.pubky.nexus.SocialUri.PostRef
import app.pubky.nexus.TimelinePost
import app.pubky.pictures.LocalPictures
import app.pubky.rustadapter.PostVersion
import app.pubky.rustadapter.RustMediaFiles
import app.pubky.session.SessionHolder
import app.pubky.session.SessionLogin
import app.pubky.ui.theme.PubkyTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.io.File
import java.util.UUID

/** One composer over the synthetic Nexus, whose posts go no further than [writes]. */
internal class ComposerRig(opened: ComposerRig.() -> ComposeContext = { ComposeContext.Post }) {
    val target = checkNotNull(InstrumentationRegistry.getInstrumentation().targetContext)
    private val cacheRoot = File(target.cacheDir, "composer-${UUID.randomUUID()}")
    val nexus = SyntheticNexus(latencyMillis = 0, withProtected = true, withLinks = true)
    private val container = AppContainer(syntheticHomeFeed(cacheRoot, nexus))
    private val feed = checkNotNull(container.feed(target))
    private val scope = MainScope()
    val writes = RecordedWrites()
    val model = ComposerModel(opened(), writes, feed.reader, feed.ownPosts, scope, tools = AttachmentTools.of(SessionHolder(), writes.login, writes, RustMediaFiles, AttachmentScratch(File(cacheRoot, "attachments"))))

    val text: String get() = model.textField.text.toString()

    fun post(compositeId: String): TimelinePost = runBlocking {
        val (author, id) = compositeId.split(':')
        feed.reader.read { repository, epoch -> repository.fetchPost(author, id, feed.reader.viewer, epoch) }
    }

    @Composable
    fun Around(content: @Composable () -> Unit) = PubkyTheme {
        CompositionLocalProvider(LocalPictures provides feed.pictures, LocalProtections provides feed.protections, content = content)
    }

    fun close() {
        scope.cancel()
        cacheRoot.deleteRecursively()
    }
}

/** Keeps the posts it was given to publish; the first [failures] of them fail, and each waits for [gate] when there is one. */
internal class RecordedWrites : PostWrites {
    override val limits = ComposeLimits(postLength = 2_000, tags = 5)
    val published = mutableListOf<PreparedPost>()
    var failures = 0
    var gate: CompletableDeferred<Unit>? = null
    val login = SessionLogin(SyntheticNexus.VIEWER.id, epoch = 0)
    private var made = 0

    override fun storedLabel(label: String): String? = ComposeRules.trimmed(label).lowercase().takeIf { it.isNotEmpty() && ' ' !in it }

    override fun prepare(
        content: String,
        parent: PostRef?,
        original: PostRef?,
        explicitTags: List<String>,
        attachments: List<PostAttachment>,
    ): PreparedPost {
        val id = "MADE${++made}"
        val url = "pubky://${SyntheticNexus.VIEWER.id}/pub/pubky.app/posts/$id"
        return PreparedPost(
            login = login,
            version = PostVersion(id, id, url, "$url/$id.json", "{}"),
            content = ComposeRules.trimmed(content),
            kind = PostKind.NOTE,
            parentUrl = null,
            repostedUrl = null,
            attachments = attachments.map { it.url },
            tagLabels = explicitTags,
        )
    }

    override suspend fun prepareEdit(post: PostRef, content: String): PreparedPost = prepare(content)

    override suspend fun articleBlocker(body: String, keptSlots: Int): ArticleRules.Blocker? = null

    override suspend fun prepareArticle(title: String, body: String, cover: PostAttachment?, explicitTags: List<String>): PreparedPost =
        prepare(body, explicitTags = explicitTags).copy(kind = PostKind.ARTICLE)

    override suspend fun prepareArticleEdit(post: PostRef, title: String, body: String): PreparedPost = prepareArticle(title, body)

    override suspend fun publish(post: PreparedPost) {
        published += post
        gate?.await()
        if (published.size <= failures) throw WriteException.TryAgain(500)
    }

    override suspend fun writeTags(post: PreparedPost) = TagOutcome(post.tagLabels, emptyList())

    override suspend fun delete(id: String) = throw AssertionError("a composer deletes nothing")
}
