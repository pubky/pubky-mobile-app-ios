package app.pubky.rustadapter

import android.content.Context
import app.pubky.rustadapter.ffi._UniFFILib

/**
 * The shared Rust crate's process-wide setup. The application calls [initialize] once, at start, before anything that
 * can reach the network: until then the crate builds no HTTP client and every network call fails as unreachable,
 * because reqwest's default TLS verifier (rustls-platform-verifier) cannot run without the JVM and the application
 * context. No client the crate builds on Android uses it today, but one left on that default would crash the app.
 */
object PubkyCore {
    private const val LIBRARY = "pubky_app_specs_ffi"

    @Volatile
    private var initialized = false

    /** Whether [initialize] has completed in this process. */
    val isInitialized: Boolean
        get() = initialized

    /**
     * Loads `libpubky_app_specs_ffi.so`, hands the TLS verifier the application context, and checks that the generated
     * bindings match the library (UniFFI's contract version and API checksums). Safe to call again: later calls return
     * at once. Throws when the library is missing or does not match the bindings; that is a broken build, and the app
     * does not start, as the iPhone app does not.
     */
    @Synchronized
    fun initialize(context: Context) {
        if (initialized) return
        System.loadLibrary(LIBRARY)
        RustPlatform.nativeInit(context.applicationContext)
        // JNA loads the same library (the same handle) and the bindings check their contract with it.
        _UniFFILib.INSTANCE
        initialized = true
    }
}
