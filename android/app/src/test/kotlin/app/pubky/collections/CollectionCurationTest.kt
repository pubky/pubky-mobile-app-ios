package app.pubky.collections

import app.pubky.R
import app.pubky.attachments.PreparedAttachment
import app.pubky.compose.FRIEND
import app.pubky.compose.VIEWER
import app.pubky.compose.WriteException
import app.pubky.compose.ids
import app.pubky.compose.uri
import app.pubky.home.Answer
import app.pubky.home.LoadPhase
import app.pubky.home.link
import app.pubky.nexus.FeedFilter
import app.pubky.nexus.FeedReach
import app.pubky.nexus.NexusPostDetails.Companion.TOMBSTONE_CONTENT
import app.pubky.nexus.NexusRepository.Key
import app.pubky.nexus.TimelinePost
import app.pubky.rustadapter.GrantException
import app.pubky.session.FakeSession
import app.pubky.session.SentWrite
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** What the viewer does to their collections: iOS's `LocalCollectionsModelTests` and `PostSaveRowsTests`, and the races between writes. */
class CollectionCurationTest {
    @get:Rule
    val disk = TemporaryFolder()

    /** As the account's deletion runs. */
    @Test
    fun whoeverWantsTheTurnWaitsForANewCollectionAndItsCover() = collectionsTest(disk.root) { rig ->
        val cover = disk.newFile("cover.jpg").apply { writeText("cover") }
        val gate = CompletableDeferred<Unit>()
        rig.session.beforeWrite = { gate.await() }
        backgroundScope.launch {
            rig.service.create("Reading list", "", CollectionLayout.GRID, emptyList(), PreparedAttachment(cover, cover.name, "image/jpeg", cover.length()))
        }
        runCurrent()
        var stored: Set<String>? = null
        backgroundScope.launch { rig.service.oneAtATime.withLock { stored = rig.session.stored.keys.toSet() } }
        runCurrent()
        assertEquals("the cover is on its way", 1, rig.session.writes.size)
        assertNull(stored)

        gate.complete(Unit)
        runCurrent()
        assertEquals("both are there", 2, checkNotNull(stored).size)
    }

    private fun test(body: suspend TestScope.(CollectionsRig) -> Unit) = collectionsTest(disk.root, body)

    private val collection = viewersCollection("C1")

    private fun friends(vararg ids: String) = ids.map { "$FRIEND:$it" }

    private fun uris(vararg ids: String) = ids.map { uri("$FRIEND:$it") }

    private fun CollectionsRig.contains(item: TimelinePost, of: TimelinePost = collection) = overlay.contains(item, of)

    private val refusesAll: suspend (SentWrite) -> Unit = { throw GrantException.Server(500) }

    // Membership

    @Test
    fun aPostIsPutIntoTheNewestVersionTheHomeserverHasAndNothingElseIsTouched() = test { rig ->
        val content = """{"name":"Now called this","description":"d","items":[{"uri":"${uri("$FRIEND:B")}","note":"why","seen":1}],"cover_image":"https://example.com/c.png","layout":"visual","pinned":true}"""
        rig.serve("C1", collectionContent(items = friends("OLD")))
        rig.serve("C1", content, editId = "C2", extra = mapOf("lock" to JsonPrimitive("a lock"), "added_later" to JsonPrimitive(7)))
        val item = member("A")
        rig.bookmarks.openSheet(item)

        rig.curation.toggle(item, collection)

        assertEquals(R.string.collection_post_added, rig.told)
        assertTrue(rig.session.writes.single().url.startsWith("${rig.urlOf("C1")}/C2+"))
        assertEquals(uris("A", "B"), rig.putItems)
        val expected = Json.parseToJsonElement(content).jsonObject
        assertEquals("name, description, cover, layout and what the app does not know stay", expected - "items", rig.putContent - "items")
        assertEquals("and so does the other member's note", expected.getValue("items").jsonArray.single(), rig.putContent.getValue("items").jsonArray.last())
        assertEquals(JsonPrimitive("a lock"), rig.put["lock"])
        assertEquals(JsonPrimitive(7), rig.put["added_later"])
        assertTrue(rig.contains(item))
        assertFalse(rig.curation.isPending(item, collection))
    }

    @Test
    fun aPostIsTakenOutUnderWhicheverAddressItHas() = test { rig ->
        val legacy = "pubky://$FRIEND/pub/pubky.app/posts/A"
        val content = """{"name":"Mixed","items":[{"uri":"$legacy"},{"uri":"${uri("$FRIEND:B")}"}]}"""
        rig.serve("C1", content)
        val listed = viewersCollection("C1", content)
        assertTrue(rig.contains(member("A"), listed))

        rig.curation.toggle(member("A"), listed)

        assertEquals(uris("B"), rig.putItems)
        assertFalse(rig.contains(member("A"), listed))
        assertTrue(rig.contains(member("B"), listed))
    }

    @Test
    fun aPostThatIsThereUnderItsOldAddressIsNotPutInAgain() = test { rig ->
        rig.serve("C1", """{"name":"Old","items":[{"uri":"pubky://$FRIEND/pub/pubky.app/posts/A"}]}""")
        val item = member("A", collections = 2)
        rig.bookmarks.openSheet(item)

        rig.curation.toggle(item, collection)

        assertEquals("nothing to send", emptyList<SentWrite>(), rig.session.writes)
        assertEquals(R.string.collection_post_added, rig.told)
        assertTrue("the row shows what the homeserver has", rig.contains(item))
        assertEquals("and nothing is counted", 2L, rig.overlay.count(item))
    }

    @Test
    fun whatAnotherClientPutInMeanwhileStays() = test { rig ->
        rig.serve("C1", collectionContent(items = friends("B")))
        val listed = viewersCollection("C1", collectionContent(items = friends("B")))
        rig.serve("C1", collectionContent(name = "Renamed", items = friends("X", "B")), editId = "C9")

        rig.curation.toggle(member("A"), listed)

        assertEquals(uris("A", "X", "B"), rig.putItems)
        assertEquals(JsonPrimitive("Renamed"), rig.putContent["name"])
    }

    @Test
    fun aFullCollectionTakesNoMore() = test { rig ->
        rig.serve("C1", collectionContent(items = List(100) { "$FRIEND:P$it" }))
        val item = member("A")
        rig.bookmarks.openSheet(item)

        rig.curation.toggle(item, collection)

        assertEquals(R.string.collection_rule_items_many, rig.told)
        assertTrue(rig.bookmarks.notice?.isError == true)
        assertEquals(emptyList<SentWrite>(), rig.session.writes)
        assertFalse(rig.contains(item))
    }

    @Test
    fun whatCannotBeChangedIsSaid() = test { rig ->
        val item = member("A")
        suspend fun tried(prepare: () -> Unit): Int? {
            prepare()
            rig.bookmarks.openSheet(item)
            rig.curation.toggle(item, collection)
            return rig.told
        }
        assertEquals("nothing there", R.string.collection_not_found, tried {})
        assertEquals("deleted", R.string.collection_not_found, tried { rig.serve("C1", TOMBSTONE_CONTENT) })
        assertEquals(R.string.collection_invalid, tried { rig.serve("C1", "not an envelope") })
        assertEquals(R.string.collection_invalid, tried { rig.serve("C1", """{"items":[]}""") })
        assertEquals(R.string.collection_update_failed, tried { rig.session.listing = { throw GrantException.Server(500) } })
        assertEquals(emptyList<SentWrite>(), rig.session.writes)
        assertFalse(rig.curation.isPending(item, collection))
    }

    @Test
    fun aRefusedWriteChangesNothing() = test { rig ->
        rig.serve("C1")
        val item = member("A", collections = 1)
        rig.bookmarks.openSheet(item)
        rig.session.beforeWrite = refusesAll

        rig.curation.toggle(item, collection)

        assertEquals(R.string.collection_update_failed, rig.told)
        assertFalse(rig.contains(item))
        assertEquals(1L, rig.overlay.count(item))
        assertFalse(rig.curation.isPending(item, collection))
    }

    @Test
    fun aLostAnswerIsAFailureAndTheNextPressFindsTheChangeThere() = test { rig ->
        rig.serve("C1")
        val item = member("A")
        rig.bookmarks.openSheet(item)
        rig.session.afterWrite = { throw GrantException.Network() }
        rig.curation.toggle(item, collection)
        assertEquals(R.string.collection_update_failed, rig.told)
        assertFalse(rig.contains(item))

        rig.session.afterWrite = {}
        rig.curation.toggle(item, collection)

        assertEquals("the post is not put in twice", 1, rig.session.writes.size)
        assertEquals(R.string.collection_post_added, rig.told)
        assertTrue(rig.contains(item))
    }

    // One at a time

    @Test
    fun twoQuickPressesOnOneRowAreOneWrite() = test { rig ->
        rig.serve("C1")
        val gate = CompletableDeferred<Unit>()
        rig.session.beforeWrite = { gate.await() }
        val item = member("A")

        rig.curation.toggle(item, collection)
        rig.curation.toggle(item, collection)

        assertTrue(rig.curation.isPending(item, collection))
        assertFalse("another post's row is its own", rig.curation.isPending(member("B"), collection))
        assertFalse("nothing is switched before the homeserver has it", rig.contains(item))
        gate.complete(Unit)
        runCurrent()
        assertEquals(1, rig.session.writes.size)
        assertTrue(rig.contains(item))
    }

    @Test
    fun twoPostsPutInAtOnceAreBothThere() = test { rig ->
        rig.serve("C1")
        val gate = CompletableDeferred<Unit>()
        rig.session.beforeWrite = { gate.await() }

        rig.curation.toggle(member("A"), collection)
        val reads = rig.session.reads.toList()
        rig.curation.toggle(member("B"), collection)
        runCurrent()
        assertEquals("the second waits before it reads", reads, rig.session.reads)
        gate.complete(Unit)
        runCurrent()

        assertEquals(2, rig.session.writes.size)
        assertEquals("the second read what the first had written", uris("B", "A"), rig.putItems)
        assertTrue(rig.contains(member("A")) && rig.contains(member("B")))
    }

    @Test
    fun aDeletionBetweenTheReadAndThePutOfAnotherWriteWaitsForIt() = test { rig ->
        rig.lists(collection)
        rig.curation.load()
        rig.serve("C1")
        val gate = CompletableDeferred<Unit>()
        rig.session.text = { url -> rig.session.stored[url].also { gate.await() } }

        rig.curation.toggle(member("A"), collection)
        rig.curation.delete(collection, emptyList())
        runCurrent()
        assertEquals(emptyList<SentWrite>(), rig.session.writes)
        assertTrue(rig.curation.isDeleting(collection))
        assertNull("it is still there, and so is its page", rig.curation.leaving)
        gate.complete(Unit)
        runCurrent()

        assertNotNull(rig.session.writes.first().text)
        assertTrue("nothing is put after a deletion", rig.session.writes.drop(1).all { it.text == null })
        assertEquals("nothing of it is left", emptyList<String>(), rig.session.stored.keys.filter { it.startsWith(rig.urlOf("C1")) })
        rig.bookmarks.openSheet(member("B"))
        rig.curation.toggle(member("B"), collection)
        assertEquals("nor does a write after it bring it back", R.string.collection_not_found, rig.told)
    }

    // What shows

    @Test
    fun everyCopyOfACollectionShowsWhatWasLastWritten() = test { rig ->
        rig.serve("C1")
        rig.curation.toggle(member("A"), collection)
        val fresh = viewersCollection("C1", collectionContent(items = friends("A")))
        for (copy in listOf(collection, fresh)) {
            assertEquals(friends("A"), rig.overlay.members(copy))
            assertEquals("cards and pages too", rig.overlay.content(copy), rig.own.posts.shown(copy).details.content)
        }
        val other = viewersCollection("C2")
        assertEquals("another collection is Nexus's", other, rig.own.posts.shown(other))

        rig.curation.toggle(member("A"), fresh)
        for (copy in listOf(collection, fresh)) assertFalse(rig.contains(member("A"), copy))
    }

    @Test
    fun anAcceptedWriteDropsWhatTheCacheHasOfIt() = test { rig ->
        rig.serve("C1")
        val item = member("A")
        val keys = listOf(
            Key.post(item.id, VIEWER), Key.post(collection.id, VIEWER), Key.collectionItems(collection.id, VIEWER),
            Key.timeline(CollectionsSection.MINE.filter(VIEWER), VIEWER), Key.timeline(FeedFilter(author = VIEWER), VIEWER),
        )
        val other = Key.timeline(FeedFilter(reach = FeedReach.FOLLOWING), VIEWER)
        rig.own.fill(keys + other)
        rig.session.beforeWrite = refusesAll
        rig.curation.toggle(item, collection)
        assertEquals((keys + other).toSet(), rig.own.left(keys + other))

        rig.session.beforeWrite = {}
        rig.curation.toggle(item, collection)
        assertEquals(setOf(other), rig.own.left(keys + other))
    }

    @Test
    fun theCountFollowsTheViewerForFiveMinutes() = test { rig ->
        rig.serve("C1")
        rig.serve("C2")
        val stale = member("A", collections = 2)
        rig.curation.toggle(stale, collection)
        for (nexus in listOf(2L, 3L, 9L)) assertEquals("whatever Nexus says meanwhile", 3L, rig.overlay.count(member("A", nexus)))

        rig.own.time += OwnCollections.COUNT_LIFETIME_MILLIS - 1
        assertEquals(3L, rig.overlay.count(stale))
        rig.own.time += 1
        assertEquals("then Nexus's", 9L, rig.overlay.count(member("A", 9)))
        assertEquals("none is none", 0L, rig.overlay.count(member("B")))

        rig.curation.toggle(member("A", 9), viewersCollection("C2"))
        assertEquals("from what shows now", 10L, rig.overlay.count(stale))
        rig.curation.toggle(stale, viewersCollection("C2"))
        assertEquals(9L, rig.overlay.count(stale))
    }

    @Test
    fun aCollectionsPageHasWhatWasPutInAndKeepsThePostWhoseSheetIsOpen() = test { rig ->
        val content = collectionContent(items = friends("B", "C"))
        rig.serve("C1", content)
        val page = viewersCollection("C1", content)
        val loaded = listOf(member("B"), member("C"))
        fun shown(kept: String? = null) = rig.overlay.items(page, loaded, kept).ids()
        assertEquals(listOf("B", "C"), shown())

        rig.curation.toggle(member("A"), page)
        assertEquals("first, from what the viewer added", listOf("A", "B", "C"), shown())
        rig.curation.toggle(member("B"), page)
        assertEquals("in its place while its sheet is open", listOf("A", "B", "C"), shown(kept = member("B").id))
        assertEquals(listOf("A", "C"), shown())
        rig.curation.toggle(member("A"), page)
        assertEquals("so is one Nexus does not have there", listOf("A", "C"), shown(kept = member("A").id))
        assertEquals("one that never was in it is not put there", listOf("C"), shown(kept = member("Z").id))
        assertEquals("what cannot be read is as loaded", loaded, rig.overlay.items(viewersCollection("C3", "broken"), loaded, null))
    }

    @Test
    fun theSheetsRowsAreTheReadableCollectionsOfTheViewer() = test { rig ->
        val object0 = """{"name":" Notes ","items":[{"uri":"${uri("$FRIEND:A")}","note":"why"},42]}"""
        val theirs = collectionOf(FRIEND, "C6")
        rig.lists(viewersCollection("C1", object0), viewersCollection("C2"), viewersCollection("C3", "broken"), viewersCollection("C4", TOMBSTONE_CONTENT), theirs)
        rig.curation.load()
        fun rows() = rig.curation.rows(member("A")).map { it.name to it.isSaved }
        assertEquals(listOf("Notes" to true, "Reading list" to false), rows())
        assertTrue(rig.curation.isSaved(member("A")))
        assertFalse(rig.curation.isSaved(member("B")))

        rig.serve("C2")
        rig.curation.toggle(member("B"), viewersCollection("C2"))
        assertTrue("the pill follows a press", rig.curation.isSaved(member("B")))
    }

    // Creating

    private fun CollectionsRig.type(name: String) = curation.newName.edit { replace(0, length, name) }

    @Test
    fun aCollectionMadeInTheSheetHoldsThePostAndIsThereAtOnce() = test { rig ->
        rig.lists(collection)
        rig.curation.load()
        val item = member("A", collections = 4)
        rig.bookmarks.openSheet(item)
        rig.curation.sheetOpened(item)
        rig.type("  New one ")

        assertTrue(rig.curation.createWith(item))

        assertEquals(R.string.collection_created_saved, rig.told)
        assertEquals("the field is empty again", "", rig.curation.newName.text.toString())
        assertEquals(JsonPrimitive("collection"), rig.put["kind"])
        assertEquals(setOf("name", "items", "layout"), rig.putContent.keys)
        assertEquals(JsonPrimitive("New one"), rig.putContent["name"])
        assertEquals(JsonPrimitive("grid"), rig.putContent["layout"])
        assertEquals(uris("A"), rig.putItems)
        assertEquals(5L, rig.overlay.count(item))
        assertTrue(rig.curation.isSaved(item))
        val made = rig.curation.collections.first()
        assertEquals("the new one first", listOf(made.details.id, "C1"), rig.curation.collections.ids())
        assertEquals(listOf("A"), rig.overlay.items(made, loaded = emptyList(), kept = null).ids())

        rig.own.posts.reconcile(listOf(made))
        assertEquals("also once another list has it", 2, rig.curation.collections.size)
    }

    @Test
    fun aNameThatIsBlankOrOnItsWayStartsNothing() = test { rig ->
        val item = member("A")
        rig.curation.sheetOpened(item)
        rig.type("   ")
        assertFalse(rig.curation.createWith(item))
        val gate = CompletableDeferred<Unit>()
        rig.session.beforeWrite = { gate.await() }
        rig.type("One")
        assertTrue(rig.curation.createWith(item))
        assertTrue(rig.curation.isCreating)
        assertFalse(rig.curation.createWith(item))
        gate.complete(Unit)
        runCurrent()
        assertFalse(rig.curation.isCreating)
        assertEquals(1, rig.session.writes.size)
    }

    /** U+0085 is one the specs trim and Kotlin's own `isBlank` does not. */
    @Test
    fun aNameOfTheSpecsWhiteSpaceAloneIsNone() = test { rig ->
        val item = member("A")
        rig.curation.sheetOpened(item)
        rig.type("\u0085 \u0085")
        assertFalse(rig.curation.canCreate || rig.curation.createWith(item))
        rig.type("\u0085One")
        assertTrue(rig.curation.canCreate)
        assertEquals(emptyList<SentWrite>(), rig.session.writes)
    }

    @Test
    fun aRefusedCollectionKeepsItsNameAndSaysWhy() = test { rig ->
        val item = member("A")
        rig.bookmarks.openSheet(item)
        rig.curation.sheetOpened(item)
        rig.type("One")
        rig.session.beforeWrite = refusesAll
        rig.curation.createWith(item)
        assertEquals(R.string.collection_create_failed, rig.told)
        assertEquals("One", rig.curation.newName.text.toString())
        assertEquals(emptyList<TimelinePost>(), rig.curation.collections)
        assertEquals(0L, rig.overlay.count(item))
        assertEquals(R.string.collection_session_expired, CollectionException.Write(WriteException.NotSignedIn()).createMessage)
    }

    // Loading

    @Test
    fun aSheetAsksAgainForCollectionsThatCouldNotBeLoaded() = test { rig ->
        val item = member("A")
        rig.nexus.firstPage = { if (it <= 2) Answer.Failure else Answer.Body("[]") }
        rig.curation.load()
        assertTrue(rig.curation.list.state.value.phase is LoadPhase.Failed)

        rig.bookmarks.openSheet(item)
        rig.curation.sheetOpened(item)
        runCurrent()
        assertEquals(R.string.collections_load_failed, rig.told)
        rig.curation.sheetOpened(item)
        runCurrent()
        assertEquals("a rebuilt activity does not ask", 2, rig.nexus.firstPageRequests.size)

        rig.curation.sheetClosed()
        rig.bookmarks.openSheet(item)
        repeat(2) {
            rig.curation.sheetOpened(item)
            runCurrent()
            rig.curation.sheetClosed()
        }
        assertEquals(LoadPhase.Loaded, rig.curation.list.state.value.phase)
        assertNull(rig.told)
        assertEquals("nor does one that has them", 3, rig.nexus.firstPageRequests.size)
    }

    // Deleting

    @Test
    fun aDeletedCollectionIsGoneAndItsPostsAreInOneFewer() = test { rig ->
        val content = collectionContent(items = friends("A", "B", "C"))
        val listed = viewersCollection("C1", content)
        rig.lists(listed)
        rig.curation.load()
        rig.serve("C1", content)
        val item = member("A", collections = 2)
        val stranger = member("Z", collections = 5)

        rig.curation.delete(listed, listOf(item, stranger))

        assertEquals(listOf(SentWrite("${rig.urlOf("C1")}/C1.json", null)), rig.session.writes)
        assertEquals(listed.link, rig.curation.leaving)
        assertNotNull(rig.curation.deletion)
        assertEquals(1L, rig.overlay.count(item))
        assertEquals(5L, rig.overlay.count(stranger))
        assertEquals("one the page did not have is Nexus's to count", 4L, rig.overlay.count(member("C", 4)))
        assertFalse(rig.curation.isSaved(item))

        // Another list has the tombstone, and the deletion's own entry goes, while this one still has the live copy.
        rig.own.deleted.reconcile(listOf(viewersCollection("C1", TOMBSTONE_CONTENT)))
        assertEquals(emptyList<TimelinePost>(), rig.curation.collections)
        assertFalse(rig.curation.isSaved(item))
    }

    @Test
    fun aRefusedDeletionBringsItBack() = test { rig ->
        val content = collectionContent(items = friends("A"))
        val listed = viewersCollection("C1", content)
        rig.lists(listed)
        rig.curation.load()
        rig.serve("C1", content)
        val item = member("A", collections = 1)
        rig.session.beforeWrite = refusesAll

        rig.curation.delete(listed, listOf(item))

        assertEquals("the page closed when it began, as on iOS", listed.link, rig.curation.leaving)
        assertNull(rig.curation.deletion)
        assertNotNull(rig.own.deleted.lastError)
        assertEquals(listOf("C1"), rig.curation.collections.ids())
        assertTrue(rig.curation.isSaved(item))
        assertEquals(1L, rig.overlay.count(item))
        assertTrue(rig.curation.canDelete(listed))
    }

    // The end of the login

    @Test
    fun anAnswerAfterTheSignOutShowsAndSendsNothingMore() = test { rig ->
        rig.serve("C1")
        val gate = CompletableDeferred<Unit>()
        rig.session.beforeWrite = { gate.await() }
        val item = member("A", collections = 1)
        rig.curation.toggle(item, collection)
        rig.curation.toggle(member("B"), collection)
        rig.curation.sheetOpened(item)
        rig.type("Mine")
        rig.curation.createWith(item)
        rig.curation.delete(collection, listOf(item))

        val next = FakeSession(FRIEND)
        rig.own.reader.close()
        rig.curation.end()
        rig.holder.install(next)
        gate.complete(Unit)
        runCurrent()

        assertEquals("what waited is not sent", 1, rig.session.writes.size)
        assertEquals("least of all to the next account", emptyList<SentWrite>(), next.writes)
        assertFalse(rig.contains(item))
        assertEquals(1L, rig.overlay.count(item))
        assertEquals(emptyList<TimelinePost>(), rig.curation.collections)
        assertNull(rig.curation.leaving)
        assertNull(rig.curation.deletion)
        assertNull(rig.told)
    }
}
