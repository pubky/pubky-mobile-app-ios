package app.pubky.session

import java.security.ProviderException
import java.util.UUID
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/** Invented values only. */
val testSession = StoredSession(pubky = "synthetic-pubky", sessionSecret = "synthetic-secret")

val testPendingFlow = PendingFlowRecord(
    attemptId = UUID.fromString("00000000-0000-4000-8000-000000000001"),
    isSignUp = true,
    createdAt = 1_790_000_000_000,
    authorizationUrl = "pubkyauth://synthetic?secret=synthetic",
    flowState = "synthetic-flow-state",
    clientId = "synthetic.client",
    homeserver = "synthetic-homeserver",
    relay = "https://relay.invalid/inbox",
    inviteCodeHash = "synthetic-invite-hash",
)

/** Stands in for `android.security.KeyStoreException`, which the JVM tests cannot construct. */
class FakeKeystoreException(val code: Int) : Exception("fake")

/** Stands in for `KeyPermanentlyInvalidatedException`. */
class FakeInvalidatedException : Exception("fake")

/** Keys in memory, with failures to order. */
internal class FakeKeys : KeySource {
    val keys = mutableMapOf<String, SecretKey>()

    /** Thrown by every [load] while set. */
    var loadError: Exception? = null

    /** Thrown when a loaded key is used by a cipher, while set. */
    var useError: Exception? = null

    var createError: Exception? = null
    var deleteError: Exception? = null

    override fun load(name: String): SecretKey? {
        loadError?.let { throw it }
        val key = keys[name] ?: return null
        return useError?.let { FailingKey(it) } ?: key
    }

    override fun create(name: String): SecretKey {
        createError?.let { throw it }
        check(name !in keys) { "generated over an existing key" }
        val key = SecretKeySpec(ByteArray(32) { (keys.size + it).toByte() }, "AES")
        keys[name] = key
        return key
    }

    override fun delete(name: String) {
        deleteError?.let { throw it }
        keys.remove(name)
    }

    override fun deleteAll(prefix: String) {
        deleteError?.let { throw it }
        keys.keys.removeAll { it.startsWith(prefix) }
    }

    override fun describe(error: Throwable): KeyError =
        KeyError(invalidated = error is FakeInvalidatedException, code = (error as? FakeKeystoreException)?.code)

    private class FailingKey(private val error: Exception) : SecretKey {
        override fun getAlgorithm(): String = "AES"
        override fun getFormat(): String = "RAW"
        override fun getEncoded(): ByteArray = throw ProviderException("fake", error)
    }
}
