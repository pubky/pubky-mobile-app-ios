package app.pubky.rustadapter

import app.pubky.rustadapter.ffi.AppSession
import app.pubky.rustadapter.ffi.FlowKind
import app.pubky.rustadapter.ffi.GrantAuthFlow
import app.pubky.rustadapter.ffi.XCallback
import app.pubky.rustadapter.ffi.hasCapabilities
import app.pubky.rustadapter.ffi.restoreGrantFlow
import app.pubky.rustadapter.ffi.startGrantFlow
import java.nio.charset.CharacterCodingException

/**
 * [GrantClient] over the crate: iOS `LiveGrantAuthClient`. The calls the crate gives a cancel token (`approve`,
 * `restoreSession`, `signOut`) stop when the caller is cancelled ([withCancelToken]). The others take none: a cancelled
 * caller returns at once, and what the crate still makes is dropped there.
 */
class RustGrantClient : GrantClient {
    override suspend fun startSignIn(request: SignInRequest): GrantFlow = grantCall {
        RustGrantFlow(
            startGrantFlow(
                capabilities = request.capabilities,
                kind = FlowKind.Signin,
                clientId = request.clientId,
                relay = request.relay,
                xCallback = XCallback(
                    source = request.source,
                    success = request.successLink,
                    error = request.errorLink,
                    cancel = request.cancelLink,
                ),
            ),
        )
    }

    override suspend fun restoreFlow(state: String): GrantFlow = grantCall { RustGrantFlow(restoreGrantFlow(state)) }

    override suspend fun restoreSession(secret: String): GrantSession = grantCall {
        RustGrantSession(
            withCancelToken(discard = AppSession::close) { token ->
                app.pubky.rustadapter.ffi.restoreSession(secret, token)
            },
        )
    }

    override fun covers(granted: List<String>, required: String): Boolean = try {
        hasCapabilities(granted, required)
    } catch (notUnicode: CharacterCodingException) {
        false
    }
}

private class RustGrantFlow(flow: GrantAuthFlow) : GrantFlow {
    private val owner = RustObjectOwner(flow, "GrantFlow")

    override suspend fun authorizationLink(): String = grantCall { owner.borrow { it.authorizationUrl() } }

    override suspend fun save(): String = grantCall { owner.borrow { it.save() } }

    override suspend fun approve(): GrantSession = grantCall {
        owner.borrow { flow ->
            RustGrantSession(withCancelToken(discard = AppSession::close) { token -> flow.approve(token) })
        }
    }

    override suspend fun cancel() = grantCall { owner.borrow { it.cancel() } }

    override fun close() = owner.close()
}

private class RustGrantSession(session: AppSession) : GrantSession {
    // Read once, so both still answer after close.
    override val pubky: String = session.pubky()
    override val capabilities: List<String> = session.capabilities()

    private val owner = RustObjectOwner(session, "GrantSession")

    override suspend fun exportSecret(): String = grantCall { owner.borrow { it.exportSecret() } }

    override suspend fun signOut() = grantCall { owner.borrow { session -> withCancelToken { token -> session.signOut(token) } } }

    override fun close() = owner.close()
}
