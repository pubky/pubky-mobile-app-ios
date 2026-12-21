package app.pubky.rustadapter

import androidx.test.ext.junit.runners.AndroidJUnit4
import app.pubky.rustadapter.ffi.AppException
import app.pubky.rustadapter.ffi.CancelToken
import app.pubky.rustadapter.ffi.restoreSession
import app.pubky.rustadapter.ffi.uniffiContinuationHandleMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CyclicBarrier
import kotlin.concurrent.thread

/**
 * Object lifetime and cancellation against the real library and the generated bindings, in this module's own test APK.
 * CI runs it on an x86_64 emulator against the debug build, and again with R8 over the test APK.
 *
 * The crate is loaded but never initialised ([PubkyCore.initialize] is not called), so its TLS gate stays closed: every
 * crate call that needs an HTTP client answers `AppException.Network` before building one. Nothing here reaches any
 * network, starts the crate's DHT node, or needs a homeserver or an account. The cost: the crate never gets far enough
 * to read a token, so a real token's cancellation is not seen by Rust here (the JVM tests cover the bridge's side).
 */
@RunWith(AndroidJUnit4::class)
class BindingLifetimeTest {
    @Test
    fun aRealObjectIsMadeUsedAndClosedRepeatedly() {
        repeat(REPEATS) {
            val token = CancelToken()
            val owner = RustObjectOwner(token, "CancelToken")
            owner.borrow { it.cancel() }
            owner.close()
            owner.close()
            assertRefused(owner)
            assertFreed(token)
        }
    }

    @Test
    fun closingARealObjectDuringACallFreesItOnlyAfterTheCall() {
        val token = CancelToken()
        val owner = RustObjectOwner(token, "CancelToken")
        owner.borrow {
            owner.close()
            assertRefused(owner)
            // Still the live Rust object: the call in flight holds it.
            it.cancel()
            it.cancel()
        }
        assertFreed(token)
    }

    @Test
    fun closingARealObjectFromTwoThreadsFreesItOnce() {
        repeat(REPEATS) {
            val token = CancelToken()
            val owner = RustObjectOwner(token, "CancelToken")
            val barrier = CyclicBarrier(2)
            List(2) { thread { barrier.await(); owner.close() } }.forEach { it.join() }
            assertFreed(token)
        }
    }

    @Test
    fun aRealCancelTokenCrossesACrateCallAndIsClosedAfterIt() = runBlocking {
        val tokens = mutableListOf<CancelToken>()
        try {
            withCancelToken({ CancelToken().also(tokens::add) }, {}) { restoreSession("not a secret", it) }
            fail("restored a session")
        } catch (expected: AppException.Network) {
            // The closed TLS gate: no client was built.
        }
        assertEquals(1, tokens.size)
        assertFreed(tokens.single())
        assertEquals(0, uniffiContinuationHandleMap.size)
    }

    @Test
    fun cancellingCallersOfRealCallsLeavesNoTokenOrContinuationBehind() = runBlocking {
        val tokens = mutableListOf<CancelToken>()
        repeat(REPEATS) {
            var outcome: Throwable? = null
            val caller = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    withCancelToken({ CancelToken().also(tokens::add) }, {}) { restoreSession("not a secret", it) }
                } catch (error: Throwable) {
                    outcome = error
                }
            }
            caller.cancel()
            caller.join()
            // Rust may answer before the cancellation lands: then its own error, else the caller's cancellation. Never
            // a lost cancellation dressed up as a crate error, and never a value.
            val thrown = outcome
            assertTrue("got $thrown", thrown is CancellationException || thrown is AppException.Network)
        }
        assertEquals(REPEATS, tokens.size)
        tokens.forEach(::assertFreed)
        // Every continuation the generated code parked was handed back by Rust: none is left in the handle map.
        assertEquals(0, uniffiContinuationHandleMap.size)
    }

    private fun assertRefused(owner: RustObjectOwner<*>) {
        try {
            owner.borrow { fail("ran after close") }
            fail("not refused")
        } catch (expected: RustObjectClosedException) {
        }
    }

    /** The generated object refuses every call once its Rust object was freed. */
    private fun assertFreed(token: CancelToken) {
        try {
            token.cancel()
            fail("the token was still live")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message.orEmpty().endsWith("has already been destroyed"))
        }
    }

    companion object {
        private const val REPEATS = 500

        @JvmStatic
        @BeforeClass
        fun loadTheLibraryOnly() {
            // What PubkyCore.initialize loads, without the JNI initialisation that would open the TLS gate.
            System.loadLibrary("pubky_app_specs_ffi")
        }
    }
}
