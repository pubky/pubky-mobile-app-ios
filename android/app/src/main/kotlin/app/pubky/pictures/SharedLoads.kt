package app.pubky.pictures

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async

/**
 * One load per key at a time, shared by everyone who asks while it runs. It belongs to [scope], not to who asked: when
 * they stop waiting (a row scrolled away) it runs on, for the others and for the caches, as iOS's `ImageLoader` does.
 * Nothing is kept once it ends, so the next to ask starts afresh.
 */
internal class SharedLoads<K : Any, V>(private val scope: CoroutineScope) {
    private val running = HashMap<K, Deferred<V>>()

    suspend fun load(key: K, block: suspend () -> V): V {
        val load = synchronized(running) {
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
        return load.await()
    }
}
