package app.pubky.session

import app.pubky.rustadapter.GrantException
import app.pubky.rustadapter.GrantSession
import kotlinx.coroutines.CompletableDeferred

/** Marks every secret the fakes hand out, so a test can look for it where none may be. */
internal const val SECRET = "TOP-SECRET"
internal const val PUBKY = "synthetic-pubky"

/** A session whose calls succeed at once, unless told otherwise. */
internal class FakeSession(
    override val pubky: String = PUBKY,
    var secret: String = "$SECRET-session",
    override val capabilities: List<String> =
        listOf("/pub/pubky.app/:rw", "/pub/social/v1/:rw", "/priv/social/v1/:rw", "/priv/app.pubky/v1/:rw"),
) : GrantSession {
    var exportFailure: GrantException? = null

    /** While set, [exportSecret] waits for it. */
    var exportGate: CompletableDeferred<Unit>? = null

    /** While set, [signOut] waits for it, as on a dead network. */
    var signOutGate: CompletableDeferred<Unit>? = null
    var signOutFailure: GrantException? = null
    var signOuts = 0
        private set
    var closed = false
        private set

    override suspend fun exportSecret(): String {
        exportGate?.await()
        exportFailure?.let { throw it }
        return secret
    }

    override suspend fun signOut() {
        if (closed) throw GrantException.Closed()
        signOuts += 1
        signOutGate?.await()
        signOutFailure?.let { throw it }
    }

    override fun close() {
        closed = true
    }
}
