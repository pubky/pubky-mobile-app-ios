package app.pubky.notifications

import app.pubky.R
import app.pubky.posttext.PostLink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** What each type says and where it leads, as iOS's `NotificationPresentation`, in the words of `strings_notifications.xml`. */
class NotificationPresentationTest {
    private val actor = PostLink.Profile(ACTOR)
    private val own = PostLink.Profile(VIEWER)
    private val post = "pubky://$VIEWER/pub/pubky.app/posts/POST"
    private val other = "pubky://$ACTOR/pub/social/v1/posts/OTHER"

    @Test
    fun everyTypeSaysWhatIosSaysAndLeadsWhereIosLeads() {
        val toPost = PostLink.Post(VIEWER, "POST")
        val toOther = PostLink.Post(ACTOR, "OTHER")
        expect("Ada followed you", actor, NexusNotification.Body("follow", followedBy = ACTOR))
        expect("Ada unfollowed you", actor, NexusNotification.Body("unfollow", unfollowedBy = ACTOR))
        expect("Ada unfollowed you", actor, NexusNotification.Body("lost_friend", unfollowedBy = ACTOR))
        expect("Ada is now your friend", actor, NexusNotification.Body("new_friend", followedBy = ACTOR))
        expect("Ada tagged your post", toPost, NexusNotification.Body("tag_post", taggedBy = ACTOR, postUri = post))
        expect("Ada tagged your profile", own, NexusNotification.Body("tag_profile", taggedBy = ACTOR))
        expect("Ada removed a tag from your profile", own, NexusNotification.Body("untag_profile", untaggedBy = ACTOR))
        expect("Ada removed a tag from your post", toPost, NexusNotification.Body("untag_post", untaggedBy = ACTOR, postUri = post))
        expect("Ada replied to your post", toPost, NexusNotification.Body("reply", repliedBy = ACTOR, parentPostUri = post, replyUri = other))
        expect("Ada reposted your post", toOther, NexusNotification.Body("repost", repostedBy = ACTOR, repostUri = other, embedUri = post))
        expect("Ada mentioned you in post", toOther, NexusNotification.Body("mention", mentionedBy = ACTOR, postUri = other))
        expect("Ada deleted a post", null, NexusNotification.Body("post_deleted", deletedBy = ACTOR, deletedUri = other))
        expect("Ada edited a post you have interacted with", toOther, NexusNotification.Body("post_edited", editedBy = ACTOR, editedUri = other))
        expect("Ada: some new type", null, NexusNotification.Body("some_new_type", followedBy = ACTOR))
    }

    @Test
    fun aCollectionAndAnArticleAreCalledWhatTheyAre() {
        val texts = mapOf(
            "tag_post" to listOf("tagged your collection", "tagged your article"),
            "reply" to listOf("replied to your collection", "replied to your article"),
            "repost" to listOf("reposted your collection", "reposted your article"),
            "mention" to listOf("mentioned you in a collection", "mentioned you in an article"),
            "post_deleted" to listOf("deleted a collection", "deleted an article"),
        )
        for ((type, expected) in texts) {
            assertEquals("Ada ${expected[0]}", say(NexusNotification.Body(type, followedBy = ACTOR, postKind = "collection")))
            assertEquals("Ada ${expected[1]}", say(NexusNotification.Body(type, followedBy = ACTOR, postKind = "article")))
            assertEquals("an article of the 0.x layout", "Ada ${expected[1]}", say(NexusNotification.Body(type, followedBy = ACTOR, postKind = "long")))
        }
    }

    @Test
    fun theOtherAddressIsTakenWhereTheFirstIsMissing() {
        assertEquals(PostLink.Post(ACTOR, "OTHER"), destination(NexusNotification.Body("reply", repliedBy = ACTOR, replyUri = other)))
        assertEquals(PostLink.Post(VIEWER, "POST"), destination(NexusNotification.Body("repost", repostedBy = ACTOR, embedUri = post)))
        assertNull(destination(NexusNotification.Body("mention", mentionedBy = ACTOR, postUri = "https://example.com/posts/X")))
        assertNull("nobody is named", destination(NexusNotification.Body("follow")))
    }

    @Test
    fun whoHasNoNameIsCalledByTheirKeyAndNobodySomeone() {
        val follow = NexusNotification(1, NexusNotification.Body("follow", followedBy = ACTOR))
        val key = "${ACTOR.take(5)}…${ACTOR.takeLast(4)}".uppercase()
        assertEquals(key, NotificationPresentation.nameOf(follow, null))
        assertEquals(key, NotificationPresentation.nameOf(follow, " "))
        assertNull(NotificationPresentation.nameOf(NexusNotification(1, NexusNotification.Body("follow")), null))
        assertEquals("Someone", strings.getValue("notification_someone"))
    }

    @Test
    fun theFilterHasIosEntriesInItsOrder() {
        val expected = listOf(
            "Show All" to null, "Follows" to "follow", "Friends" to "new_friend", "Tags" to "tag_post", "Profile tags" to "tag_profile",
            "Mentions" to "mention", "Replies" to "reply", "Reposts" to "repost", "Deleted" to "post_deleted", "Edited" to "post_edited",
            "Removed tags" to "untag_profile",
        )
        assertEquals(expected, NotificationFilter.entries.map { string(it.title) to it.type })
    }

    private fun expect(text: String, destination: PostLink?, body: NexusNotification.Body) {
        assertEquals(text, say(body))
        assertEquals(text, destination, destination(body))
    }

    private fun present(body: NexusNotification.Body) = NotificationPresentation.of(NexusNotification(1, body), VIEWER)

    private fun destination(body: NexusNotification.Body) = present(body).destination

    private fun say(body: NexusNotification.Body): String {
        val shown = present(body)
        return string(shown.text).format("Ada", shown.unknownType)
    }

    private fun string(id: Int): String = strings.getValue(R.string::class.java.fields.single { it.getInt(null) == id }.name)

    /** By name, as the app's resources have them: a JVM test has no resources of its own. */
    private val strings: Map<String, String> by lazy {
        val document = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File("src/main/res/values/strings_notifications.xml"))
        val nodes = document.getElementsByTagName("string")
        (0 until nodes.length).map { nodes.item(it) as Element }.associate { it.getAttribute("name") to it.textContent }
    }
}
