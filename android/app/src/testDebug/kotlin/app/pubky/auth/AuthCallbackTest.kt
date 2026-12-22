package app.pubky.auth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.UUID

/** Debug only: the links are written out with the debug build's scheme, not taken from the constant under test. */
class AuthCallbackTest {
    private val id = "0f9b2b3c-9c0e-4b1b-9a8a-5d0f0e2b7a11"
    private val attempt = UUID.fromString(id)
    private val base = "pubkyapp-debug://auth"

    private fun assertRejected(vararg links: String) = links.forEach { assertNull(it.take(200), AuthCallback.parse(it)) }

    @Test
    fun linksCarryExactlyOneQueryParameter() {
        assertEquals("$base/success?attempt=$id", AuthCallbackLinks.link(AuthCallbackKind.SUCCESS, attempt))
        assertEquals("$base/cancel?attempt=$id", AuthCallbackLinks.link(AuthCallbackKind.CANCEL, attempt))
        assertEquals("$base/error?attempt=$id", AuthCallbackLinks.link(AuthCallbackKind.ERROR, attempt))
    }

    @Test
    fun everyLinkTheAppBuildsParsesBack() {
        fun roundTrip(kind: AuthCallbackKind) = AuthCallback.parse(AuthCallbackLinks.link(kind, attempt))
        assertEquals(AuthCallback.Success(attempt), roundTrip(AuthCallbackKind.SUCCESS))
        assertEquals(AuthCallback.Cancel(attempt), roundTrip(AuthCallbackKind.CANCEL))
        assertEquals(AuthCallback.Error(attempt, RingErrorCode.UNKNOWN), roundTrip(AuthCallbackKind.ERROR))
    }

    @Test
    fun ringsErrorCodeIsMappedAndNoTextOfItsIsKept() {
        fun code(suffix: String): RingErrorCode {
            val callback = AuthCallback.parse("$base/error?attempt=$id$suffix") as AuthCallback.Error
            assertEquals(attempt, callback.attempt)
            assertFalse(callback.toString().contains("free", ignoreCase = true))
            return callback.code
        }
        assertEquals(RingErrorCode.AUTH_FAILED, code("&errorCode=AUTH_FAILED&errorMessage=Free+text%26more%3D1"))
        assertEquals(RingErrorCode.AUTH_ERROR, code("&errorCode=AUTH_ERROR&errorMessage="))
        assertEquals(RingErrorCode.UNKNOWN, code("&errorCode=SIGNUP_FAILED&errorMessage=x"))
        assertEquals(RingErrorCode.UNKNOWN, code("&errorCode=free+text+from+anyone"))
    }

    @Test
    fun rejectsAnotherSchemeHostOrPath() = assertRejected(
        "",
        "pubkyapp://auth/success?attempt=$id",
        "pubkyapp-minified://auth/success?attempt=$id",
        "pubkyring://auth/success?attempt=$id",
        "https://auth/success?attempt=$id",
        "PUBKYAPP-DEBUG://auth/success?attempt=$id",
        " $base/success?attempt=$id",
        "pubkyapp-debug://other/success?attempt=$id",
        "pubkyapp-debug://auth.example/success?attempt=$id",
        "pubkyapp-debug://user@auth/success?attempt=$id",
        "pubkyapp-debug://auth:80/success?attempt=$id",
        "pubkyapp-debug:///success?attempt=$id",
        "$base?attempt=$id",
        "$base/?attempt=$id",
        "$base/approved?attempt=$id",
        "$base/SUCCESS?attempt=$id",
        "$base/success/?attempt=$id",
        "$base//success?attempt=$id",
        "$base/success/../cancel?attempt=$id",
        "$base/%73uccess?attempt=$id",
    )

    @Test
    fun rejectsOpaqueLinks() = assertRejected(
        "pubkyapp-debug:auth/success?attempt=$id",
        "pubkyapp-debug:/auth/success?attempt=$id",
        "pubkyapp-debug:",
        "mailto:auth/success?attempt=$id",
    )

    @Test
    fun rejectsAMissingRepeatedOrMalformedAttempt() = assertRejected(
        "$base/success",
        "$base/success?",
        "$base/success?attempt",
        "$base/success?attempt=",
        "$base/success?Attempt=$id",
        "$base/success?attempt=not-a-uuid",
        "$base/success?attempt=1-1-1-1-1",
        "$base/success?attempt={$id}",
        "$base/success?attempt=$id%20",
        "$base/success?attempt=$id\n",
        "$base/success?attempt=${id.replace("-", "%2D")}",
        "$base/success?attempt=$id=",
        "$base/success?attempt=$id&attempt=$id",
        "$base/error?attempt=$id&attempt=${UUID(0, 1)}&errorCode=AUTH_FAILED",
        "$base/error?errorCode=AUTH_FAILED",
    )

    @Test
    fun rejectsExtraParametersAndFragments() = assertRejected(
        "$base/success?attempt=$id&",
        "$base/success?&attempt=$id",
        "$base/success?attempt=$id&pubky=someone",
        "$base/success?attempt=$id&errorCode=AUTH_FAILED",
        "$base/cancel?attempt=$id&errorMessage=x",
        "$base/success?attempt=$id#fragment",
        "$base/success#?attempt=$id",
        "$base/success?attempt=$id?attempt=$id",
        "$base/error?attempt=$id&errorCode=AUTH_FAILED&errorCode=AUTH_ERROR",
        "$base/error?attempt=$id&errorCode=AUTH_FAILED&next=x",
    )

    @Test
    fun rejectsVeryLongLinks() {
        val error = "$base/error?attempt=$id&errorCode=AUTH_FAILED&errorMessage="
        val longest = error.padEnd(AuthCallback.MAX_LENGTH, 'x')
        assertEquals(AuthCallback.Error(attempt, RingErrorCode.AUTH_FAILED), AuthCallback.parse(longest))
        assertRejected(longest + "x", error + "&".repeat(5_000_000), "$base/success?attempt=" + "0".repeat(5_000_000))
    }
}
