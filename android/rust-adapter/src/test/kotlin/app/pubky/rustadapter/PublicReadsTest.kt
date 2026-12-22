package app.pubky.rustadapter

import app.pubky.rustadapter.ffi.AppException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The crate's errors map to [PublicReadException] as the iPhone app maps them to `PublicReadError`. */
class PublicReadsTest {
    @Test
    fun onlyA404IsNotFound() {
        assertTrue(publicReadException(AppException.NotFound()) is PublicReadException.NotFound)
    }

    @Test
    fun statusesKeepTheirCode() {
        val cases = mapOf(
            AppException.Server(500u) to 500,
            AppException.Server(418u) to 418,
            AppException.Unauthorized() to 401,
            AppException.Forbidden() to 403,
            AppException.RateLimited() to 429,
        )
        for ((error, code) in cases) {
            val mapped = publicReadException(error)
            assertTrue(mapped is PublicReadException.Status)
            assertEquals(code, (mapped as PublicReadException.Status).code)
        }
    }

    @Test
    fun aRefusedAddressIsInvalid() {
        assertTrue(publicReadException(AppException.Validation("Invalid input")) is PublicReadException.Invalid)
    }

    @Test
    fun noAnswerIsUnreachable() {
        for (error in listOf(AppException.Network(), AppException.AuthRejected(), AppException.Cancelled())) {
            assertTrue(publicReadException(error) is PublicReadException.Unreachable)
        }
    }

    @Test
    fun aMissingRecordAndASilentHomeserverAreToldApart() {
        assertTrue(publicReadException(AppException.RecordUnresolved()) is PublicReadException.RecordUnresolved)
        assertTrue(publicReadException(AppException.HomeserverUnreachable()) is PublicReadException.HomeserverUnreachable)
    }
}
