package app.pubky.testhooks

import android.content.Context

/**
 * The entry points of `libpubky_app_specs_ffi_testing.so` for the account's testnet run: `src/test_hooks.rs` in the crate, whose
 * JNI names spell this object's. No app APK has the library or this object.
 */
internal object TestHooksNetwork {
    /**
     * Loads the test library and makes the app's client in it ask only the PKARR relay at [relay], which must be
     * `http://127.0.0.1:<port>`. Before anything uses that client.
     */
    fun initialize(context: Context, relay: String) {
        System.loadLibrary("pubky_app_specs_ffi_testing")
        nativeInit(context)
        check(nativeUseRelay(relay)) { "the test library refused the relay $relay" }
    }

    @JvmStatic
    private external fun nativeInit(context: Context)

    @JvmStatic
    private external fun nativeUseRelay(url: String): Boolean
}
