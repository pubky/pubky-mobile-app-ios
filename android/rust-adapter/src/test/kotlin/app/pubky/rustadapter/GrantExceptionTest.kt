package app.pubky.rustadapter

import app.pubky.rustadapter.ffi.AppException
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test
import java.nio.charset.MalformedInputException

class GrantExceptionTest {
    @Test
    fun everyCrateErrorHasItsOwnCase() {
        val cases = mapOf(
            AppException.Network() to GrantException.Network::class,
            AppException.RecordUnresolved() to GrantException.RecordUnresolved::class,
            AppException.HomeserverUnreachable() to GrantException.HomeserverUnreachable::class,
            AppException.Unauthorized() to GrantException.Unauthorized::class,
            AppException.AuthRejected() to GrantException.AuthRejected::class,
            AppException.Forbidden() to GrantException.Forbidden::class,
            AppException.NotFound() to GrantException.NotFound::class,
            AppException.RateLimited() to GrantException.RateLimited::class,
            AppException.Server(507u) to GrantException.Server::class,
            AppException.Validation("Invalid input") to GrantException.Invalid::class,
            AppException.Cancelled() to GrantException.Cancelled::class,
            RustObjectClosedException("GrantFlow") to GrantException.Closed::class,
            MalformedInputException(1) to GrantException.Invalid::class,
            IllegalStateException("anything else") to GrantException.Network::class,
        )
        for ((error, expected) in cases) assertEquals(expected, grantException(error)::class)
        assertEquals(507, (grantException(AppException.Server(507u)) as GrantException.Server).status)
    }

    @Test
    fun noTextOrCauseCrosses() {
        val error = IllegalStateException("SECRET", RuntimeException("SECRET")).apply { addSuppressed(Exception("SECRET")) }
        val mapped = assertThrows(GrantException::class.java) { grantCall { throw error } }
        assertNull(mapped.message)
        assertNull(mapped.cause)
        assertEquals(0, mapped.suppressed.size)
    }

    @Test
    fun theCallersCancellationIsNotAFailure() {
        val cancelled = CancellationException("cancelled")
        assertSame(cancelled, assertThrows(CancellationException::class.java) { grantCall { throw cancelled } })
    }
}
