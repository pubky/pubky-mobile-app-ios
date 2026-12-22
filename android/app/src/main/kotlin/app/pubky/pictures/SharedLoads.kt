package app.pubky.pictures

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.joinAll

/**
 * One load per key at a time, shared by everyone who asks while it runs. It belongs to [scope], not to who asked: when
 * they stop waiting (a row scrolled away) it runs on, for the others and for the caches, as iOS's `ImageLoader` does.
 * Nothing is kept once it ends, so the next to ask starts afresh.
 *
 * [stop] ends them all and refuses new ones until [resume].
 */
internal class SharedLoads<K : Any, V>(private val scope: CoroutineScope) {
    private val running = HashMap<K, Deferred<V>>()
    private var isStopped = false

    /** Null when the load was stopped, or none may start. */
    suspend fun load(key: K, block: suspend () -> V): V? {
        val load = synchronized(running) {
            if (isStopped) return null
            running.getOrPut(key) {
                scope.async(start = CoroutineStart.LAZY) {
                    try {
                        block()
                    } finally {
                        synchronized(running) { running.remove(key) }
                    }
                }
            }
        }
        load.start()
        return try {
            load.await()
        } catch (_: CancellationException) {
            currentCoroutineContext().ensureActive()
            null
        }
    }

    /** Returns once nothing runs any more, so nothing that was running can still store what it brings. */
    suspend fun stop() {
        val stopped = synchronized(running) {
            isStopped = true
            running.values.toList()
        }
        stopped.forEach { it.cancel() }
        stopped.joinAll()
        // One that had not started yet does not remove itself.
        synchronized(running) { running.clear() }
    }

    fun resume() = synchronized(running) { isStopped = false }
}
