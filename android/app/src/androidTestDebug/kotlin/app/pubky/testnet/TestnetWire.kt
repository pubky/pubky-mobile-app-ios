package app.pubky.testnet

import app.pubky.rustadapter.GrantClient
import app.pubky.rustadapter.GrantException
import app.pubky.rustadapter.GrantFlow
import app.pubky.rustadapter.GrantSession
import app.pubky.rustadapter.RustGrantClient
import app.pubky.rustadapter.SignInRequest
import java.io.File
import java.util.Collections

/**
 * The crate's client, with every write of its sessions noted before it is sent, and each answer in the test's hands before the app has it.
 * What is sent and what comes back are otherwise the crate's own, but for [refusesPosts].
 */
class TestnetWire(private val client: GrantClient = RustGrantClient()) : GrantClient by client {
    /** [text] is null for a deletion, and for a file, which has [bytes]. */
    class Write(val url: String, val text: String?, val bytes: ByteArray? = null) {
        val isFile: Boolean get() = bytes != null
    }

    /** In the order they were sent, by whichever login. */
    val writes: MutableList<Write> = Collections.synchronizedList(mutableListOf())

    /** The versions of posts sent so far. */
    val posts: List<Write> get() = synchronized(writes) { writes.filter { it.text != null && "/posts/" in it.url } }

    /** The files sent so far. */
    val files: List<Write> get() = synchronized(writes) { writes.filter { it.isFile } }

    /**
     * The homeserver is made to refuse every post, for good: the same bytes go to a path the app's grant does not cover, and the app gets the
     * homeserver's own answer to that, a 403. At the post's own address nothing arrives.
     */
    @Volatile
    var refusesPosts = false

    /** What the last refused post was answered with, which the app got unchanged. Null if there was none, or the homeserver took it. */
    @Volatile
    var refusal: GrantException? = null
        private set

    /** Of the last login. */
    @Volatile
    private var session: GrantSession? = null

    /** Stores [text] as the app's login, past the app: what another client left there. Neither noted nor asked about. */
    suspend fun putPastTheApp(url: String, text: String) = checkNotNull(session) { "nobody is signed in" }.putText(url, text)

    /** As [putPastTheApp]: every file under [directories]. */
    suspend fun listPastTheApp(directories: List<String>): List<String> = checkNotNull(session) { "nobody is signed in" }.let { directories.flatMap { directory -> it.listAll(directory) } }

    /** As [putPastTheApp], a deletion. */
    suspend fun deletePastTheApp(url: String) = checkNotNull(session) { "nobody is signed in" }.delete(url)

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
        init {
            this@TestnetWire.session = session
        }

        override suspend fun putText(url: String, text: String) = noted(Write(url, text)) {
            if (refusesPosts && "/posts/" in url) {
                refusal = null
                try {
                    session.putText("pubky://$pubky/pub/testnet.refused/post.json", text)
                } catch (e: GrantException) {
                    refusal = e
                    throw e
                }
                error("the homeserver took what it was to refuse")
            }
            session.putText(url, text)
        }

        override suspend fun putFile(url: String, filePath: String) =
            noted(Write(url, text = null, bytes = File(filePath).readBytes())) { session.putFile(url, filePath) }

        override suspend fun delete(url: String) = noted(Write(url, text = null)) { session.delete(url) }

        private suspend fun noted(write: Write, send: suspend () -> Unit) {
            writes += write
            send()
            onAnswer(write)
        }
    }
}
