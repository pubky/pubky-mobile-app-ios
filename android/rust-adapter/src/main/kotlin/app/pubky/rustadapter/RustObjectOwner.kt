package app.pubky.rustadapter

/** A call on a [RustObjectOwner] after [RustObjectOwner.close]: the object is gone, or going once its calls end. */
internal class RustObjectClosedException(name: String) : IllegalStateException("$name was closed")

/**
 * Owns one UniFFI object (an `AppSession`, a `GrantAuthFlow`, a `V1Migration`) and closes it once, after every call
 * that had already started on it has ended.
 *
 * The generated 0.25.3 `FFIObject` counts the calls running on it and frees the Rust object when `destroy()` was called
 * and the count reaches zero, so a synchronous call is never cut short and `destroy()` runs once however often and from
 * however many threads it is called. What it leaves out, and this adds:
 * - After `destroy()`, a new call is refused only once the count is zero: while another call is still running, a new
 *   one starts. Here every [borrow] after [close] is refused at once, with [RustObjectClosedException].
 * - An async method holds the count only while its Rust future is created, not while it is awaited (the future keeps
 *   the Rust object alive on its own). Here the object is held for the whole [borrow], so it is closed only after the
 *   awaited call has ended.
 * - An object passed as an argument to another call is not held by its count while it crosses. Pass one only inside its
 *   own [borrow].
 *
 * [close] never waits: it refuses new calls and closes the object at once when no call is running, or else when the
 * last one ends, on that call's thread.
 */
internal class RustObjectOwner<T : AutoCloseable>(value: T, private val name: String) : AutoCloseable {
    private val lock = Any()
    private var value: T? = value
    private var running = 0
    private var closed = false

    /**
     * Runs [block] with the object, which is not closed before [block] returns or throws. Throws
     * [RustObjectClosedException], without running [block], once [close] has been called. When this call is the last
     * one after [close], it closes the object; a failure to close never replaces [block]'s own, as with Kotlin's `use`.
     */
    inline fun <R> borrow(block: (T) -> R): R {
        val borrowed = acquire()
        var failure: Throwable? = null
        try {
            return block(borrowed)
        } catch (error: Throwable) {
            failure = error
            throw error
        } finally {
            release(failure)
        }
    }

    /** Refuses every later [borrow], and closes the object once no call is running. Later calls do nothing. */
    override fun close() {
        val last = synchronized(lock) {
            if (closed) return
            closed = true
            if (running == 0) take() else null
        }
        last?.close()
    }

    @PublishedApi
    internal fun acquire(): T = synchronized(lock) {
        if (closed) throw RustObjectClosedException(name)
        running += 1
        checkNotNull(value)
    }

    @PublishedApi
    internal fun release(failure: Throwable?) {
        val last = synchronized(lock) {
            running -= 1
            if (closed && running == 0) take() else null
        }
        last?.closeAfter(failure)
    }

    private fun take(): T? = value.also { value = null }
}
