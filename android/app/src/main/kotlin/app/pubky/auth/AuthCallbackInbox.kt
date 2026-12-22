package app.pubky.auth

import android.content.Intent
import android.os.Bundle
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import java.util.UUID

/**
 * Where callbacks wait for the sign-in: [app.pubky.MainActivity] offers every intent it is given, and what parses as an
 * [AuthCallback] may be kept, in memory only, until [callbacks] is collected. Any app can send callbacks, so what is kept
 * depends on what [setPending] last said:
 *
 * - Nothing yet (a cold start): the launch has not decided whether a sign-in is pending. The first [CAPACITY] different
 *   callbacks wait for it and [callbacks] gives none. The first, not the last, because the one that started the app is
 *   Ring's. A flood that began before Ring's callback can still keep it out; that costs navigation only, as the sign-in
 *   then ends by the user's own cancel or its deadline.
 * - A pending attempt: only that attempt's callbacks, so no other app can push them out.
 * - No pending attempt: every callback is stale and they all mean the same, so one is kept.
 */
class AuthCallbackInbox {
    private val lock = Any()
    private val waiting = ArrayDeque<AuthCallback>()
    private var decided = false
    private var pending: UUID? = null
    private val changed = Channel<Unit>(Channel.CONFLATED)

    /** Each callback kept, once and in order. For one collector that lives as long as the process, not a screen. */
    val callbacks: Flow<AuthCallback> = flow {
        while (true) {
            val next = synchronized(lock) { if (decided) waiting.removeFirstOrNull() else null }
            if (next != null) emit(next) else changed.receive()
        }
    }

    /** The sign-in callbacks are now for, or null for none. What is waiting and would not be kept now is dropped. */
    fun setPending(attempt: UUID?) {
        synchronized(lock) {
            decided = true
            pending = attempt
            val kept = waiting.toList()
            waiting.clear()
            kept.filter(::admits).forEach(waiting::add)
        }
        changed.trySend(Unit)
    }

    /** As in a new process. For tests, which share one, and only while nothing collects [callbacks]. */
    internal fun startAnew() = synchronized(lock) {
        waiting.clear()
        decided = false
        pending = null
    }

    /**
     * The intent an activity was created with. A recreated activity ([savedInstanceState] is set: a rotation, or a return
     * after the process was killed) still has the intent it first started with, and so has one relaunched from Recents;
     * neither is a new callback.
     */
    fun onCreate(intent: Intent, savedInstanceState: Bundle?) {
        if (savedInstanceState != null) return
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        offer(intent)
    }

    /** An intent delivered to the running activity: always a new one. */
    fun onNewIntent(intent: Intent) = offer(intent)

    private fun offer(intent: Intent) {
        if (intent.action != Intent.ACTION_VIEW) return
        offer(intent.dataString?.let(AuthCallback::parse) ?: return)
    }

    internal fun offer(callback: AuthCallback) {
        synchronized(lock) { if (admits(callback)) waiting.add(callback) }
        changed.trySend(Unit)
    }

    /** Under [lock]. A repeat of one that waits says nothing new, so an attempt's own callbacks never fill the inbox. */
    private fun admits(callback: AuthCallback): Boolean = when {
        callback in waiting -> false
        !decided -> waiting.size < CAPACITY
        pending == null -> waiting.isEmpty()
        else -> callback.attempt == pending
    }

    companion object {
        const val CAPACITY = 8
    }
}
