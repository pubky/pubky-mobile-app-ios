package app.pubky.session

import app.pubky.rustadapter.GrantException
import app.pubky.rustadapter.GrantSession

/**
 * Who a call runs as: the account, and which sign-in of it. [epoch] changes only when a session is installed or dropped,
 * so a sign-out followed by a sign-in to the same pubky is a different login, and a bearer refresh is not.
 */
data class SessionLogin(val owner: String, val epoch: Long) {
    override fun toString(): String = "SessionLogin(<redacted>)"
}

/** The login a call was pinned to is not the current one: signed out, refused, or replaced by a later sign-in. */
class NotSignedInException : Exception()

/**
 * Owns the one live session: iOS `SessionHolder` (docs/architecture.md, "Grant sessions"). Nothing else keeps it: every
 * authenticated call runs through [perform], which is also where a refused grant ends the login. Safe from any thread.
 */
class SessionHolder {
    private val lock = Any()
    private var session: GrantSession? = null
    private var login: SessionLogin? = null
    private var epoch = 0L

    /** Called, on the failed call's thread, when the current login's grant was refused; that login is already dropped. */
    @Volatile
    var onRejected: (SessionLogin) -> Unit = {}

    /** Makes [session] the signed-in user's. A session it replaces is closed. */
    fun install(session: GrantSession): SessionLogin {
        val replaced: GrantSession?
        val installed: SessionLogin
        synchronized(lock) {
            replaced = this.session
            epoch += 1
            installed = SessionLogin(session.pubky, epoch)
            this.session = session
            login = installed
        }
        replaced?.close()
        return installed
    }

    /** Ends the login and hands its session back, to be revoked and closed. Null when there is none. */
    fun drop(): GrantSession? = synchronized(lock) {
        val dropped = session ?: return null
        epoch += 1
        session = null
        login = null
        dropped
    }

    /** Whether [login] has not ended, for an answer that did not come through [perform]. */
    fun isCurrent(login: SessionLogin): Boolean = synchronized(lock) { this.login == login }

    /**
     * Runs one authenticated call as [pinned]. Throws [NotSignedInException] unless that is still the current login.
     *
     * [GrantException.AuthRejected] drops the session, but only if [pinned] is still current when it arrives: a late
     * failure of an earlier login is ignored. Every other failure leaves the session alone.
     */
    suspend fun <T> perform(pinned: SessionLogin, call: suspend (GrantSession) -> T): T {
        val current = synchronized(lock) { session.takeIf { login == pinned } } ?: throw NotSignedInException()
        try {
            return call(current)
        } catch (rejected: GrantException.AuthRejected) {
            reject(pinned)
            throw rejected
        } catch (_: GrantException.Closed) {
            // The login ended between the check above and the call.
            throw NotSignedInException()
        }
    }

    private fun reject(failed: SessionLogin) {
        val dropped = synchronized(lock) { if (login == failed) drop() else null } ?: return
        dropped.close()
        onRejected(failed)
    }
}
