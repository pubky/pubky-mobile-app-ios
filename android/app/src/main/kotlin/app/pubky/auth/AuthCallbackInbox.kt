package app.pubky.auth

import android.content.Intent
import android.os.Bundle
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow

/**
 * Where callbacks wait for the sign-in: [app.pubky.MainActivity] offers every intent it is given, and what parses as an
 * [AuthCallback] is kept, in memory only, until [callbacks] is collected. A callback that starts the app therefore waits
 * for the launch to decide whether a sign-in is pending. Nothing collects yet, so a callback changes nothing.
 *
 * It holds eight. When more arrive before anything collects, the oldest is dropped, so another app sending many can push
 * out Ring's own. That costs navigation only: the sign-in then ends by the user's own cancel or its deadline, and only the
 * relay's approval signs in. The inbox cannot tell which attempt is pending. The sign-in that will know it must filter by
 * attempt before callbacks are buffered here (`docs/android-wallet-contracts.md`, "What the Android app needs", item 5).
 */
class AuthCallbackInbox {
    // Bounded, as any app can send callbacks.
    private val waiting = Channel<AuthCallback>(capacity = 8, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /**
     * Each callback that was not dropped (above), once and in order. For one collector that lives as long as the process, not a screen. It must ignore any
     * callback whose attempt is not the one waiting: they can be old, or made up.
     */
    val callbacks: Flow<AuthCallback> = waiting.receiveAsFlow()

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
        val callback = intent.dataString?.let(AuthCallback::parse) ?: return
        waiting.trySend(callback)
    }
}
