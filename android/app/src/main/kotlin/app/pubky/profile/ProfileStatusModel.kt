package app.pubky.profile

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.pubky.R
import app.pubky.compose.WriteException
import app.pubky.nexus.NexusReader
import app.pubky.nexus.NexusUserDetails
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

/**
 * The status the viewer chose, over what Nexus says: iOS `ProfileStatusModel`. It shows at once and is taken back when it is refused.
 * Once stored it shows until Nexus serves a newer profile than the one it was chosen over, so that a status set on another client since
 * then wins. Both times are Nexus's, so the device's clock plays no part.
 *
 * Part of the login's [OwnProfile]. The writes run in [scope], one after the other in the order they were chosen
 * ([ProfileWrites.update]). Once the login has ended ([NexusReader.isOpen]) nothing here is shown any more, and a late answer changes
 * nothing. On the main thread.
 */
class ProfileStatusModel(
    private val writes: ProfileWrites,
    private val reader: NexusReader,
    private val scope: CoroutineScope,
    private val onFailure: (ProfileFailure) -> Unit,
) {
    /** A status that was stored, and when Nexus had indexed the profile it was chosen over. */
    private class Saved(val status: String, val over: Long)

    /** The status on its way; null when none is. */
    private var pending: String? by mutableStateOf(null)
    private var saved: Saved? by mutableStateOf(null)

    /** Which choice is the last one: an earlier one that is answered later does not end its wait. */
    private var choices = 0

    /** Characters, in UTF-16 units, that a status can have. */
    val maxLength: Int get() = writes.limits.statusLength

    /** The status of the viewer, of whom Nexus last said [details]; empty for none. */
    fun shown(details: NexusUserDetails): String {
        if (reader.isOpen) {
            pending?.let { return it }
            saved?.takeIf { details.indexedAt <= it.over }?.let { return it.status }
        }
        return details.status.orEmpty()
    }

    /** Stores [status], as `profile.json` holds it, chosen while the profile on screen was the one of [indexedAt]. */
    fun set(status: String, indexedAt: Long) {
        if (!reader.isOpen) return
        choices += 1
        val choice = choices
        pending = status
        // Undispatched: it waits for its turn before the next one can.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val failure = try {
                writes.update { it.copy(status = status) }
                null
            } catch (_: ProfileGoneException) {
                R.string.profile_status_failed_gone
            } catch (error: WriteException) {
                if (error is WriteException.NotSignedIn) R.string.profile_status_failed_session else R.string.profile_status_failed
            } finally {
                if (choice == choices) pending = null
            }
            if (failure != null) onFailure(ProfileFailure(failure)) else saved = Saved(status, indexedAt)
        }
    }
}
