package app.pubky.bookmarks

import app.pubky.R
import app.pubky.compose.FRIEND
import app.pubky.compose.MINUTE
import app.pubky.compose.OwnPosts.Companion.LIFETIME_MILLIS
import app.pubky.compose.VIEWER
import app.pubky.nexus.FeedFilter
import app.pubky.nexus.FeedKind
import app.pubky.nexus.FeedReach
import app.pubky.nexus.NexusException
import app.pubky.nexus.NexusReader
import app.pubky.nexus.NexusRepository.Key
import app.pubky.nexus.TimelinePost
import app.pubky.rustadapter.GrantException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.builtins.serializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** iOS `BookmarkModelTests`, over the write service, a made-up homeserver and the real cache. */
@OptIn(ExperimentalCoroutinesApi::class)
class BookmarksTest {
    @get:Rule
    val disk = TemporaryFolder()

    private val all = Bookmarks.bookmarksFilter()
    private val followed = Bookmarks.bookmarksFilter(FeedKind.COLLECTIONS)
    private val post = friendsPost("P1")
    private val other = friendsPost("P2")
    private val collection = friendsPost("C1", kind = "collection")

    private fun test(body: suspend TestScope.(BookmarksRig) -> Unit) = bookmarksTest(disk.root, body = body)

    /** The next writes wait for what this returns. */
    private fun BookmarksRig.hold() = CompletableDeferred<Unit>().also { gate -> session.beforeWrite = { gate.await() } }

    private fun BookmarksRig.refuses(isRefusing: Boolean = true) {
        session.beforeWrite = { if (isRefusing) throw GrantException.Server(500) }
    }

    private fun Bookmarks.hides(post: TimelinePost, filter: FeedFilter = all) = post.id in hidden(filter, listOf(post))

    // A press

    @Test
    fun aPressShowsBeforeTheAnswerAndIsSentOnceHoweverQuicklyItIsRepeated() = test { rig ->
        val answer = rig.hold()
        rig.bookmarks.openSheet(post)
        rig.bookmarks.toggle(post)
        rig.bookmarks.toggle(post)
        assertTrue(rig.bookmarks.isSaved(post) && rig.bookmarks.isPending(post))
        rig.bookmarks.toggle(other)
        assertEquals("another post does not wait", listOf(rig.urlOf(post), rig.urlOf(other)), rig.sent)
        assertNull(rig.bookmarks.notice)
        answer.complete(Unit)
        runCurrent()
        assertTrue(rig.bookmarks.isSaved(post) && !rig.bookmarks.isPending(post))
        assertEquals(R.string.bookmark_added, rig.bookmarks.notice?.message)
        assertEquals(2, rig.sent.size)

        rig.bookmarks.toggle(post)
        assertFalse(rig.bookmarks.isSaved(post))
        assertEquals(R.string.bookmark_removed, rig.bookmarks.notice?.message)
        assertEquals("the second one's file stays", setOf(rig.urlOf(other)), rig.session.stored.keys)
    }

    @Test
    fun aRefusedPressIsTakenBackSaysSoAndSucceedsWhenRepeated() = test { rig ->
        rig.refuses()
        rig.bookmarks.openSheet(post)
        rig.bookmarks.toggle(post)
        assertFalse("taken back", rig.bookmarks.isSaved(post) || rig.bookmarks.isPending(post))
        assertEquals(R.string.bookmark_add_failed, rig.bookmarks.notice?.message)
        assertTrue(checkNotNull(rig.bookmarks.notice).isError)
        rig.bookmarks.closeSheet()
        assertEquals("a refused one is not listed", emptyList<String>(), rig.onTop())

        val listed = other.savedAccordingToNexus()
        rig.bookmarks.openSheet(listed)
        rig.bookmarks.toggle(listed)
        assertTrue("still saved", rig.bookmarks.isSaved(listed) && !rig.bookmarks.hides(listed))
        assertEquals(R.string.bookmark_remove_failed, rig.bookmarks.notice?.message)

        rig.refuses(false)
        rig.bookmarks.toggle(post)
        assertTrue(rig.bookmarks.isSaved(post))
    }

    /** Told by the app, as there is no sheet, and in a collection's words; a refused one in a bookmark's, as on iOS. */
    @Test
    fun followingACollectionIsToldInItsOwnWordsAndTakenBackWhenRefused() = test { rig ->
        val collection = friendsPost("C", kind = "collection")
        rig.bookmarks.follow(collection)
        assertTrue(rig.bookmarks.isSaved(collection))
        assertEquals(R.string.collection_followed, rig.bookmarks.followNotice?.message)
        rig.refuses()
        rig.bookmarks.follow(collection)
        assertTrue("taken back", rig.bookmarks.isSaved(collection))
        assertEquals(R.string.bookmark_remove_failed, rig.bookmarks.followNotice?.message)
        rig.refuses(false)
        rig.bookmarks.follow(collection)
        assertFalse(rig.bookmarks.isSaved(collection))
        assertEquals(R.string.collection_unfollowed, rig.bookmarks.followNotice?.message)
        rig.bookmarks.dismissFollowNotice(checkNotNull(rig.bookmarks.followNotice))
        rig.bookmarks.toggle(post)
        assertNull("a post's own is the sheet's", rig.bookmarks.followNotice)
    }

    /** The bookmark was stored: saved again it is one file still, and one that is gone counts as removed. */
    @Test
    fun aLostAnswerIsAFailureThatCanBeRepeated() = test { rig ->
        rig.session.afterWrite = { throw GrantException.Network() }
        rig.bookmarks.toggle(post)
        assertFalse(rig.bookmarks.isSaved(post))
        rig.session.afterWrite = {}
        rig.bookmarks.toggle(post)
        assertTrue(rig.bookmarks.isSaved(post))
        assertEquals(setOf(rig.urlOf(post)), rig.session.stored.keys)

        rig.session.afterWrite = { throw GrantException.Network() }
        rig.bookmarks.toggle(post)
        assertTrue(rig.bookmarks.isSaved(post))
        rig.session.afterWrite = {}
        rig.bookmarks.toggle(post)
        assertFalse(rig.bookmarks.isSaved(post))
    }

    @Test
    fun theViewersChoiceHoldsAgainstEveryCopyOfThePost() = test { rig ->
        val legacy = post.savedAccordingToNexus()
        assertTrue("the copies disagree", rig.bookmarks.isSaved(legacy) && !rig.bookmarks.isSaved(post))
        rig.bookmarks.toggle(post)
        assertTrue(rig.bookmarks.isSaved(legacy) && rig.bookmarks.isSaved(post))
        rig.bookmarks.toggle(post)
        assertFalse(rig.bookmarks.isSaved(legacy) || rig.bookmarks.isSaved(post))
        assertTrue(rig.session.stored.isEmpty())
        rig.own.time += LIFETIME_MILLIS + MINUTE
        assertFalse("for the whole login", rig.bookmarks.isSaved(legacy))
    }

    // What the homeserver lists

    @Test
    fun theHomeserversListSaysWhatIsSavedOnceItIsReadAndAChoiceMadeMeanwhileWins() = test { rig ->
        rig.store(post.id)
        rig.store(other.id)
        val legacy = friendsPost("P3").savedAccordingToNexus()
        assertFalse(rig.bookmarks.isSaved(post))
        assertTrue(rig.bookmarks.isSaved(legacy))

        // Read before the removal, and answered after it.
        val listing = CompletableDeferred<Unit>()
        val before = rig.session.stored.keys.toList()
        rig.session.listing = { listing.await().let { before } }
        rig.bookmarks.sync()
        rig.bookmarks.toggle(other.savedAccordingToNexus())
        listing.complete(Unit)
        runCurrent()
        assertTrue(rig.bookmarks.isSaved(post))
        assertFalse("Nexus's copy does not count any more", rig.bookmarks.isSaved(legacy))
        assertFalse(rig.bookmarks.isSaved(other))
        assertEquals(1L, rig.bookmarks.count(reported = 0))

        val reads = rig.session.reads.size
        rig.bookmarks.sync()
        assertEquals("once for the login", reads, rig.session.reads.size)
    }

    /** A list from before a choice of this login comes back while the opposite press is on its way, which is then refused. */
    @Test
    fun aRefusedPressLeavesTheCountAtTheEarlierChoiceWhateverWasListedMeanwhile() {
        for (savedFirst in listOf(true, false)) {
            bookmarksTest(disk.newFolder()) { rig ->
                if (!savedFirst) rig.store(post.id)
                val shown = if (savedFirst) post else post.savedAccordingToNexus()
                val listing = CompletableDeferred<Unit>()
                val before = rig.session.stored.keys.toList()
                rig.session.listing = { listing.await().let { before } }
                rig.bookmarks.sync()
                rig.bookmarks.toggle(shown)
                assertTrue(rig.bookmarks.isSaved(shown) == savedFirst && !rig.bookmarks.isPending(shown))

                val answer = CompletableDeferred<Unit>()
                rig.session.beforeWrite = { answer.await().let { throw GrantException.Server(500) } }
                rig.bookmarks.toggle(shown)
                listing.complete(Unit)
                runCurrent()
                assertTrue(rig.bookmarks.isPending(shown))
                assertEquals("with the press on its way", if (savedFirst) 0L else 1L, rig.bookmarks.count(reported = 0))
                answer.complete(Unit)
                runCurrent()
                assertEquals(savedFirst, rig.bookmarks.isSaved(shown))
                assertEquals("as many as are saved", if (savedFirst) 1L else 0L, rig.bookmarks.count(reported = 0))
            }
        }
    }

    @Test
    fun aListThatCannotBeReadIsReadAgainTheNextTime() = test { rig ->
        rig.store(post.id)
        val listing = rig.session.listing
        rig.session.listing = { throw GrantException.Network() }
        rig.bookmarks.sync()
        assertFalse(rig.bookmarks.isSaved(post))
        assertNull(rig.bookmarks.count(reported = null))
        rig.session.listing = listing
        rig.bookmarks.sync()
        assertTrue(rig.bookmarks.isSaved(post))
    }

    // Lists

    @Test
    fun aRemovedPostStaysInTheListUntilItsSheetCloses() = test { rig ->
        val listed = post.savedAccordingToNexus()
        rig.bookmarks.openSheet(listed)
        rig.bookmarks.toggle(listed)
        assertFalse("its card does not move under the sheet", rig.bookmarks.hides(listed))
        rig.bookmarks.closeSheet()
        assertTrue(rig.bookmarks.hides(listed))
        assertFalse("only from a list of bookmarks", rig.bookmarks.hides(listed, FeedFilter()))
        assertFalse("one never touched is the homeserver's to list", rig.bookmarks.hides(other))
    }

    @Test
    fun aPostJustSavedIsOnTopUntilItIsListedOrAQuarterOfAnHourHasPassed() = test { rig ->
        rig.bookmarks.toggle(post)
        rig.own.time += 5
        rig.bookmarks.toggle(other)
        assertEquals("the latest first", listOf("P2", "P1"), rig.onTop())
        assertEquals("the loaded one takes over", listOf("P2"), rig.onTop(loaded = listOf(post)))
        assertEquals(emptyList<String>(), rig.onTop(FeedKind.COLLECTIONS))
        assertEquals("only in a list of bookmarks", emptyList<TimelinePost>(), rig.bookmarks.onTop(FeedFilter(FeedReach.ALL), emptyList()))
        rig.own.time += LIFETIME_MILLIS - 6
        assertEquals(listOf("P2", "P1"), rig.onTop())
        rig.own.time += 1
        assertEquals(listOf("P2"), rig.onTop())
        assertTrue("the choice itself stays", rig.bookmarks.isSaved(post))
        rig.bookmarks.toggle(other)
        assertEquals(emptyList<String>(), rig.onTop())
    }

    @Test
    fun aPostJustSavedKeepsItsPlaceOnTopWhileItsSheetIsOpen() = test { rig ->
        rig.bookmarks.toggle(post)
        rig.own.time += 1
        rig.bookmarks.openSheet(other)
        rig.bookmarks.toggle(other)
        rig.bookmarks.toggle(other)
        assertFalse(rig.bookmarks.isSaved(other))
        assertEquals(listOf("P2", "P1"), rig.onTop())
        rig.own.time += LIFETIME_MILLIS + MINUTE
        assertEquals("whatever its age", listOf("P2"), rig.onTop())
        rig.bookmarks.closeSheet()
        assertEquals(emptyList<String>(), rig.onTop())
    }

    @Test
    fun aCollectionIsFollowedAndNotAmongTheBookmarks() = test { rig ->
        assertTrue(rig.bookmarks.hides(collection))
        assertFalse(rig.bookmarks.hides(collection, followed))
        rig.bookmarks.toggle(collection)
        assertEquals(emptyList<String>(), rig.onTop())
        assertEquals(listOf("C1"), rig.onTop(FeedKind.COLLECTIONS))
        rig.bookmarks.toggle(collection)
        assertTrue(rig.bookmarks.hides(collection, followed))
    }

    // The count, while the homeserver's list is not known

    @Test
    fun theCountHoldsTheViewersPressesForAQuarterOfAnHour() = test { rig ->
        rig.cacheProfile(bookmarks = 10)
        assertEquals(10L, rig.bookmarks.count(reported = 10))
        rig.bookmarks.toggle(post)
        assertEquals("whatever Nexus says meanwhile", listOf<Long?>(11, 11), listOf(10L, 99L).map(rig.bookmarks::count))
        rig.bookmarks.toggle(other)
        assertEquals("on the same count", 12L, rig.bookmarks.count(reported = 11))
        rig.bookmarks.toggle(post)
        assertEquals(11L, rig.bookmarks.count(reported = 12))
        rig.bookmarks.toggle(collection)
        assertEquals("a collection is no bookmark", 11L, rig.bookmarks.count(reported = 12))

        rig.own.time += LIFETIME_MILLIS
        assertEquals(12L, rig.bookmarks.count(reported = 12))
        rig.cacheProfile(bookmarks = 12)
        rig.bookmarks.toggle(post)
        assertEquals("anew, from the count of then", 13L, rig.bookmarks.count(reported = 12))
    }

    @Test
    fun aRefusedPressTakesItsCountBackAndTwoAtOnceBothCount() = test { rig ->
        rig.cacheProfile(bookmarks = 10)
        rig.refuses()
        rig.bookmarks.toggle(post)
        assertEquals(10L, rig.bookmarks.count(reported = 99))
        val answer = rig.hold()
        rig.bookmarks.toggle(post)
        rig.bookmarks.toggle(other)
        assertEquals(12L, rig.bookmarks.count(reported = 99))
        answer.complete(Unit)
        runCurrent()
        assertEquals(12L, rig.bookmarks.count(reported = 99))
    }

    @Test
    fun withoutACachedCountThereIsNothingToAddTo() = test { rig ->
        rig.bookmarks.toggle(post)
        assertEquals(7L, rig.bookmarks.count(reported = 7))
        assertNull(rig.bookmarks.count(reported = null))
    }

    /** Nexus keeps no count of private bookmarks and says 0. */
    @Test
    fun aKnownListIsCountedWithThePressesOnTheirWay() = test { rig ->
        rig.cacheProfile(bookmarks = 0)
        rig.store(post.id)
        rig.store(other.id)
        rig.bookmarks.sync()
        assertEquals(2L, rig.bookmarks.count(reported = 0))
        val answer = rig.hold()
        rig.bookmarks.toggle(friendsPost("P3"))
        assertEquals("at once", 3L, rig.bookmarks.count(reported = 0))
        answer.complete(Unit)
        runCurrent()
        assertEquals(3L, rig.bookmarks.count(reported = 0))
        rig.refuses()
        rig.bookmarks.toggle(post)
        assertEquals(3L, rig.bookmarks.count(reported = 0))
    }

    // The cache

    @Test
    fun onlyAnAcceptedPressDropsWhatShowsTheOldState() = test { rig ->
        val dropped = listOf(Key.post(post.id, VIEWER), Key.userView(VIEWER, VIEWER), Key.timeline(all, VIEWER), Key.timeline(followed, VIEWER))
        val kept = listOf(Key.timeline(FeedFilter(FeedReach.FOLLOWING), VIEWER), Key.post(other.id, VIEWER))
        rig.own.fill(dropped + kept)
        rig.refuses()
        rig.bookmarks.toggle(post)
        assertEquals((dropped + kept).toSet(), rig.own.left(dropped + kept))
        rig.refuses(false)
        rig.bookmarks.toggle(post)
        assertEquals(kept.toSet(), rig.own.left(dropped + kept))
    }

    // The end of the login

    @Test
    fun aLateAnswerOfAnEndedLoginShowsNothingAndLeavesTheNextOnesCacheAlone() {
        for (isRefused in listOf(false, true)) {
            bookmarksTest(disk.newFolder()) { rig ->
                rig.store(other.id)
                rig.bookmarks.sync()
                rig.bookmarks.toggle(post)
                val answer = CompletableDeferred<Unit>()
                rig.session.beforeWrite = {
                    answer.await()
                    if (isRefused) throw GrantException.Network()
                }
                rig.own.fill(listOf("activated"))
                rig.bookmarks.openSheet(post)
                rig.bookmarks.toggle(post)

                // As a login's end does, and the next login of the same account then reads into the cache.
                rig.own.reader.close()
                rig.bookmarks.end()
                rig.own.cache.endReads()
                val next = NexusReader(VIEWER, rig.own.repository)
                val keys = bookmarkKeys(post.id, VIEWER)
                next.read { _, epoch -> for (key in keys) rig.own.cache.write(key, String.serializer(), key, epoch) }

                answer.complete(Unit)
                runCurrent()
                assertNull(rig.bookmarks.notice)
                assertNull(rig.bookmarks.sheet)
                assertNull(rig.bookmarks.count(reported = 3))
                assertFalse(rig.bookmarks.isSaved(post) || rig.bookmarks.isSaved(other) || rig.bookmarks.isSaved(post.savedAccordingToNexus()))
                assertEquals(emptyList<String>(), rig.onTop())
                assertEquals(keys.toSet(), rig.own.left(keys))
                val sent = rig.sent.size
                rig.bookmarks.toggle(friendsPost("P4"))
                rig.bookmarks.openSheet(post)
                assertNull(rig.bookmarks.sheet)
                assertEquals(sent, rig.sent.size)
            }
        }
    }

    /** Whoever asked would send them to Nexus. */
    @Test
    fun aListThatIsLateForItsLoginIsGivenToNobody() {
        for (isRefused in listOf(false, true)) {
            bookmarksTest(disk.newFolder()) { rig ->
                rig.store(post.id)
                val listing = CompletableDeferred<Unit>()
                val stored = rig.session.stored.keys.toList()
                rig.session.listing = { listing.await().let { if (isRefused) throw GrantException.Network() else stored } }
                val late = async { runCatching { rig.bookmarks.addresses() } }
                runCurrent()
                rig.own.reader.close()
                rig.bookmarks.end()
                listing.complete(Unit)
                assertTrue("${late.await()}", late.await().exceptionOrNull() is NexusException.Cancelled)
            }
        }
    }

    @Test
    fun nothingOfABookmarkIsInAText() = test { rig ->
        rig.bookmarks.openSheet(post)
        rig.bookmarks.toggle(post)
        val texts = listOf(rig.bookmarks, all, rig.bookmarks.notice, rig.objects.createBookmark(VIEWER, "secret")).map { it.toString() }
        for (text in texts) assertFalse(text, FRIEND in text || VIEWER in text || "P1" in text || "secret" in text)
    }
}
