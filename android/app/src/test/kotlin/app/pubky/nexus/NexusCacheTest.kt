package app.pubky.nexus

import app.pubky.attachments.blobUri
import app.pubky.attachments.legacyFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import java.io.File
import java.security.MessageDigest
import kotlin.time.Duration.Companion.seconds

/**
 * The cache on its own, over real temporary directories: iOS's `NexusCacheBoundsTests` and `NexusCacheAccountTests`,
 * plus what Android adds (an inactive cache, the epoch, a clock set back, corrupt files, an interrupted wipe).
 */
class NexusCacheTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(30)

    @get:Rule
    val folder = TemporaryFolder()

    private val strings = ListSerializer(String.serializer())
    private val text = String.serializer()
    private val ttl = 300.seconds

    /** The injected clock, in epoch milliseconds. */
    private var now = 1_790_000_000_000

    private fun cache(directory: File, memoryLimit: Int = NexusCache.DEFAULT_MEMORY_LIMIT) =
        NexusCache(directory, memoryLimit, now = { now })

    /** A cache on a new directory, active for [VIEWER]. */
    private fun activeCache(memoryLimit: Int = NexusCache.DEFAULT_MEMORY_LIMIT): Pair<NexusCache, File> {
        val directory = folder.newFolder()
        val cache = cache(directory, memoryLimit)
        run { cache.activate(VIEWER) }
        return cache to directory
    }

    private fun <T> run(block: suspend () -> T): T = runBlocking { withTimeout(10_000) { block() } }

    private fun test(block: suspend () -> Unit) = run(block)

    private suspend fun NexusCache.put(key: String, value: List<String>): Boolean = write(key, strings, value, epoch())

    private suspend fun NexusCache.get(key: String): List<String>? = read(key, strings)?.value

    private fun entryFiles(directory: File): List<File> = directory.listFiles()!!.filter { it.name.endsWith(".json") }

    /** About 1 KB once encoded. */
    private fun big(tag: Int): String = "$tag-" + "x".repeat(1000)

    // Fresh, stale, miss

    @Test
    fun anEntryIsFreshForItsLifetimeThenStale() = test {
        val (cache, _) = activeCache()
        assertEquals(LocalFirstRead.Miss, cache.localFirst("k", strings, ttl))

        cache.put("k", listOf("a"))
        now += ttl.inWholeMilliseconds - 1
        assertEquals(LocalFirstRead.Fresh(listOf("a")), cache.localFirst("k", strings, ttl))
        now += 1
        assertEquals(LocalFirstRead.Stale(listOf("a")), cache.localFirst("k", strings, ttl))
    }

    @Test
    fun anEntryStoredAfterTheClockWasSetBackIsStale() = test {
        val (cache, _) = activeCache()
        cache.put("k", listOf("a"))

        now -= 60_000
        assertEquals("its age is unknown: shown, and refreshed", LocalFirstRead.Stale(listOf("a")), cache.localFirst("k", strings, ttl))

        cache.put("k", listOf("b"))
        assertEquals("the refresh is stamped with the clock as it now stands", LocalFirstRead.Fresh(listOf("b")), cache.localFirst("k", strings, ttl))
    }

    // Survival across instances

    @Test
    fun entriesSurviveARelaunchWithTheSameAccount() = test {
        val (cache, directory) = activeCache()
        cache.put("k", listOf("a"))
        val storedAt = now

        now += 1_000
        val relaunched = cache(directory)
        assertNull("nothing is read before the owner check", relaunched.read("k", strings))
        relaunched.activate(VIEWER)

        assertEquals(CacheEntry(listOf("a"), storedAt), relaunched.read("k", strings))
        assertEquals(LocalFirstRead.Fresh(listOf("a")), relaunched.localFirst("k", strings, ttl))
    }

    @Test
    fun anInactiveCacheReadsNothingAndKeepsNothing() = test {
        val directory = folder.newFolder()
        val cache = cache(directory)

        assertFalse(cache.put("k", listOf("a")))
        assertNull(cache.get("k"))
        assertEquals(listOf<File>(), directory.listFiles()!!.toList())
    }

    // Unreadable files

    @Test
    fun aCorruptEntryFileIsAMissAndTheNextWriteReplacesIt() = test {
        val (cache, directory) = activeCache()
        cache.put("k", listOf("a"))
        val file = entryFiles(directory).single()
        file.writeText("{ not json")
        val relaunched = cache(directory).also { it.activate(VIEWER) }

        assertNull(relaunched.get("k"))
        assertTrue(relaunched.put("k", listOf("b")))
        assertEquals(listOf("b"), cache(directory).also { it.activate(VIEWER) }.get("k"))
    }

    @Test
    fun aTruncatedEntryFileIsAMiss() = test {
        val (cache, directory) = activeCache()
        cache.put("k", listOf("a", "b", "c"))
        val file = entryFiles(directory).single()
        file.writeBytes(file.readBytes().copyOf(file.length().toInt() / 2))

        assertNull(cache(directory).also { it.activate(VIEWER) }.get("k"))
    }

    @Test
    fun anEntryOfAnotherShapeIsAMiss() = test {
        val (cache, directory) = activeCache()
        cache.put("k", listOf("a"))
        val file = entryFiles(directory).single()
        suspend fun relaunched() = cache(directory).also { it.activate(VIEWER) }

        file.writeText("""{"stored_at":$now,"value":{"posts":"not a list"}}""")
        assertNull("a value of another shape", relaunched().get("k"))
        file.writeText("""{"stored_at":"$now","value":["a"]}""")
        assertNull("a quoted timestamp", relaunched().get("k"))
        file.writeText("""{"value":["a"]}""")
        assertNull("no timestamp", relaunched().get("k"))
        file.writeText("""["a"]""")
        assertNull("no envelope", relaunched().get("k"))
        file.writeText("")
        assertNull("empty", relaunched().get("k"))
    }

    @Test
    fun aDirectoryInPlaceOfAnEntryFileIsAMissAndItsWriteFailsQuietly() = test {
        val (cache, directory) = activeCache()
        val key = "k"
        File(directory, sha256(key) + ".json").mkdirs()

        assertNull(cache.get(key))
        assertTrue("kept in memory; the file write failed without an exception", cache.put(key, listOf("a")))
        assertEquals(listOf("a"), cache.get(key))
    }

    // Writes

    @Test
    fun anEntryFileIsNamedByTheHashOfItsKeyAndNoTemporaryFileIsLeft() = test {
        val (cache, directory) = activeCache()
        cache.put("timeline:network:recent:all::$VIEWER", listOf("a"))

        assertEquals(
            setOf("owner", sha256("timeline:network:recent:all::$VIEWER") + ".json"),
            directory.list()!!.toSet(),
        )
    }

    @Test
    fun aTemporaryFileAKilledWriteLeftIsNeverReadAndIsCleanedUp() = test {
        val (cache, directory) = activeCache()
        cache.put("k", listOf("old"))
        // A process killed between writing the temporary file and renaming it.
        val leftover = File(directory, sha256("k") + ".json.tmp-0000")
        leftover.writeText("""{"stored_at":$now,"value":["new, half"""")

        val relaunched = cache(directory)
        relaunched.activate(VIEWER)
        assertEquals(listOf("old"), relaunched.get("k"))
        assertFalse(leftover.exists())
    }

    // Owner and format

    @Test
    fun aDifferentAccountWipesTheOldOnesEntries() = test {
        val (cache, directory) = activeCache()
        cache.put("k", listOf("a"))

        cache.activate(OTHER_VIEWER)
        assertNull("memory", cache.get("k"))
        assertNull("disk", cache(directory).also { it.activate(OTHER_VIEWER) }.get("k"))

        cache.put("k", listOf("b"))
        cache.activate(OTHER_VIEWER)
        assertEquals("the new owner keeps what it writes", listOf("b"), cache.get("k"))
    }

    @Test
    fun aSignOutThatWasCutShortIsCaughtWhenAnotherAccountSignsIn() = test {
        val (before, directory) = activeCache()
        before.put("k", listOf("a's browsing"))
        // The process died before removeAll ran; the next launch signs in as someone else.

        val after = cache(directory)
        after.activate(OTHER_VIEWER)
        assertNull(after.get("k"))
        assertEquals(listOf<File>(), entryFiles(directory))
    }

    @Test
    fun filesWithNoRecordedOwnerAreWipedOnActivation() = test {
        val (cache, directory) = activeCache()
        cache.put("k", listOf("a"))
        File(directory, "owner").delete()

        val relaunched = cache(directory)
        relaunched.activate(VIEWER)
        assertNull("nobody can say whose they were, even when it is the same account again", relaunched.get("k"))
    }

    @Test
    fun filesOfAnotherFormatAreWipedOnce() = test {
        val (cache, directory) = activeCache()
        cache.put("k", listOf("a"))
        File(directory, "owner").writeText("$VIEWER\n${NexusCache.FORMAT - 1}")

        val upgraded = cache(directory)
        upgraded.activate(VIEWER)
        assertNull(upgraded.get("k"))
        upgraded.put("k", listOf("b"))

        val next = cache(directory)
        next.activate(VIEWER)
        assertEquals("the format is recorded: the next launch keeps the cache", listOf("b"), next.get("k"))
    }

    @Test
    fun aFieldAddedByALaterBuildIsIgnoredBesideTheValueAndInIt() = test {
        val (cache, directory) = activeCache()
        val pages = OffsetPage.serializer(String.serializer())
        val page = OffsetPage(listOf("a"), returned = 2)
        cache.write("k", pages, page, cache.epoch())
        val file = entryFiles(directory).single()
        file.writeText(file.readText().replaceFirst("{", "{\"later\":[1],").replaceFirst("\"value\":{", "\"value\":{\"later\":{},"))
        assertEquals("both are in the file", 2, file.readText().split("later").size - 1)

        val relaunched = cache(directory).also { it.activate(VIEWER) }
        assertEquals(CacheEntry(page, now), relaunched.read("k", pages))
    }

    /** What an older build finds that was put over a newer one. */
    @Test
    fun filesOfALaterFormatAreWipedToo() = test {
        val (cache, directory) = activeCache()
        cache.put("k", listOf("a"))
        File(directory, "owner").writeText("$VIEWER\n${NexusCache.FORMAT + 1}")

        val older = cache(directory)
        older.activate(VIEWER)
        assertNull(older.get("k"))
        assertEquals("nothing is left of them", 0, entryFiles(directory).size)
    }

    @Test
    fun anInterruptedWipeLeavesNothingReadableUnderTheNextOwner() = test {
        val (cache, directory) = activeCache()
        cache.put("k1", listOf("a"))
        cache.put("k2", listOf("a"))
        // A switch to OTHER_VIEWER killed after its first step: the owner record is gone, one entry file is too.
        File(directory, "owner").delete()
        entryFiles(directory).first().delete()

        for (pubky in listOf(OTHER_VIEWER, VIEWER)) {
            val relaunched = cache(directory)
            relaunched.put("unrelated", listOf("x"))
            relaunched.activate(pubky)
            assertNull(relaunched.get("k1"))
            assertNull(relaunched.get("k2"))
        }
    }

    @Test
    fun aWipeThatCannotFinishLeavesTheCacheInactive() = test {
        // Both an account switch and the same account whose owner record the system purged must wipe.
        for (pubky in listOf(OTHER_VIEWER, VIEWER)) {
            val (cache, directory) = activeCache()
            cache.put("k", listOf("a"))
            if (pubky == VIEWER) File(directory, "owner").delete()
            // Something in the directory that cannot be deleted.
            val stuck = File(directory, "stuck").apply { mkdirs() }
            File(stuck, "file").writeText("x")
            stuck.setWritable(false)
            try {
                assumeFalse("running as a user who can delete anything", File(stuck, "file").delete())

                cache.activate(pubky)
                assertNull(cache.get("k"))
                assertFalse("no owner, so nothing is kept", cache.put("k", listOf("b")))
                assertFalse(File(directory, "owner").exists())
            } finally {
                stuck.setWritable(true)
            }
            cache.activate(pubky)
            assertTrue("the next activation finishes the wipe", cache.put("k", listOf("b")))
            assertEquals(listOf("b"), cache.get("k"))
        }
    }

    @Test
    fun entriesAreDroppedFromMemoryAndDiskWhileTheLoginGoesOn() = test {
        val (cache, directory) = activeCache()
        for (key in listOf("a", "b", "c")) cache.put(key, listOf(key))
        val before = cache.epoch()
        cache.remove(listOf("a", "b", "none"), before)
        assertEquals(listOf(null, null, listOf("c")), listOf("a", "b", "c").map { cache.get(it) })
        assertEquals(1, entryFiles(directory).size)

        cache.endReads()
        cache.remove(listOf("c"), before)
        assertEquals("the next login's", listOf("c"), cache.get("c"))
    }

    @Test
    fun removeAllWipesMemoryAndDiskAndDeactivates() = test {
        val (cache, directory) = activeCache()
        cache.put("k", listOf("a"))

        cache.removeAll()
        assertNull(cache.get("k"))
        assertFalse("nothing is kept until an account is active again", cache.put("k", listOf("b")))
        assertEquals(listOf<String>(), directory.list()!!.toList())
        assertEquals(0 to 0, cache.memoryFootprint())

        cache.activate(VIEWER)
        assertTrue(cache.put("k", listOf("c")))
        assertEquals(listOf("c"), cache.get("k"))
    }

    // Whose blob a file has (iOS `FileTableTests`)

    @Test
    fun onlyFilesOfTheOwnersBlobsAreRecordedUntilTheyAreForgotten() = test {
        val (cache, _) = activeCache()
        val epoch = cache.epoch()
        val mine = legacyFile("F1", blobUri("B1"))
        val sameBlob = legacyFile("F2", mine.src)
        val notMine = listOf(legacyFile("F3", blobUri("B3", OTHER_VIEWER), OTHER_VIEWER), legacyFile("F4", "https://example.com/pub/pubky.app/blobs/B4"))
        cache.recordFiles(notMine + mine + sameBlob, VIEWER, epoch)
        cache.recordFiles(listOf(legacyFile("F5", blobUri("B5"))), owner = null, epoch)
        assertEquals(listOf(mine.src, null, null), (listOf(mine) + notMine).map { cache.blobOf(it.uri, epoch) })
        assertNull("without a viewer", cache.blobOf(legacyFile("F5", "").uri, epoch))

        assertTrue(cache.isBlobUsed(mine.src, setOf(mine.uri), epoch))
        assertFalse("both are going", cache.isBlobUsed(mine.src, setOf(mine.uri, sameBlob.uri), epoch))
        cache.forgetFile(sameBlob.uri, epoch)
        assertFalse(cache.isBlobUsed(mine.src, setOf(mine.uri), epoch))
    }

    @Test
    fun whatIsKnownOfTheFilesOutlivesAMemoryWarningAndNoWipe() = test {
        val (cache, _) = activeCache()
        val file = legacyFile("F1", blobUri("B1"))
        val epoch = cache.epoch()
        cache.recordFiles(listOf(file), VIEWER, epoch)
        cache.trimMemory()
        assertEquals(file.src, cache.blobOf(file.uri, epoch))

        for (end in listOf<suspend () -> Unit>({ cache.removeAll() }, { cache.activate(OTHER_VIEWER) })) {
            cache.activate(VIEWER)
            val before = cache.epoch()
            cache.recordFiles(listOf(file), VIEWER, before)
            end()
            cache.recordFiles(listOf(file), VIEWER, before)
            assertNull(cache.blobOf(file.uri, cache.epoch()))
            assertTrue("nobody can say any more, so it stays", cache.isBlobUsed(blobUri("B2"), emptySet(), before))
        }
    }

    // Late answers

    @Test
    fun aWriteFromBeforeAnAccountChangeOrAWipeIsDropped() = test {
        val (cache, directory) = activeCache()
        val started = cache.epoch()

        cache.activate(VIEWER)
        assertTrue("activating the same account again changes nothing", cache.write("k", strings, listOf("a"), started))

        val beforeSwitch = cache.epoch()
        cache.activate(OTHER_VIEWER)
        assertFalse(cache.write("late", strings, listOf("a's"), beforeSwitch))
        assertNull(cache.get("late"))

        val beforeWipe = cache.epoch()
        cache.removeAll()
        cache.activate(OTHER_VIEWER)
        assertFalse(cache.write("late", strings, listOf("b's"), beforeWipe))
        assertNull(cache.get("late"))

        // The system purged the owner record: the same account's next activation wipes, and that counts too.
        val beforePurge = cache.epoch()
        File(directory, "owner").delete()
        cache.activate(OTHER_VIEWER)
        assertFalse(cache.write("late", strings, listOf("b's"), beforePurge))
        assertEquals(listOf<File>(), entryFiles(directory))
    }

    // The memory layer (iOS NexusCacheBoundsTests)

    @Test
    fun memoryStaysWithinItsBudget() = test {
        val (cache, _) = activeCache(memoryLimit = 10_000)
        for (tag in 0 until 100) cache.write("k$tag", text, big(tag), cache.epoch())

        val (entries, bytes) = cache.memoryFootprint()
        assertTrue("$bytes", bytes <= 10_000)
        assertTrue(entries in 1 until 100)
    }

    @Test
    fun whatMemoryDroppedIsStillServedFromDisk() = test {
        val (cache, _) = activeCache(memoryLimit = 10_000)
        for (tag in 0 until 50) cache.write("k$tag", text, big(tag), cache.epoch())

        assertEquals("dropped from memory, read back from its file", big(0), cache.read("k0", text)?.value)
        assertEquals(big(49), cache.read("k49", text)?.value)
        assertTrue("reading it back does not overrun the budget", cache.memoryFootprint().second <= 10_000)
    }

    @Test
    fun leastRecentlyUsedGoesFirst() = test {
        val (cache, directory) = activeCache(memoryLimit = 6_000)
        for (tag in 0 until 5) cache.write("k$tag", text, big(tag), cache.epoch())
        // Touch k0 so k1 is the oldest, then overrun the budget.
        cache.read("k0", text)
        for (tag in 5 until 8) cache.write("k$tag", text, big(tag), cache.epoch())

        // With the files gone, only what memory kept can answer.
        entryFiles(directory).forEach { it.delete() }
        assertEquals("the entry read most recently stayed", big(0), cache.read("k0", text)?.value)
        assertEquals("and so did the newest", big(7), cache.read("k7", text)?.value)
        assertNull("the least recently used was dropped", cache.read("k1", text))
    }

    @Test
    fun trimmingEmptiesMemoryButNotTheCache() = test {
        val (cache, _) = activeCache()
        cache.write("k", text, big(1), cache.epoch())
        assertEquals(1, cache.memoryFootprint().first)

        cache.trimMemory()
        assertEquals(0 to 0, cache.memoryFootprint())
        assertEquals("the file still answers", big(1), cache.read("k", text)?.value)
    }

    @Test
    fun anEntryBiggerThanTheBudgetIsKeptOnlyOnDisk() = test {
        val (cache, _) = activeCache(memoryLimit = 500)
        cache.write("big", text, big(1), cache.epoch())

        assertEquals(0, cache.memoryFootprint().first)
        assertEquals(big(1), cache.read("big", text)?.value)
    }

    @Test
    fun removingAnEntryFreesItsBytes() = test {
        val (cache, directory) = activeCache()
        cache.write("a", text, big(1), cache.epoch())
        cache.write("b", text, big(2), cache.epoch())
        val before = cache.memoryFootprint().second

        cache.remove("a")
        val (entries, bytes) = cache.memoryFootprint()
        assertEquals(1, entries)
        assertTrue(bytes < before)
        assertNull(cache.read("a", text))
        assertEquals(1, entryFiles(directory).size)
    }

    // Concurrency

    @Test
    fun concurrentReadsAndWritesSeeWholeValues() = test {
        val (cache, directory) = activeCache(memoryLimit = 20_000)
        val values = (0 until 8).map { writer -> List(50) { "$writer-$it" } }

        coroutineScope {
            (0 until 400).map { i ->
                async(Dispatchers.Default) {
                    // Pairs of coroutines on ten keys: the even one writes, the odd one reads.
                    val key = "k${(i / 2) % 10}"
                    if (i % 2 == 0) {
                        cache.put(key, values[i % values.size])
                    } else {
                        val read = cache.get(key)
                        assertTrue("a read sees a whole value or none: $read", read == null || read in values)
                    }
                    cache.put("own$i", listOf("$i"))
                }
            }.awaitAll()
        }

        val relaunched = cache(directory)
        relaunched.activate(VIEWER)
        for (i in 0 until 400) assertEquals(listOf("$i"), relaunched.get("own$i"))
        for (k in 0 until 10) assertTrue(relaunched.get("k$k") in values)
        assertEquals(listOf<File>(), directory.listFiles()!!.filter { ".tmp-" in it.name })
    }

    @Test
    fun aWriteThatCannotBeEncodedIsDroppedAlone() = test {
        val (cache, _) = activeCache()
        val writes = listOf(
            CacheWrite("bad", Double.serializer(), Double.NaN),
            CacheWrite("good", strings, listOf("a")),
        )
        cache.writeAll(writes, cache.epoch())

        assertNull(cache.read("bad", Double.serializer()))
        assertNotNull(cache.get("good"))
    }

    private fun sha256(key: String): String =
        MessageDigest.getInstance("SHA-256").digest(key.encodeToByteArray()).joinToString("") { "%02x".format(it) }

    private companion object {
        const val VIEWER = Fixtures.VIEWER
        const val OTHER_VIEWER = Fixtures.AUTHOR_B
    }
}
