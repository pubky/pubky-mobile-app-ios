package app.pubky.account

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import kotlin.concurrent.thread
import kotlin.coroutines.EmptyCoroutineContext

@OptIn(ExperimentalCoroutinesApi::class)
class MainLikeDispatcherTest {
    /** As `Dispatchers.Main.immediate`, which goes by the thread that asks, and not by whether the main one is busy. */
    @Test
    fun whatAnotherThreadResumesWhileTheMainOneIsBusyWaitsForIt() = runTest {
        val main = MainLikeDispatcher(StandardTestDispatcher(testScheduler))
        val events = mutableListOf<String>()
        val (elsewhere, here) = List(2) { CompletableDeferred<Unit>() }
        var resumedOn: Thread? = null
        backgroundScope.launch(main) {
            elsewhere.await()
            resumedOn = Thread.currentThread()
            events += "from elsewhere"
        }
        backgroundScope.launch(main) {
            here.await()
            events += "in place"
        }
        runCurrent()
        backgroundScope.launch(main) {
            thread { elsewhere.complete(Unit) }.join()
            here.complete(Unit)
            events += "the block's end"
        }
        runCurrent()
        assertEquals(listOf("in place", "the block's end", "from elsewhere"), events)
        assertSame(Thread.currentThread(), resumedOn)
    }

    /** A block that runs the looper itself is still on the main thread afterwards. */
    @Test
    fun aBlockThatRanAnotherInsideItStillResumesInPlace() = runTest {
        val main = MainLikeDispatcher(StandardTestDispatcher(testScheduler))
        val events = mutableListOf<String>()
        val here = CompletableDeferred<Unit>()
        backgroundScope.launch(main) {
            here.await()
            events += "in place"
        }
        runCurrent()
        val outer = Runnable {
            main.dispatch(EmptyCoroutineContext) { events += "inside" }
            runCurrent()
            here.complete(Unit)
            events += "the block's end"
        }
        main.dispatch(EmptyCoroutineContext, outer)
        runCurrent()
        assertEquals(listOf("inside", "in place", "the block's end"), events)
    }
}
