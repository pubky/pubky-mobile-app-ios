package app.pubky.signup

import app.pubky.auth.SignInPolicy
import app.pubky.session.SessionStoreException
import app.pubky.session.StoreFailure
import kotlinx.coroutines.CompletableDeferred
import java.io.IOException

/** In the North American 555-01xx range, which is nobody's. */
internal const val NUMBER = "+12015550123"
internal const val TYPED_NUMBER = "+1 201 555 0123"
internal const val SMS_CODE = "123456"
internal const val SIGNUP_CODE = "TEST-0000-0000"
internal val HOMESERVER = SignInPolicy().homeserver

/** Another valid key. */
internal const val OTHER_HOMESERVER = "5gew1966n75ruspnjftqu36g8hig7wb93ftoy5kmqp314bdwo9go"
internal val INVITE = checkNotNull(SignupInvite.of(HOMESERVER, SIGNUP_CODE))

/** An in-memory [PendingInviteStore]; [nextRead] answers one read, the two failures fail one call each. */
internal class InMemoryPendingInviteStore(var saved: PendingInvite? = null) : PendingInviteStore {
    var nextRead: PendingInviteRead? = null
    var nextWriteFailure: StoreFailure? = null
    var nextRemoveFailure: StoreFailure? = null
    var writes = 0

    /** Holds every write until completed. */
    var writeGate: CompletableDeferred<Unit>? = null

    override suspend fun read(): PendingInviteRead {
        nextRead?.let {
            nextRead = null
            return it
        }
        return saved?.let(PendingInviteRead::Found) ?: PendingInviteRead.Absent
    }

    override suspend fun write(invite: PendingInvite) {
        writes++
        writeGate?.await()
        nextWriteFailure?.let {
            nextWriteFailure = null
            throw SessionStoreException(it)
        }
        saved = invite
    }

    override suspend fun remove() {
        nextRemoveFailure?.let {
            nextRemoveFailure = null
            throw SessionStoreException(it)
        }
        saved = null
    }
}

/** Homegate as the tests script it: each route's answers in order, the last one for good. A null status is no answer. */
internal class FakeHomegate : HomegateTransport {
    class Answer(val status: Int?, val body: String = "")

    var info = listOf(Answer(200))
    var send = listOf(Answer(200))
    var validate = listOf(Answer(200, valid()))

    /** Holds every request until completed. */
    var gate: CompletableDeferred<Unit>? = null
    val requests = mutableListOf<HomegateRequest>()

    fun to(route: String) = requests.filter { it.url == "${HomegateService.BASE_URL}/sms_verification/$route" }

    override suspend fun execute(request: HomegateRequest): HomegateResponse {
        requests += request
        gate?.await()
        val answer = when (request.url.substringAfterLast('/')) {
            "info" -> info.first().also { info = info.drop(1).ifEmpty { info } }
            "send_code" -> send.first().also { send = send.drop(1).ifEmpty { send } }
            "validate_code" -> validate.first().also { validate = validate.drop(1).ifEmpty { validate } }
            else -> Answer(404)
        }
        return HomegateResponse(answer.status ?: throw IOException("synthetic"), answer.body.encodeToByteArray())
    }

    companion object {
        fun valid(code: String = SIGNUP_CODE) = """{"valid":"true","signupCode":"$code","homeserverPubky":"$OTHER_HOMESERVER"}"""
    }
}
