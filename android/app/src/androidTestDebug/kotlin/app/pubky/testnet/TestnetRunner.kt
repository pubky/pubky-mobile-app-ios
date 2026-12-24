package app.pubky.testnet

import android.app.Application
import android.content.Context
import android.os.Bundle
import androidx.test.runner.AndroidJUnitRunner
import app.pubky.testhooks.TestHooksNetwork
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Runs [TestnetAccountTest] against the disposable testnet `scripts/ci-android-emulator.sh testnet` starts, which passes the
 * three arguments.
 *
 * The app's Kotlin is unchanged, its Rust bindings included: they are bound to the crate's test library, the same crate built
 * with the `android-test-hooks` feature, by the property UniFFI's bindings look their library up in. That and the relay are set
 * before the application is created, so the process has never used anything else.
 */
open class TestnetRunner : AndroidJUnitRunner() {
    lateinit var control: TestnetControl
        private set

    /** The HTTP relay's inbox, for `SignInPolicy.relay`. */
    lateinit var inbox: String
        private set

    override fun onCreate(arguments: Bundle) {
        control = TestnetControl(arguments.required("testnetControl").toInt())
        inbox = arguments.required("testnetInbox")
        System.setProperty("uniffi.component.pubky_app_specs_ffi.libraryOverride", "pubky_app_specs_ffi_testing")
        TestHooksNetwork.initialize(targetContext.applicationContext, arguments.required("testnetPkarrRelay"))
        super.onCreate(arguments)
    }

    private fun Bundle.required(name: String): String = requireNotNull(getString(name)) { "no argument $name" }
}

/** As [TestnetRunner], with the application of the release build in place of the debug build's: for [PubkyApplicationTest]. */
class ReleaseApplicationRunner : TestnetRunner() {
    override fun newApplication(loader: ClassLoader, className: String, context: Context): Application =
        newApplication(CountingApplication::class.java, context)
}

/** The host's control server: `src/auth/testnet/networking/device.rs` in the crate, which lists the commands. */
class TestnetControl(private val port: Int) {
    /** The answer to [command]. Blocks for as long as the host takes, 45 seconds at most. */
    fun ask(command: String): String {
        val answer = Socket().use { socket ->
            socket.connect(InetSocketAddress("127.0.0.1", port), CONNECT_TIMEOUT)
            socket.soTimeout = READ_TIMEOUT
            socket.getOutputStream().write("$command\n".encodeToByteArray())
            socket.getInputStream().bufferedReader().readLine()
        }
        // The command's name only: an `approve` holds the link.
        val name = command.substringBefore(' ')
        check(answer != null && answer.substringBefore(' ') == "ok") { "the testnet answered $name with: $answer" }
        return answer.substringAfter(' ', missingDelimiterValue = "")
    }

    private companion object {
        const val CONNECT_TIMEOUT = 5_000
        const val READ_TIMEOUT = 45_000
    }
}
