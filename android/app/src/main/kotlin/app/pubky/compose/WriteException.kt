package app.pubky.compose

import app.pubky.rustadapter.GrantException

/** Why nothing, or not all, was written, by what the user can do about it: iOS `SocialWriteError` and `ComposeFailure`. */
sealed class WriteException : Exception() {
    /** The login the write was for has ended, or its grant was refused: sign in again. */
    class NotSignedIn : WriteException()

    /** The post itself is refused, by the specs or by the session: sending it again changes nothing. */
    class Rejected : WriteException()

    /** The homeserver has no room left for this user (a 507). */
    class StorageFull : WriteException()

    /**
     * Anything else: try again. The write may have been stored and only its answer lost, so what is sent again must be the
     * same [PreparedPost]. [status] is the homeserver's answer, when there was one and it was final.
     */
    class TryAgain(val status: Int? = null) : WriteException()
}

/** As on iOS, a 401 the session may recover from is no lost session: it is worth another try. */
internal fun writeException(error: GrantException): WriteException = when (error) {
    is GrantException.AuthRejected, is GrantException.Closed -> WriteException.NotSignedIn()
    is GrantException.Invalid -> WriteException.Rejected()
    is GrantException.Forbidden -> WriteException.TryAgain(403)
    is GrantException.NotFound -> WriteException.TryAgain(404)
    is GrantException.RateLimited -> WriteException.TryAgain(429)
    is GrantException.Server -> if (error.status == 507) WriteException.StorageFull() else WriteException.TryAgain(error.status)
    is GrantException.Network, is GrantException.RecordUnresolved, is GrantException.HomeserverUnreachable,
    is GrantException.Unauthorized, is GrantException.Cancelled,
    -> WriteException.TryAgain()
}
