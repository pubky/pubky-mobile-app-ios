package app.pubky.pictures

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SharedLoadsTest {
    @Test
    fun thoseWhoAskForTheSameThingAtOnceShareOneLoadAndOthersDoNot() = runTest {
        val loads = SharedLoads<String, String>(backgroundScope)
        val gate = CompletableDeferred<Unit>()
        val started = mutableListOf<String>()
        suspend fun ask(key: String) = loads.load(key) {
            started += key
            gate.await()
            "loaded $key"
        }
        val asked = listOf("a", "a", "b", "a").map { async { ask(it) } }
        runCurrent()
        assertEquals(listOf("a", "b"), started)
        gate.complete(Unit)
        assertEquals(listOf("loaded a", "loaded a", "loaded b", "loaded a"), asked.map { it.await() })
    }

    @Test
    fun aLoadRunsOnWhenWhoAskedLeavesAndTheNextToAskJoinsIt() = runTest {
        val loads = SharedLoads<String, String>(backgroundScope)
        val gate = CompletableDeferred<Unit>()
        var started = 0
        val block: suspend () -> String = {
            started += 1
            gate.await()
            "loaded"
        }
        val left = launch { loads.load("a", block) }
        runCurrent()
        left.cancel()
        runCurrent()
        assertTrue(left.isCancelled)
        val next = async { loads.load("a", block) }
        runCurrent()
        gate.complete(Unit)
        assertEquals("loaded", next.await())
        assertEquals(1, started)
    }

    @Test
    fun aFailureIsNotRememberedAndTheNextToAskTriesAgain() = runTest {
        val loads = SharedLoads<String, String?>(backgroundScope)
        val answers = ArrayDeque(listOf(null, "loaded"))
        assertEquals(null, loads.load("a") { answers.removeFirst() })
        assertEquals("loaded", loads.load("a") { answers.removeFirst() })
    }
}
