package app.pubky.rustadapter

import app.pubky.rustadapter.ffi.AppSession
import app.pubky.rustadapter.ffi.FlowKind
import app.pubky.rustadapter.ffi.GrantAuthFlow
import app.pubky.rustadapter.ffi.StorageListOptions
import app.pubky.rustadapter.ffi.XCallback
import app.pubky.rustadapter.ffi.hasCapabilities
import app.pubky.rustadapter.ffi.restoreGrantFlow
import app.pubky.rustadapter.ffi.startGrantFlow
import app.pubky.rustadapter.ffi.v1TransformRev
import java.nio.charset.CharacterCodingException

/**
 * [GrantClient] over the crate: iOS `LiveGrantAuthClient`. The calls the crate gives a cancel token (`approve`,
 * `restoreSession`, and every call on a session but `exportSecret`) stop when the caller is cancelled
 * ([withCancelToken]). The others take none: a cancelled caller returns at once, and what the crate still makes is
 * dropped there.
 */
class RustGrantClient : GrantClient {
    override suspend fun startSignIn(request: SignInRequest): GrantFlow = grantCall {
        RustGrantFlow(
            startGrantFlow(
                capabilities = request.capabilities,
                kind = request.flowKind(),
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

    override fun migrationRevision(): Long = v1TransformRev().toLong()
}

internal fun SignInRequest.flowKind(): FlowKind =
    signUp?.let { FlowKind.Signup(homeserver = it.homeserver, invite = it.inviteCode) } ?: FlowKind.Signin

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

    override suspend fun getText(url: String): String? = grantCall {
        owner.borrow { session -> withCancelToken { token -> session.getText(url, token) } }
    }

    // One token and one borrow for all pages: it is cancelled as one call, and a session closed meanwhile is freed after it.
    override suspend fun listAll(url: String): List<String> = grantCall {
        owner.borrow { session ->
            withCancelToken { token ->
                listAllPages { cursor ->
                    val options = StorageListOptions(
                        reverse = false,
                        shallow = false,
                        limit = LIST_PAGE_LIMIT.toUShort(),
                        cursor = cursor,
                    )
                    session.list(url, options, token)
                }
            }
        }
    }

    override suspend fun putText(url: String, text: String) = grantCall {
        owner.borrow { session -> withCancelToken { token -> session.putText(url, text, token) } }
    }

    override suspend fun exists(url: String): Boolean = grantCall {
        owner.borrow { session -> withCancelToken { token -> session.stats(url, token) } } != null
    }

    override suspend fun putFile(url: String, filePath: String) = grantCall {
        owner.borrow { session -> withCancelToken { token -> session.putFile(url, filePath, token) } }
    }

    override suspend fun delete(url: String) = grantCall {
        owner.borrow { session -> withCancelToken { token -> session.delete(url, token) } }
    }

    override suspend fun readMigrationFlag(): Long? = grantCall {
        owner.borrow { session -> withCancelToken { token -> session.readMigrationFlag(token) } }?.toLong()
    }

    override suspend fun hasLegacySocialData(): Boolean = grantCall {
        owner.borrow { session -> withCancelToken { token -> session.hasLegacySocialData(token) } }
    }

    override suspend fun runSocialV1Migration(
        stopOnLegacyData: Boolean,
        onProgress: (MigrationProgress) -> Unit,
    ): MigrationReport = grantCall {
        val relay = MigrationProgressRelay(onProgress)
        migrationReport(
            owner.borrow { session ->
                withCancelToken { token -> session.runSocialV1Migration(stopOnLegacyData, relay, token) }
            },
        )
    }

    override fun close() = owner.close()
}
