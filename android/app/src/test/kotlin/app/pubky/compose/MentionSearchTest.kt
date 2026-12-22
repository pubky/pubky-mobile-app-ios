package app.pubky.compose

import app.pubky.nexus.CrateRulesV1MediaNames
import app.pubky.nexus.Fixtures
import app.pubky.nexus.NexusCache
import app.pubky.nexus.NexusClient
import app.pubky.nexus.NexusConfiguration
import app.pubky.nexus.NexusEndpoints
import app.pubky.nexus.NexusHttpRequest
import app.pubky.nexus.NexusHttpResponse
import app.pubky.nexus.NexusReader
import app.pubky.nexus.NexusRepository
import app.pubky.nexus.NexusTransport
import app.pubky.nexus.bodyStrings
import app.pubky.nexus.jsonString
import app.pubky.nexus.ok
import app.pubky.nexus.path
import app.pubky.nexus.query
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.net.URLDecoder

/** iOS `MentionSearchModelTests`, on the test's clock. */
@OptIn(ExperimentalCoroutinesApi::class)
class MentionSearchTest {
    @get:Rule
    val disk = TemporaryFolder()

    /** Who is found, by what was searched for; null is a server that cannot be reached. */
    private val byName = mutableMapOf<String, List<String>?>()
    private val byId = mutableMapOf<String, List<String>?>()
    private val searches = mutableListOf<String>()

    /** An answer to this waits until it is complete. */
    private val gates = mutableMapOf<String, CompletableDeferred<Unit>>()

    private val nexus = object : NexusTransport {
        override suspend fun execute(request: NexusHttpRequest): NexusHttpResponse {
            if (request.path.endsWith("/by_ids")) return ok(request.bodyStrings("user_ids").joinToString(",", "[", "]") { Fixtures.userJson(it, "Name $it") })
            assertEquals("limit=10", request.query)
            val (kind, typed) = request.path.removePrefix("/v1/search/users/").split('/')
            val prefix = URLDecoder.decode(typed, "UTF-8")
            searches += "$kind $prefix"
            gates[prefix]?.await()
            val found = (if (kind == "by_name") byName else byId).getOrDefault(prefix, emptyList()) ?: throw IOException("no route to host")
            return ok(found.joinToString(",", "[", "]", transform = ::jsonString))
        }
    }

    private lateinit var search: MentionSearch
    private lateinit var reader: NexusReader

    private fun searching(body: suspend TestScope.() -> Unit) = runTest {
        val io = StandardTestDispatcher(testScheduler)
        val cache = NexusCache(disk.root, ioDispatcher = io)
        reader = NexusReader(VIEWER, NexusRepository(NexusClient(nexus, io), NexusEndpoints(NexusConfiguration.PRODUCTION), CrateRulesV1MediaNames, cache))
        search = MentionSearch(reader, backgroundScope)
        body()
    }

    private fun type(text: String, caret: Int = text.length) = search.update(text, caret)

    /** Until every search that can finish has. */
    private fun TestScope.settle() {
        advanceTimeBy(MentionRules.DEBOUNCE_MILLIS + 1)
        runCurrent()
    }

    private val found get() = search.suggestions.map { it.id }

    @Test
    fun aTailThatIsANameAndAnIdIsSearchedAsBoth() = searching {
        byName["john pubkyabc"] = listOf("b", "a")
        byId["abc"] = listOf("a", "c")
        type("Hello @john pubkyabc")
        settle()
        assertEquals(setOf("by_name john pubkyabc", "by_id abc"), searches.toSet())
        assertEquals("names first, each once, in Nexus's order", listOf("b", "a", "c"), found)
        assertEquals("Name b", search.suggestions.first().name)
    }

    @Test
    fun atMostTenAreShownTheViewerAmongThem() = searching {
        byName["pubkyabc"] = listOf(VIEWER) + (1..9).map { "n$it" }
        byId["abc"] = (1..9).map { "i$it" }
        type("@pubkyabc")
        settle()
        assertEquals(byName["pubkyabc"], found)
    }

    @Test
    fun onlyTheLastOfWhatIsTypedQuicklyIsSearchedFor() = searching {
        byName["john"] = listOf("a")
        for (text in listOf("@jo", "@joh", "@john")) {
            type(text)
            advanceTimeBy(200)
        }
        type("@john")
        assertEquals("the same again does not start the wait again", emptyList<String>(), searches)
        advanceTimeBy(51)
        runCurrent()
        assertEquals(listOf("by_name john"), searches)
        assertEquals(listOf("a"), found)
    }

    @Test
    fun anAnswerToOlderTextIsDropped() = searching {
        byName["jo"] = listOf("old")
        byName["joh"] = listOf("new")
        val gate = CompletableDeferred<Unit>()
        gates["jo"] = gate
        type("@jo")
        settle()
        type("@joh")
        settle()
        assertEquals(listOf("new"), found)
        gate.complete(Unit)
        settle()
        assertEquals(listOf("new"), found)
    }

    @Test
    fun whatWasFoundStaysUntilTheNextAnswerAndGoesAtOnceWithTheMention() = searching {
        byName["jo"] = listOf("a")
        type("@jo")
        settle()
        type("@joh")
        assertEquals(listOf("a"), found)
        settle()
        assertEquals(emptyList<String>(), found)

        type("@jo")
        settle()
        assertEquals(listOf("a"), found)
        type("@jo", caret = 1)
        assertEquals(emptyList<String>(), found)
    }

    @Test
    fun aNameNobodyHasIsNotSearchedForAgainWhileMoreIsTyped() = searching {
        byId["zzz"] = listOf("a")
        for (text in listOf("@pubkyz", "@pubkyzz", "@pubkyzzz")) {
            type(text)
            settle()
        }
        assertEquals("its id is still", listOf("by_name pubkyz", "by_id zzz"), searches)
        assertEquals(listOf("a"), found)
        type("@pubkyzz")
        settle()
        assertEquals("but it is after a backspace", "by_name pubkyzz", searches.last())
    }

    @Test
    fun aSearchThatFailsFindsNobodyAndIsAskedAgain() = searching {
        byName["pubkyabc"] = null
        byId["abc"] = listOf("a")
        type("@pubkyabc")
        settle()
        assertEquals(listOf("a"), found)
        type("@pubkyabcd")
        settle()
        assertEquals("by_name pubkyabcd", searches.first { it.endsWith("abcd") })
        assertEquals(emptyList<String>(), found)
    }

    @Test
    fun dismissedItStaysClosedUntilSomethingIsTyped() = searching {
        byName["jo"] = listOf("a")
        byName["joh"] = listOf("b")
        type("@jo")
        search.dismiss()
        type("@jo")
        settle()
        assertEquals(emptyList<String>(), searches + found)
        type("@joh")
        settle()
        assertEquals(listOf("b"), found)
    }

    @Test
    fun nothingIsFoundOnceTheLoginHasEnded() = searching {
        byName["jo"] = listOf("a")
        gates["jo"] = CompletableDeferred()
        type("@jo")
        settle()
        reader.close()
        gates.getValue("jo").complete(Unit)
        settle()
        assertEquals(emptyList<String>(), found)
    }
}
