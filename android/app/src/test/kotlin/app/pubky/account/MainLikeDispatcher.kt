package app.pubky.account

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Delay
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.test.TestDispatcher
import kotlin.coroutines.CoroutineContext

/**
 * `Dispatchers.Main.immediate` over virtual time: work from elsewhere is queued as on the main thread's looper, and work
 * from that thread runs in place, inside the call that resumed it. `UnconfinedTestDispatcher` queues the second kind.
 */
@OptIn(InternalCoroutinesApi::class)
internal class MainLikeDispatcher(private val looper: TestDispatcher) : CoroutineDispatcher(), Delay by looper {
    /** The thread that runs a block of the looper, while it does. Whoever resumes a coroutine asks, from any thread. */
    @Volatile private var mainThread: Thread? = null

    override fun isDispatchNeeded(context: CoroutineContext): Boolean = mainThread !== Thread.currentThread()

    override fun dispatch(context: CoroutineContext, block: Runnable) = looper.dispatch(context) {
        // Another block of the looper may be running this one, and goes on after it.
        val outer = mainThread
        mainThread = Thread.currentThread()
        try {
            block.run()
        } finally {
            mainThread = outer
        }
    }
}
