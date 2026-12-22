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
    private var onMainThread = false

    override fun isDispatchNeeded(context: CoroutineContext): Boolean = !onMainThread

    override fun dispatch(context: CoroutineContext, block: Runnable) = looper.dispatch(context) {
        onMainThread = true
        try {
            block.run()
        } finally {
            onMainThread = false
        }
    }
}
