package app.pubky.profile

import app.pubky.nexus.Fixtures
import app.pubky.nexus.NexusEndpoints
import app.pubky.nexus.NexusConfiguration
import app.pubky.nexus.NexusUserCounts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The iPhone app's `ProfileTabQueryTests`. */
class ProfileTabTest {
    @Test
    fun countsMapToNexusCounts() {
        val counts = NexusUserCounts(
            tagged = 7, tags = 3, uniqueTags = 2, posts = 128, replies = 11, collections = 4, following = 40, followers = 12, friends = 8,
        )
        assertEquals(listOf(null, null, 128L, 11L, 12L, 40L, 8L, 2L, 4L), ProfileTab.entries.map { it.count(counts) })
    }

    @Test
    fun thePostTabsAskForTheAuthorsPostsRepliesAndCollections() {
        val endpoints = NexusEndpoints(NexusConfiguration.PRODUCTION)
        fun url(tab: ProfileTab) = tab.filter("a")?.let { endpoints.postStream(it.query(Fixtures.VIEWER)) }
        val base = "https://nexus.pubky.app/v1/stream/posts?source="
        val rest = "viewer_id=${Fixtures.VIEWER}&author_id=a&sorting=timeline"
        assertEquals("${base}author&$rest&limit=10", url(ProfileTab.POSTS))
        assertEquals("the overview shows the Posts tab's list", url(ProfileTab.POSTS), url(ProfileTab.OVERVIEW))
        assertEquals("${base}author_replies&$rest&limit=10", url(ProfileTab.REPLIES))
        assertEquals("${base}author&$rest&kind=collection&limit=10", url(ProfileTab.COLLECTIONS))
        assertNull(url(ProfileTab.TAGGED))
    }

    /** Friends and Tagged say the same to everyone, as on iOS; nobody else sees Notifications. */
    @Test
    fun theViewersOwnEmptyTabsSpeakToThem() {
        val same = ProfileTab.entries.filter { it.emptyDetailRes(isOwn = true) == it.emptyDetailRes(isOwn = false) }
        assertEquals(listOf(ProfileTab.NOTIFICATIONS, ProfileTab.FRIENDS, ProfileTab.TAGGED), same)
    }

    @Test
    fun notificationsComeFirstWhereTheyAreShown() {
        assertEquals(ProfileTab.NOTIFICATIONS, ProfileTab.shown(withNotifications = true).first())
        assertEquals(ProfileTab.entries.drop(1), ProfileTab.shown(withNotifications = false))
        assertEquals("where a profile opens", ProfileTab.OVERVIEW, ProfileTab.of(null))
    }
}
