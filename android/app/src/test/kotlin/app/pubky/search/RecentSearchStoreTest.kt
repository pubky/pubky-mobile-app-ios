package app.pubky.search

import app.pubky.nexus.NexusPolicy
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** What was searched for, kept for each account as iOS's `recentSearches.<pubky>`. */
@OptIn(ExperimentalCoroutinesApi::class)
class RecentSearchStoreTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val directory get() = folder.root.resolve("recent-searches")

    private fun TestScope.store() = RecentSearchStore(directory, StandardTestDispatcher(testScheduler))

    private suspend fun RecentSearchStore.saved(pubky: String): List<String> = of(pubky).also { it.load() }.terms.value

    @Test
    fun eachAccountHasItsOwnWhichOutliveTheProcess() = runTest {
        val store = store()
        val ada = store.of("ada")
        // Before anything was read: what is on the device is not lost to it.
        ada.remember("Bit")
        store.of("ada").remember("#keys")
        store.of("bo").remember("bo's")
        assertEquals(listOf("#keys", "Bit"), store().saved("ada"))
        assertEquals(listOf("bo's"), store().saved("bo"))
        store().of("ada").clear()
        assertEquals(emptyList<String>() to listOf("bo's"), store().saved("ada") to store().saved("bo"))
    }

    @Test
    fun onlyTheLastFewAreKept() = runTest {
        val searches = RecentSearches()
        (1..10).forEach { searches.remember("search $it") }
        searches.remember("SEARCH 9")
        assertEquals(listOf("SEARCH 9", "search 10") + (8 downTo 3).map { "search $it" }, searches.terms.value)
        assertEquals(NexusPolicy.RECENT_SEARCHES, searches.terms.value.size)
    }

    @Test
    fun aSignOutRemovesEverybodysAndTheEndedLoginWritesNothingMore() = runTest {
        val store = store()
        val ended = store.of("ada")
        ended.remember("one")
        store.of("bo").remember("two")
        store.removeAll()
        ended.remember("late")
        assertTrue("${directory.list()?.toList()}", directory.list().isNullOrEmpty())
        store.of("ada").remember("next login")
        assertEquals(listOf("next login"), store().saved("ada"))
    }

    @Test
    fun aFieldAddedByALaterBuildIsIgnored() = runTest {
        store().of("ada").remember("one")
        val file = checkNotNull(directory.listFiles()).single()
        file.writeText(file.readText().replaceFirst("{", "{\"later\":[1],"))
        assertEquals(listOf("one"), store().saved("ada"))
    }

    @Test
    fun aDamagedFileOrAnotherAccountsCountsAsNone() = runTest {
        store().of("ada").remember("one")
        val file = checkNotNull(directory.listFiles()).single()
        val text = file.readText()
        for (damaged in listOf("{", "[]", text.replace("ada", "bo"), text.replace("\"one\"", "1"))) {
            file.writeText(damaged)
            assertEquals(damaged, emptyList<String>(), store().saved("ada"))
        }
    }
}
