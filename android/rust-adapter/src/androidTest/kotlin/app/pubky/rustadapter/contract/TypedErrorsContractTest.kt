package app.pubky.rustadapter.contract

import androidx.test.ext.junit.runners.AndroidJUnit4
import app.pubky.rustadapter.contract.ContractFixtures.AUTHOR
import app.pubky.rustadapter.contract.ContractFixtures.assertSpecsValidation
import app.pubky.rustadapter.ffi.AppException
import app.pubky.rustadapter.ffi.FfiConverterTypeAppError
import app.pubky.rustadapter.ffi.FfiConverterTypeSpecsError
import app.pubky.rustadapter.ffi.SpecsException
import app.pubky.rustadapter.ffi.publicGet
import app.pubky.rustadapter.ffi.routeReport
import app.pubky.rustadapter.ffi.v1BookmarkTarget
import app.pubky.rustadapter.ffi.v1CreateMigration
import app.pubky.rustadapter.ffi.v1CreatePost
import app.pubky.rustadapter.ffi.v1EditPost
import app.pubky.rustadapter.ffi.v1ParseUri
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer

/**
 * The crate's two error enums, `SpecsError` (`src/lib.rs`) and `AppError` (`src/auth.rs`), as the generated Kotlin
 * exceptions `SpecsException` and `AppException`: a refused input arrives as its own variant with its fields as Rust
 * set them, never as UniFFI's `InternalException` (a panic) or a plain `RuntimeException`. In CI this runs in the debug
 * test APK and again with R8 over the whole test APK.
 *
 * The crate is loaded but not initialised, as in `BindingLifetimeTest`: its TLS gate stays closed and nothing here
 * reaches a network. That leaves `AppError::Validation` (refused before the gate) and `AppError::Network` (the closed
 * gate) as the variants Rust can raise here. The others (`Unauthorized`, `AuthRejected`, `Forbidden`, `NotFound`,
 * `RateLimited`, `Server { status }`, `Cancelled`, `RecordUnresolved`, `HomeserverUnreachable`) need a network, a
 * homeserver or a session; for those, the bindings' reader is fed
 * the bytes Rust writes for each variant (a big-endian `i32`, 1-based in declaration order, then the fields) and must
 * give the right class and field. That checks the Kotlin side only, against the Rust declaration read by hand.
 */
@RunWith(AndroidJUnit4::class)
class TypedErrorsContractTest {
    @Test
    fun specsErrorsArriveAsTheirVariantWithTheirMessage() {
        val refusals = listOf<Pair<String, () -> Any?>>(
            "Validation Error: the string is not 52 ASCII characters" to {
                v1CreatePost("not-a-pubky", "x", "note", null, null, emptyList(), null)
            },
            "Validation Error: Invalid content kind: nope" to {
                v1CreatePost(AUTHOR, "x", "nope", null, null, emptyList(), null)
            },
            "Validation Error: Post must have content, an embed, or attachments" to {
                v1CreatePost(AUTHOR, " \n ", "note", null, null, emptyList(), null)
            },
            "Validation Error: Invalid post JSON: EOF while parsing an object at line 1 column 1" to {
                v1EditPost(AUTHOR, "0035Q4D3H1SF0", "0035Q4D3H1SF0", "{", "x")
            },
            "Validation Error: Not a canonical pubky URI: garbage" to { v1ParseUri("garbage") },
            "Validation Error: Invalid bookmark JSON: missing field `created_at` at line 1 column 2" to {
                v1BookmarkTarget("nope", "{}")
            },
            "Validation Error: the string is not 52 ASCII characters" to { v1CreateMigration("nope") },
        )
        for ((message, call) in refusals) {
            try {
                val value = call()
                fail("expected SpecsException.Validation($message), got $value")
            } catch (error: SpecsException) {
                assertTrue(message, error is SpecsException.Validation)
                assertEquals(message, error.message)
            }
        }
    }

    @Test
    fun anAppValidationErrorKeepsItsMessage() = runBlocking {
        try {
            routeReport("not-a-key")
            fail("a bad key was accepted")
        } catch (error: AppException) {
            // `route_report` parses the key before it reaches the TLS gate.
            assertTrue("${error::class}", error is AppException.Validation)
            assertEquals("Invalid input", error.message)
        }
    }

    @Test
    fun theClosedGateIsATypedNetworkError() = runBlocking {
        try {
            publicGet("pubky://$AUTHOR/pub/social/v1/profile.json")
            fail("a read ran before the crate was initialised")
        } catch (error: AppException) {
            assertTrue("${error::class}", error is AppException.Network)
        }
    }

    @Test
    fun everyAppErrorVariantReadsAsItsOwnClass() {
        assertTrue(readAppError(variant(1)) is AppException.Network)
        assertTrue(readAppError(variant(2)) is AppException.Unauthorized)
        assertTrue(readAppError(variant(3)) is AppException.AuthRejected)
        assertTrue(readAppError(variant(4)) is AppException.Forbidden)
        assertTrue(readAppError(variant(5)) is AppException.NotFound)
        assertTrue(readAppError(variant(6)) is AppException.RateLimited)
        // Server { status: u16 }: 65 535 must not come back negative or truncated.
        for (status in listOf(503, 65_535)) {
            val server = readAppError(variant(7) + byteArrayOf((status shr 8).toByte(), status.toByte()))
            assertEquals(status.toUShort(), (server as AppException.Server).status)
        }
        val message = "Ünïcode 🚀"
        val validation = readAppError(variant(8) + utf8Field(message))
        assertEquals(message, (validation as AppException.Validation).message)
        assertTrue(readAppError(variant(9)) is AppException.Cancelled)
        assertTrue(readAppError(variant(10)) is AppException.RecordUnresolved)
        assertTrue(readAppError(variant(11)) is AppException.HomeserverUnreachable)
        assertUnknownVariantRefused { readAppError(variant(12)) }
    }

    @Test
    fun theSpecsErrorVariantReadsWithItsMessage() {
        val message = "Validation Error: ü"
        val error = FfiConverterTypeSpecsError.read(ByteBuffer.wrap(variant(1) + utf8Field(message)))
        assertEquals(message, (error as SpecsException.Validation).message)
        assertUnknownVariantRefused { FfiConverterTypeSpecsError.read(ByteBuffer.wrap(variant(2))) }
        assertSpecsValidation(message) { throw error }
    }

    private fun readAppError(bytes: ByteArray): AppException = FfiConverterTypeAppError.read(ByteBuffer.wrap(bytes))

    private fun variant(index: Int) = ByteBuffer.allocate(4).putInt(index).array()

    private fun utf8Field(text: String): ByteArray {
        val utf8 = text.toByteArray(Charsets.UTF_8)
        return ByteBuffer.allocate(4).putInt(utf8.size).array() + utf8
    }

    private fun assertUnknownVariantRefused(read: () -> Any) {
        try {
            fail("read an unknown variant as ${read()}")
        } catch (expected: RuntimeException) {
            assertEquals("invalid error enum value, something is very wrong!!", expected.message)
        }
    }
}
