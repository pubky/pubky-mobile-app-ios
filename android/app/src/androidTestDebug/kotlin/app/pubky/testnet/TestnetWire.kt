package app.pubky.testnet

import app.pubky.rustadapter.GrantClient
import app.pubky.rustadapter.GrantFlow
import app.pubky.rustadapter.GrantSession
import app.pubky.rustadapter.RustGrantClient
import app.pubky.rustadapter.SignInRequest
import java.util.Collections

/**
 * The crate's client, with every write of its sessions noted before it is sent, and each answer in the test's hands before the app has it.
 * What is sent and what comes back are otherwise the crate's own.
 */
class TestnetWire(private val client: GrantClient = RustGrantClient()) : GrantClient by client {
    /** [text] is null for a deletion. */
    class Write(val url: String, val text: String?)

    /** In the order they were sent, by whichever login. */
    val writes: MutableList<Write> = Collections.synchronizedList(mutableListOf())

    /** The versions of posts sent so far. */
    val posts: List<Write> get() = synchronized(writes) { writes.filter { it.text != null && "/posts/" in it.url } }

    /** Asked once the homeserver has carried a write out. The app waits for it, and gets what it throws in place of the answer. */
    @Volatile
    var onAnswer: suspend (Write) -> Unit = {}

    override suspend fun startSignIn(request: SignInRequest): GrantFlow = Flow(client.startSignIn(request))

    override suspend fun restoreFlow(state: String): GrantFlow = Flow(client.restoreFlow(state))

    override suspend fun restoreSession(secret: String): GrantSession = Session(client.restoreSession(secret))

    private inner class Flow(private val flow: GrantFlow) : GrantFlow by flow {
        override suspend fun approve(): GrantSession = Session(flow.approve())
    }

    private inner class Session(private val session: GrantSession) : GrantSession by session {
        override suspend fun putText(url: String, text: String) = noted(Write(url, text)) { session.putText(url, text) }

        override suspend fun delete(url: String) = noted(Write(url, text = null)) { session.delete(url) }

        private suspend fun noted(write: Write, send: suspend () -> Unit) {
            writes += write
            send()
            onAnswer(write)
        }
    }
}
