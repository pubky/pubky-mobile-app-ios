package app.pubky.feeds

import app.pubky.compose.PublishNotice
import app.pubky.feeds.SavedFeedsState.Phase
import app.pubky.nexus.Fixtures
import app.pubky.rustadapter.GrantException
import app.pubky.session.FakeSession
import app.pubky.session.SentWrite
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** iOS's `CustomFeedWritesTests`, through the form, which is the only way to a write here. */
@OptIn(ExperimentalCoroutinesApi::class)
class SavedFeedWritesTest {
    @get:Rule
    val disk = TemporaryFolder()

    /** Has listed the feeds of [session]. */
    private fun onRig(session: FakeSession = FakeSession(Fixtures.VIEWER).holdFeeds(), body: suspend TestScope.(SavedFeedsRig) -> Unit) = runTest {
        val rig = SavedFeedsRig(this, disk.root, session)
        try {
            rig.saved.onAppear()
            runCurrent()
            body(rig)
        } finally {
            rig.scope.cancel()
        }
    }

    private fun empty() = FakeSession(Fixtures.VIEWER).holdFeeds(emptyMap())

    private fun SavedFeedsRig.form(feed: CustomFeed? = null, fill: FeedForm.() -> Unit = {}): FeedForm {
        saved.edit(feed)
        return checkNotNull(saved.form).apply(fill)
    }

    private fun SavedFeedsRig.newForm(name: String, tag: String) = form {
        this.name = name
        add(tag)
    }

    /** Saves [form], which has to succeed, and gives the feed as written. */
    private fun TestScope.save(rig: SavedFeedsRig, form: FeedForm): CustomFeed {
        form.save()
        runCurrent()
        assertNull(rig.saved.form)
        return checkNotNull(rig.state.written).feed
    }

    private val SavedFeedsRig.ids get() = state.feeds.map { it.id }
    private val SavedFeedsRig.methods get() = session.writes.map { if (it.text == null) "DELETE" else "PUT" }

    private fun url(id: String, root: String = "priv") = "pubky://${Fixtures.VIEWER}/$root/social/v1/feeds/$id.json"

    @Test
    fun aNewFeedIsStoredAtItsOwnAddressAndIsTheLastTab() = onRig { rig ->
        val feed = save(rig, rig.newForm(" Bitcoin news ", " Bitcoin "))
        val sent = rig.session.writes.single()
        assertEquals(url(feed.id), sent.url)
        val json = Json.parseToJsonElement(checkNotNull(sent.text)).jsonObject
        assertEquals(JsonPrimitive("Bitcoin news"), json["name"])
        assertEquals(JsonPrimitive("activity"), json["icon"])
        val filters = mapOf(
            "tags" to JsonArray(listOf(JsonPrimitive("bitcoin"))),
            "reach" to JsonPrimitive("all"), "layout" to JsonPrimitive("columns"), "sort" to JsonPrimitive("recent"), "content" to JsonNull,
        )
        assertEquals(filters, json["feed"])
        assertEquals(listOf(MINING, BITCOIN, feed.id), rig.ids)
        assertEquals(rig.state.feeds, rig.cached())
        assertEquals(SavedFeedsState.Written(feed, oldId = null), rig.state.written)
        assertEquals(PublishNotice.Kind.FEED_CREATED, rig.saved.notice?.kind)
    }

    @Test
    fun anotherNameKeepsTheFileAndThePlace() = onRig(empty()) { rig ->
        val first = save(rig, rig.newForm("Bitcoin news", "bitcoin"))
        val other = save(rig, rig.newForm("Other", "other"))
        val renamed = save(rig, rig.form(first) { name = "Renamed" })
        assertEquals(first.id, renamed.id)
        assertEquals(listOf("PUT", "PUT", "PUT"), rig.methods)
        assertEquals(listOf(first.id, other.id), rig.ids)
        assertEquals(listOf("Renamed", "Other"), rig.names)
        assertEquals(PublishNotice.Kind.FEED_UPDATED, rig.saved.notice?.kind)
    }

    @Test
    fun anotherConfigIsANewFileAndThenTheOldOneIsDeleted() = onRig { rig ->
        val moved = save(rig, rig.form(feed(MINING)) { add("hashrate") })
        assertNotEquals(MINING, moved.id)
        assertEquals(listOf(url(moved.id), url(MINING, "pub"), url(MINING)), rig.session.writes.map { it.url })
        assertEquals(listOf("PUT", "DELETE", "DELETE"), rig.methods)
        assertEquals(listOf(BITCOIN, moved.id), rig.ids)
        assertEquals(listOf("hashrate", "mining"), moved.config.tags)
        assertEquals("pickaxe", moved.icon)
        assertEquals(SavedFeedsState.Written(moved, oldId = MINING), rig.state.written)
    }

    @Test
    fun nobodyIsToldThatTheOldFileCouldNotBeDeleted() = onRig { rig ->
        rig.session.beforeWrite = { if (it.text == null) throw GrantException.Server(500) }
        val moved = save(rig, rig.form(feed(MINING)) { pickSort("popularity") })
        assertEquals(listOf("PUT", "DELETE"), rig.methods)
        assertEquals(listOf(BITCOIN, moved.id), rig.ids)
        assertEquals(PublishNotice.Kind.FEED_UPDATED, rig.saved.notice?.kind)
    }

    @Test
    fun aWriteThatIsRefusedChangesNothingAndCanBeTriedAgain() = onRig { rig ->
        val before = rig.state
        for (what in listOf("create", "update", "delete")) {
            rig.session.beforeWrite = { throw GrantException.Server(500) }
            val form = if (what == "create") rig.newForm("New", "new") else rig.form(feed(MINING)) { pickSort("popularity") }
            if (what == "delete") form.delete() else form.save()
            runCurrent()
            assertEquals(what, before, rig.state)
            assertEquals(what, before.feeds, rig.cached())
            assertNull(what, rig.saved.notice)
            assertEquals("it stays open", form, rig.saved.form)
            assertNotNull(what, form.error)
            assertFalse(what, form.isWorking)
            rig.saved.closeForm()
        }
        assertEquals("no deletion after a PUT that failed", listOf("PUT", "PUT", "DELETE"), rig.methods)
    }

    /** The first one landed. The same feed is the same file, so nothing is there twice. */
    @Test
    fun anAnswerThatIsLostLeavesTheFormAndTheNextTryWritesTheSameFile() = onRig { rig ->
        rig.session.afterWrite = { throw GrantException.Network() }
        val form = rig.newForm("New", "new")
        form.save()
        runCurrent()
        assertNotNull(form.error)
        assertEquals(listOf(MINING, BITCOIN), rig.ids)
        rig.session.afterWrite = {}
        val feed = save(rig, form)
        assertEquals(listOf(url(feed.id), url(feed.id)), rig.session.writes.map { it.url })
        assertEquals(listOf(MINING, BITCOIN, feed.id), rig.ids)
    }

    @Test
    fun aSecondTapSendsNothingAndNothingClosesTheFormMeanwhile() = onRig { rig ->
        val answer = CompletableDeferred<Unit>()
        rig.session.beforeWrite = { answer.await() }
        val form = rig.form(feed(MINING))
        form.save()
        form.save()
        form.delete()
        runCurrent()
        assertTrue(form.isWorking)
        form.save()
        form.pickSort("popularity")
        form.removeTag("mining")
        rig.saved.closeForm()
        runCurrent()
        assertEquals(form, rig.saved.form)
        assertEquals(listOf("mining") to "recent", form.tags to form.sort)
        assertEquals(1, rig.session.writes.size)
        answer.complete(Unit)
        runCurrent()
        assertNull(rig.saved.form)
        assertEquals(1, rig.session.writes.count { it.text != null })
    }

    @Test
    fun aDeletedFeedIsGoneOnceTheHomeserverSaysSo() = onRig { rig ->
        val answer = CompletableDeferred<Unit>()
        rig.session.beforeWrite = { answer.await() }
        rig.form(feed(MINING)).delete()
        runCurrent()
        assertEquals("nothing goes before the answer", listOf(MINING, BITCOIN), rig.ids)
        answer.complete(Unit)
        runCurrent()
        // The published copy, which there is none of, and the file.
        assertEquals(listOf(SentWrite(url(MINING, "pub"), null), SentWrite(url(MINING), null)), rig.session.writes)
        assertEquals(listOf(BITCOIN), rig.ids)
        assertEquals(rig.state.feeds, rig.cached())
        assertNull(rig.state.written)
        assertEquals(PublishNotice.Kind.FEED_DELETED, rig.saved.notice?.kind)
    }

    // A listing that began before a write

    /** As the homeserver was before the write, which the listing answers with after it. The next one knows of the write. */
    private suspend fun TestScope.overtaken(body: suspend (SavedFeedsRig, letGo: () -> Unit) -> Unit) {
        val rig = SavedFeedsRig(this, disk.root)
        rig.reading.time += 601_000
        val answer = CompletableDeferred<Unit>()
        rig.session.listing = { directory ->
            val before = rig.session.stored.keys.filter { it.startsWith(directory) }
            answer.await()
            before
        }
        rig.saved.onAppear()
        runCurrent()
        body(rig) { answer.complete(Unit) }
        rig.scope.cancel()
    }

    @Test
    fun aListingThatBeganBeforeANewFeedDoesNotTakeItAway() = onRig {
        overtaken { rig, letGo ->
            assertEquals("the stale ones show meanwhile", listOf(MINING, BITCOIN), rig.ids)
            val feed = save(rig, rig.newForm("Late", "late"))
            letGo()
            runCurrent()
            assertEquals(listOf(MINING, BITCOIN, feed.id), rig.ids)
            assertEquals(rig.state.feeds, rig.cached())
        }
    }

    @Test
    fun aListingThatBeganBeforeADeletionDoesNotBringTheFeedBack() = onRig {
        overtaken { rig, letGo ->
            // Its file can still be read, as one just deleted elsewhere can.
            rig.session.text = { FEED_FILES[it.substringAfterLast('/').removeSuffix(".json")] ?: rig.session.stored[it] }
            rig.form(feed(MINING)).delete()
            runCurrent()
            letGo()
            runCurrent()
            assertEquals(listOf(BITCOIN), rig.ids)
            assertEquals(rig.state.feeds, rig.cached())
        }
    }

    /** What there was is not known, and a feed written then is no sign that it is all there is. */
    @Test
    fun aFeedWrittenBeforeTheOthersAreKnownIsNotTakenForAllOfThem() = onRig(empty()) { first ->
        first.reading.cache.removeAll()
        first.reading.cache.activate(Fixtures.VIEWER)
        overtaken { rig, letGo ->
            assertEquals(Phase.LOADING, rig.state.phase)
            val feed = save(rig, rig.newForm("Early", "early"))
            assertEquals(listOf(feed.id), rig.ids)
            assertNull(rig.cached())
            letGo()
            runCurrent()
            assertEquals(listOf(MINING, BITCOIN, feed.id), rig.ids)
            assertEquals(rig.state.feeds, rig.cached())
        }
        val failing = SavedFeedsRig(this, disk.newFolder())
        failing.session.listing = { throw GrantException.Network() }
        failing.saved.onAppear()
        runCurrent()
        val feed = save(failing, failing.newForm("Only", "only"))
        assertEquals(listOf(feed.id), failing.ids)
        assertEquals(Phase.FAILED, failing.state.phase)
        assertNull(failing.cached())
        failing.scope.cancel()
    }

    /** Else the new feed would pass for the only one, or the older list for all there is, until the cache expires. */
    @Test
    fun aFeedWrittenWhileTheCacheIsLookedUpComesOnTopOfWhatIsThere() = onRig { first ->
        assertEquals(listOf(MINING, BITCOIN), first.cached()?.map { it.id })
        val rig = SavedFeedsRig(this, disk.root)
        rig.session.listing = { throw GrantException.Network() }
        rig.disk.isHeld = true
        rig.saved.onAppear()
        runCurrent()
        assertEquals("the lookup waits", 1, rig.disk.heldCount)
        rig.newForm("Early", "early").save()
        runCurrent()
        assertEquals("the homeserver has it", listOf("PUT"), rig.methods)
        rig.disk.release()
        runCurrent()
        val restored = SavedFeedsRig(this, disk.root, rig.session)
        restored.saved.onAppear()
        runCurrent()
        assertEquals("the next process", listOf("Mining", "Bitcoin", "Early"), restored.names)
        assertEquals(restored.state.feeds, rig.state.feeds)
        assertEquals(PublishNotice.Kind.FEED_CREATED, rig.saved.notice?.kind)
        assertNull(rig.saved.form)
        listOf(rig, restored).forEach { it.scope.cancel() }
    }

    @Test
    fun aFeedWrittenBeforeAnythingWasLookedUpComesOnTopToo() = onRig { _ ->
        val rig = SavedFeedsRig(this, disk.root)
        val feed = save(rig, rig.newForm("Early", "early"))
        assertEquals(listOf(MINING, BITCOIN, feed.id), rig.ids)
        rig.saved.onAppear()
        runCurrent()
        assertEquals(listOf(MINING, BITCOIN, feed.id), rig.ids)
        assertEquals(rig.state.feeds, rig.cached())
        rig.scope.cancel()
    }

    @Test
    fun aWriteThatWaitsForTheLookupWhenTheLoginEndsChangesNothing() = onRig {
        val ends = listOf<Pair<String, (SavedFeedsRig) -> Unit>>(
            "session dropped" to { it.holder.drop() },
            "reader closed" to { it.reading.reader.close() },
            "ended" to { it.saved.end() },
        )
        for ((name, end) in ends) {
            val rig = SavedFeedsRig(this, disk.root)
            rig.disk.isHeld = true
            rig.saved.onAppear()
            val form = rig.newForm("Early", "early")
            form.save()
            runCurrent()
            assertEquals(name, listOf("PUT"), rig.methods)
            end(rig)
            rig.disk.release()
            runCurrent()
            assertFalse("$name: nothing hangs", form.isWorking)
            assertEquals(name, SavedFeedsState(), rig.state)
            assertNull(name, rig.saved.notice)
            // From the disk: the first rig still has them in memory.
            val later = SavedFeedsRig(this, disk.root)
            later.reading.cache.activate(Fixtures.VIEWER)
            assertEquals(name, listOf(MINING, BITCOIN), later.cached()?.map { it.id })
            listOf(rig, later).forEach { it.scope.cancel() }
        }
    }

    // One tab for one file

    @Test
    fun theSameConfigTwiceIsOneTab() = onRig(empty()) { rig ->
        val first = save(rig, rig.newForm("One", "same"))
        val second = save(rig, rig.newForm("Two", "same"))
        assertEquals(first.id, second.id)
        assertEquals(listOf("Two"), rig.names)
    }

    @Test
    fun anEditThatBecomesAnotherFeedLeavesOneTab() = onRig(empty()) { rig ->
        val a = save(rig, rig.newForm("A", "a"))
        val b = save(rig, rig.newForm("B", "b"))
        val landed = save(rig, rig.form(b) { removeTag("b"); add("a"); name = "B as A" })
        assertEquals(a.id, landed.id)
        assertEquals(listOf(a.id), rig.ids)
        assertEquals(listOf("B as A"), rig.names)
        assertEquals(listOf("PUT", "PUT", "PUT", "DELETE", "DELETE"), rig.methods)
    }

    // The end of the login

    /** Whatever ends first, an answer that comes then is neither shown, told nor stored, and nothing more is sent. */
    @Test
    fun aWriteThatIsOutWhenTheLoginEndsLeavesNothingBehind() = onRig { first ->
        val ends = listOf<Pair<String, suspend (SavedFeedsRig) -> Unit>>(
            "reader closed" to { it.reading.reader.close() },
            "signed out" to { it.holder.drop(); it.reading.reader.close(); it.saved.end(); it.reading.cache.removeAll() },
        )
        for ((name, end) in ends) {
            val rig = SavedFeedsRig(this, disk.newFolder())
            rig.reading.cache.activate(Fixtures.VIEWER)
            rig.saved.onAppear()
            runCurrent()
            val before = rig.cached()
            val answer = CompletableDeferred<Unit>()
            rig.session.beforeWrite = { answer.await() }
            rig.form(feed(MINING)) { pickSort("popularity") }.save()
            runCurrent()
            end(rig)
            answer.complete(Unit)
            runCurrent()
            assertNull(name, rig.saved.notice)
            assertNull(name, rig.state.written)
            assertEquals(name, 1, rig.session.writes.count { it.text != null })
            if (name == "signed out") {
                assertEquals(name, SavedFeedsState(), rig.state)
                assertNull(name, rig.saved.form)
                rig.saved.edit()
                assertNull("no form opens any more", rig.saved.form)
                rig.reading.cache.activate(Fixtures.VIEWER)
                assertNull(name, rig.cached())
            } else {
                assertEquals(name, listOf(MINING, BITCOIN), rig.ids)
                assertEquals(name, before, rig.cached())
            }
            rig.scope.cancel()
        }
        assertEquals(listOf(MINING, BITCOIN), first.ids)
    }

    /** The holder drops the login first, and the reader is still open. The answer to the last write that is sent comes then. */
    @Test
    fun aWriteThatReturnsAfterTheSessionWasDroppedChangesNothing() = onRig { first ->
        for (what in listOf("create", "update", "delete")) {
            val rig = SavedFeedsRig(this, disk.newFolder())
            rig.saved.onAppear()
            runCurrent()
            val before = rig.state
            val answer = CompletableDeferred<Unit>()
            rig.session.beforeWrite = { if (it.url != url(MINING, "pub")) answer.await() }
            val form = if (what == "create") rig.newForm("New", "new") else rig.form(feed(MINING)) { pickSort("popularity") }
            if (what == "delete") form.delete() else form.save()
            runCurrent()
            val sent = rig.session.writes.size
            rig.holder.drop()
            assertTrue(what, rig.reading.reader.isOpen)
            answer.complete(Unit)
            runCurrent()
            assertFalse("$what: it has returned", form.isWorking)
            assertEquals(what, before, rig.state)
            assertNull(what, rig.saved.notice)
            assertEquals(what, before.feeds, rig.cached())
            assertEquals("$what: nothing more is sent", sent, rig.session.writes.size)
            rig.scope.cancel()
        }
        assertEquals(listOf(MINING, BITCOIN), first.ids)
    }

    @Test
    fun nothingOfAWriteIsPrinted() = onRig { rig ->
        val form = rig.newForm("Secret name", "secrettag")
        val printed = mutableListOf(form.toString(), FeedDraft(name = "Secret name", tags = listOf("secrettag")).toString())
        save(rig, form)
        printed += listOf(rig.state.toString(), rig.state.written.toString(), rig.saved.notice.toString())
        for (text in printed) assertFalse(text, "secret" in text.lowercase())
    }
}

/** Types [tag] and Done. */
internal fun FeedForm.add(tag: String): Boolean {
    tagDraft = tag
    return addTag()
}
