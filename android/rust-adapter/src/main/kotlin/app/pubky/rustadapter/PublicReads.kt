package app.pubky.rustadapter

import app.pubky.rustadapter.ffi.AppException
import app.pubky.rustadapter.ffi.publicGet
import app.pubky.rustadapter.ffi.publicList

/**
 * Why a public read failed. The iPhone app's `PublicReadError` (`PubkyApp/SDK/PubkySDKClient.swift`), mapped from the
 * crate's errors the same way.
 */
sealed class PublicReadException : Exception() {
    /** The homeserver answered 404, and nothing else. */
    class NotFound : PublicReadException()

    /** Any other HTTP status. */
    class Status(val code: Int) : PublicReadException()

    /** No answer, and the crate cannot say more: a body read, or it is not yet initialised ([PubkyCore.initialize]). */
    class Unreachable : PublicReadException()

    /** No usable discovery record for the user or the homeserver, or nobody answered the lookup. Never [NotFound]. */
    class RecordUnresolved : PublicReadException()

    /** The homeserver was found and did not answer. */
    class HomeserverUnreachable : PublicReadException()

    /** The address or key was refused before any request. */
    class Invalid : PublicReadException()
}

/**
 * The crate's public reads (`rust/pubky-app-specs-ffi/src/public_read.rs`), which need no session. They run on the
 * crate's runtime and cannot be cancelled once started: a cancelled caller still waits for the read to end.
 */
class PublicReads {
    /** A public `pubky://…/pub/…` file: its UTF-8 text, or `base64:` and the bytes for anything else. */
    suspend fun get(url: String): String =
        try {
            publicGet(url)
        } catch (error: AppException) {
            throw publicReadException(error)
        }

    /** A public `pubky://…/pub/…/` directory's default page, as `pubky://` URLs in the homeserver's order. */
    suspend fun list(url: String): List<String> =
        try {
            publicList(url)
        } catch (error: AppException) {
            throw publicReadException(error)
        }
}

internal fun publicReadException(error: AppException): PublicReadException =
    when (error) {
        is AppException.NotFound -> PublicReadException.NotFound()
        is AppException.Server -> PublicReadException.Status(error.status.toInt())
        is AppException.Unauthorized -> PublicReadException.Status(401)
        is AppException.Forbidden -> PublicReadException.Status(403)
        is AppException.RateLimited -> PublicReadException.Status(429)
        is AppException.Validation -> PublicReadException.Invalid()
        is AppException.RecordUnresolved -> PublicReadException.RecordUnresolved()
        is AppException.HomeserverUnreachable -> PublicReadException.HomeserverUnreachable()
        is AppException.Network, is AppException.AuthRejected, is AppException.Cancelled ->
            PublicReadException.Unreachable()
    }
