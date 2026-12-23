package app.pubky.compose

import app.pubky.attachments.PreparedAttachment
import app.pubky.attachments.UploadedAttachment
import app.pubky.home.PostCovers
import app.pubky.nexus.NexusPost
import app.pubky.nexus.TimelinePost
import app.pubky.posttext.ArticleContent
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** iOS `LocalPostsModelTests` for the files of a published post. */
@OptIn(ExperimentalCoroutinesApi::class)
class LocalFilesTest {
    @get:Rule
    val disk = TemporaryFolder()

    private fun onRig(body: suspend (OwnPostsRig) -> Unit) = runTest {
        body(OwnPostsRig(disk.root.resolve("nexus"), StandardTestDispatcher(testScheduler)))
    }

    private fun OwnPostsRig.upload(hash: String, name: String = "$hash.name") =
        UploadedAttachment(login, PreparedAttachment(disk.newFile(), name, "image/png", 7), "pubky://$VIEWER/pub/social/v1/files/$hash.png", wasAbsent = true)

    private suspend fun OwnPostsRig.publish(id: String, vararg uploads: UploadedAttachment) =
        published.record(prepared(id).copy(attachments = uploads.map { it.url }), emptyList(), null, uploads = uploads.toList())

    /** The post [id] as Nexus lists it, before it knows the files. */
    private fun listed(id: String, vararg uploads: UploadedAttachment): TimelinePost = nexusPost(id).let { listed ->
        val post: NexusPost = listed.post
        listed.copy(post = post.copy(details = post.details.copy(attachments = uploads.map { it.url })))
    }

    @Test
    fun aFileIsDescribedAsItWasPublishedWithTheAddressesOfTheCdn() = onRig { rig ->
        val upload = rig.upload("HASH", "my cat.png")
        rig.publish("A", upload)
        val file = rig.published.post("$VIEWER:A")!!.attachments.single()
        assertEquals(listOf("my cat.png", "image/png", upload.url), listOf(file.name, file.contentType, file.uri))
        assertEquals(7, file.size)
        assertEquals(listOf("main", "feed", "small").map { "$VIEWER/HASH.png/$it" }, listOf(file.urls.main, file.urls.feed, file.urls.small))
        assertEquals("$VIEWER:HASH", file.id)
    }

    @Test
    fun whatAFileIsDescribedWithIsNotPrinted() = onRig { rig ->
        rig.publish("A", rig.upload("HASH", "my cat.png"))
        assertEquals("[NexusFileDetails(<redacted>)]", rig.published.post("$VIEWER:A")!!.attachments.toString())
    }

    @Test
    fun theyAreShownInPlaceOfNexussWhereverThePostIsUntilTheirTimeIsUp() = onRig { rig ->
        val uploads = arrayOf(rig.upload("ONE"), rig.upload("TWO"))
        rig.publish("A", *uploads)
        val listed = listed("A", *uploads)
        rig.posts.reconcile(listOf(listed))
        assertNull("the post itself is Nexus's now", rig.published.post(listed.id))
        val names = listOf("ONE.name", "TWO.name")
        assertEquals(names, rig.posts.shown(listed).attachments.map { it.name })
        assertEquals("inside another", names, rig.posts.shown(listed.embedded()).attachments.map { it.name })
        assertEquals("reposted", names, rig.posts.shown(nexusPost("Q", FRIEND, original = listed)).original?.attachments?.map { it.name })

        rig.time += 15 * MINUTE
        assertSame("Nexus's own again", listed, rig.posts.shown(listed))
        assertNull(rig.posts.localFile(uploads[0].url))
        rig.posts.reconcile(emptyList())
        assertFalse(uploads.any { it.attachment.file.exists() })
    }

    @Test
    fun aCoverIsKeptByItsAddressAndIsNoFileOfTheArticle() = onRig { rig ->
        val cover = rig.upload("COVER")
        val content = """{"title":"T","body":"B","cover_image":"${cover.url}"}"""
        rig.published.record(rig.prepared("A", content, kind = PostKind.ARTICLE), emptyList(), null, uploads = listOf(cover))
        val post = rig.published.post("$VIEWER:A")!!
        assertEquals("article" to content, post.details.kind to post.details.content)
        assertEquals("as Nexus will list it", emptyList<Any>(), post.attachments)
        val article = checkNotNull(ArticleContent.parse(content))
        assertEquals(cover.attachment.file, rig.posts.localFile(checkNotNull(PostCovers.coverAddress(article, post.details))))

        val edit = content.replace("\"T\"", "\"New\"")
        rig.edited.record(rig.prepared("A", edit, kind = PostKind.ARTICLE), post)
        assertEquals(edit, rig.posts.shown(post).details.content)
        rig.time += 15 * MINUTE
        assertNull(rig.posts.localFile(cover.url))
    }

    @Test
    fun anotherCopyOfTheSameFileTakesItsPlace() = onRig { rig ->
        val (first, second) = List(2) { rig.upload("SAME") }
        rig.publish("A", first)
        rig.publish("B", second)
        assertEquals(second.attachment.file, rig.posts.localFile(first.url))
        assertFalse(first.attachment.file.exists())
        assertTrue(second.attachment.file.exists())
    }

    @Test
    fun theyGoWithTheLogin() = onRig { rig ->
        val upload = rig.upload("ONE")
        rig.publish("A", upload)
        rig.reader.close()
        assertNull(rig.posts.localFile(upload.url))
        rig.posts.deleteFiles()
        assertFalse(upload.attachment.file.exists())
    }
}
