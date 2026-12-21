package app.pubky.rustadapter

import android.content.Context

/**
 * The crate's one JNI entry point, `Java_app_pubky_rustadapter_RustPlatform_nativeInit` in
 * `rust/pubky-app-specs-ffi/src/platform.rs`. Everything else crosses through the UniFFI bindings and JNA. The class
 * name is part of the native symbol: consumer-rules.pro keeps it.
 */
internal object RustPlatform {
    /**
     * Gives rustls-platform-verifier the JVM, [context] (the application context) and its class loader, then lets
     * the crate build its HTTP client. Throws a [RuntimeException] when JNI fails. Needs the library loaded first.
     */
    @JvmStatic
    external fun nativeInit(context: Context)
}
