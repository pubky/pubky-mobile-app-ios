package app.pubky.rustadapter.testhooks

import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry
import java.security.KeyStore
import java.security.cert.X509Certificate

/**
 * The test library, `libpubky_app_specs_ffi_testing.so`: the crate built with its `android-test-hooks` feature, which
 * only this test APK packages. Its bindings are `app.pubky.rustadapter.ffi.testhooks`. It is a second copy of the
 * crate in the process, with its own TLS gate, verifier state and runtime, beside the app's library that the other
 * tests here load and never initialise; the two share no symbol at run time (each is bound by its own handle).
 */
internal object TestHooksPlatform {
    @Volatile
    private var loaded = false

    /** Loads the library through the JVM, so that its JNI entry point below can be found, before JNA binds it. */
    @Synchronized
    fun load() {
        if (loaded) return
        System.loadLibrary("pubky_app_specs_ffi_testing")
        loaded = true
    }

    /** What `PubkyCore.initialize` does for the app's library, for this one: opens its TLS gate. Once per process. */
    @Synchronized
    fun initialize(context: Context) {
        load()
        nativeInit(context.applicationContext)
    }

    /** `Java_app_pubky_rustadapter_testhooks_TestHooksPlatform_nativeInit`, in src/test_hooks.rs. */
    @JvmStatic
    private external fun nativeInit(context: Context)
}

/** The device admin that makes this test APK a device owner, so that it may install a CA certificate without a UI. */
class TestDeviceAdmin : DeviceAdminReceiver()

/**
 * Installs a test CA where rustls-platform-verifier's Android component looks: the `AndroidCAStore` key store, which
 * holds the system's CAs and the user-installed ones. The verifier initialises its trust manager with that key store
 * explicitly, and Android then builds the trust from that store alone (`RootTrustManagerFactorySpi.engineInit(KeyStore)`
 * uses `KeyStoreConfigSource`): no network security config, the app's or a test APK's, can add a CA for it.
 *
 * Installing a CA with no user interaction takes a device or profile owner: this test APK makes itself the device
 * owner through `dpm` (run as the shell user, as `adb shell dpm` is), installs the CA, and undoes both in [close]. That
 * needs a device with no accounts and one user, as a freshly booted emulator is; [install] fails with `dpm`'s own
 * reason otherwise. The verifier reads the store once per process, at its first verification: install first.
 *
 * Nothing is left behind on a failure: [install] undoes what it did before it throws (its own error first, any error
 * undoing it added as suppressed), and [close] fails unless the CA is gone and this APK is no longer the device owner,
 * with `dpm`'s output. The `dpm` commands are read to their end with no timeout of their own; the tests' timeouts
 * cover the test methods, not this class setup.
 */
internal class DeviceOwnerCa private constructor(private val certificate: X509Certificate) : AutoCloseable {
    override fun close() = undo(certificate)

    companion object {
        private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
        private val context: Context get() = instrumentation.targetContext
        private val policies get() = context.getSystemService(DevicePolicyManager::class.java)
        private val admin get() = ComponentName(context, TestDeviceAdmin::class.java)

        fun install(certificate: X509Certificate): DeviceOwnerCa {
            try {
                if (!isDeviceOwner()) {
                    val output = shell("dpm set-device-owner ${admin.flattenToShortString()}")
                    check(isDeviceOwner()) { "could not become the device owner: $output" }
                }
                check(policies.installCaCert(admin, certificate.encoded)) { "the device owner could not install the CA" }
                check(isInstalled(certificate)) { "the CA is not in AndroidCAStore after installing it" }
                return DeviceOwnerCa(certificate)
            } catch (failure: Throwable) {
                try {
                    undo(certificate)
                } catch (cleanup: Throwable) {
                    failure.addSuppressed(cleanup)
                }
                throw failure
            }
        }

        /**
         * Removes [certificate] (only a device owner can, and only a device owner can have installed it) and this APK's
         * device ownership; tries both whatever fails, and throws the first failure with any later one suppressed.
         */
        private fun undo(certificate: X509Certificate) {
            var failure: Throwable? = null
            fun attempt(step: () -> Unit) {
                try {
                    step()
                } catch (error: Throwable) {
                    failure?.addSuppressed(error) ?: run { failure = error }
                }
            }
            attempt {
                if (isDeviceOwner()) policies.uninstallCaCert(admin, certificate.encoded)
                check(!isInstalled(certificate)) { "the test CA is still installed" }
            }
            attempt {
                val output = shell("dpm remove-active-admin ${admin.flattenToShortString()}")
                check(!isDeviceOwner()) { "still the device owner after dpm remove-active-admin: $output" }
            }
            failure?.let { throw it }
        }

        private fun isDeviceOwner() = policies.isDeviceOwnerApp(context.packageName)

        private fun isInstalled(certificate: X509Certificate) =
            KeyStore.getInstance("AndroidCAStore").apply { load(null) }.getCertificateAlias(certificate) != null

        private fun shell(command: String): String =
            ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
                .use { it.readBytes().toString(Charsets.UTF_8).trim() }
    }
}
