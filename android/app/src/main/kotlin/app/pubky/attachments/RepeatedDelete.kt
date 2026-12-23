package app.pubky.attachments

import app.pubky.rustadapter.GrantException
import app.pubky.session.NotSignedInException
import app.pubky.session.SessionHolder
import app.pubky.session.SessionLogin
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.milliseconds

/** Web `DELETE_IDEMPOTENT_MAX_ATTEMPTS` and `DELETE_IDEMPOTENT_RETRY_DELAY_MS`. */
private const val DELETE_ATTEMPTS = 3
private val DELETE_PAUSE = 500.milliseconds

/**
 * Deletes the file at [url] as [login], best effort: iOS `MediaWriteService.deleteIdempotent`. Up to [DELETE_ATTEMPTS] requests,
 * [DELETE_PAUSE] times the attempt apart, each only while [isWanted] and the login goes on. Whether the file is gone, as it also is when the
 * homeserver has none.
 */
internal suspend fun SessionHolder.deleteRepeatedly(login: SessionLogin, url: String, isWanted: () -> Boolean = { true }): Boolean {
    for (attempt in 1..DELETE_ATTEMPTS) {
        if (!isWanted()) return false
        try {
            perform(login) { it.delete(url) }
            return true
        } catch (_: GrantException.NotFound) {
            return true
        } catch (_: NotSignedInException) {
            return false
        } catch (_: GrantException) {
            if (attempt < DELETE_ATTEMPTS) delay(DELETE_PAUSE * attempt)
        }
    }
    return false
}
