package app.pubky.signup

import app.pubky.session.boolean
import app.pubky.session.decodeRecord
import app.pubky.session.string
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Whether a code can be sent here. Homegate refuses it by the device's country. */
enum class SmsAvailability { AVAILABLE, GEOBLOCKED, UNAVAILABLE }

enum class SendCodeOutcome {
    SENT,

    /** 403: this number, or the country. */
    BLOCKED,

    /** 429: a weekly, yearly or provider limit. */
    RATE_LIMITED,

    /** Any other status. */
    FAILED,

    /** No answer. The code may have been sent all the same. */
    UNREACHABLE,
}

sealed interface ValidateCodeOutcome {
    /** [signupCode] makes an account: never log it. It prints as redacted. */
    data class Valid(val signupCode: String) : ValidateCodeOutcome {
        override fun toString(): String = "Valid(<redacted>)"
    }

    data object Invalid : ValidateCodeOutcome

    /** Any other status, no answer, or a body that is not Homegate's. */
    data object Failed : ValidateCodeOutcome
}

/** Not a data class: [body] can hold a phone number and a code, and must not print. */
class HomegateRequest(val method: String, val url: String, val body: ByteArray?)

class HomegateResponse(val status: Int, val body: ByteArray)

/** Sends one request, once. Any status is an answer; no answer is an [IOException]. */
fun interface HomegateTransport {
    suspend fun execute(request: HomegateRequest): HomegateResponse
}

/**
 * Homegate's SMS verification: iOS `HomegateService`. One request per call, and none is ever repeated here or below
 * ([OkHttpHomegateTransport]): a second send may text the phone again, and every check uses up one of five tries. What an
 * error says is not read. Homegate also names the homeserver that made the code, which is not read either: the configured
 * one is used, as on web and iOS.
 */
class HomegateService(private val http: HomegateTransport, private val baseUrl: String = BASE_URL) {
    /** `GET /sms_verification/info`. */
    suspend fun smsAvailability(): SmsAvailability {
        val response = answer("GET", "info", null) ?: return SmsAvailability.UNAVAILABLE
        return when {
            response.isSuccess -> SmsAvailability.AVAILABLE
            response.status == 403 -> SmsAvailability.GEOBLOCKED
            else -> SmsAvailability.UNAVAILABLE
        }
    }

    /** `POST /sms_verification/send_code`. [phoneNumber] is E.164. */
    suspend fun sendCode(phoneNumber: String): SendCodeOutcome {
        val body = buildJsonObject { put("phoneNumber", phoneNumber) }
        val response = answer("POST", "send_code", body.toString()) ?: return SendCodeOutcome.UNREACHABLE
        return when {
            response.isSuccess -> SendCodeOutcome.SENT
            response.status == 403 -> SendCodeOutcome.BLOCKED
            response.status == 429 -> SendCodeOutcome.RATE_LIMITED
            else -> SendCodeOutcome.FAILED
        }
    }

    /** `POST /sms_verification/validate_code`. */
    suspend fun validateCode(code: String, phoneNumber: String): ValidateCodeOutcome {
        val body = buildJsonObject {
            put("phoneNumber", phoneNumber)
            put("code", code)
        }
        val response = answer("POST", "validate_code", body.toString())
        val json = response?.takeIf { it.isSuccess }?.let { decodeRecord(it.body) } ?: return ValidateCodeOutcome.Failed
        // Homegate sends the word, and web and iOS also take the value.
        val isValid = json.string("valid") == "true" || json.boolean("valid") == true
        val signupCode = json.string("signupCode")
        return if (isValid && !signupCode.isNullOrEmpty()) ValidateCodeOutcome.Valid(signupCode) else ValidateCodeOutcome.Invalid
    }

    private val HomegateResponse.isSuccess get() = status in 200..299

    /** Null without an answer. The error is dropped. */
    private suspend fun answer(method: String, route: String, body: String?): HomegateResponse? = try {
        http.execute(HomegateRequest(method, "$baseUrl/sms_verification/$route", body?.encodeToByteArray()))
    } catch (_: IOException) {
        null
    }

    companion object {
        /** Web's runtime `homegateUrl` in production, as iOS's. */
        const val BASE_URL = "https://homegate.pubky.app"
    }
}

/**
 * [HomegateTransport] over OkHttp, which by itself sends a request again after a 408, a 421, a 503, a redirect or a lost
 * connection. A body that can be written only once rules all of that out for a send and a check; redirects and retries are
 * off as well. No connection is kept between calls, so that none is sent over one that has died meanwhile.
 */
class OkHttpHomegateTransport(timeoutSeconds: Long = TIMEOUT_SECONDS) : HomegateTransport {
    private val client = OkHttpClient.Builder()
        .retryOnConnectionFailure(false)
        .followRedirects(false)
        .followSslRedirects(false)
        .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
        .connectTimeout(timeoutSeconds, TimeUnit.SECONDS)
        .readTimeout(timeoutSeconds, TimeUnit.SECONDS)
        .writeTimeout(timeoutSeconds, TimeUnit.SECONDS)
        .build()

    override suspend fun execute(request: HomegateRequest): HomegateResponse {
        val call = client.newCall(
            Request.Builder().url(request.url).method(request.method, request.body?.let(::OneShotJson)).build(),
        )
        return suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(e)

                    override fun onResponse(call: Call, response: Response) {
                        val answer = try {
                            response.use { HomegateResponse(it.code, it.peekBody(MAX_BODY).bytes()) }
                        } catch (error: IOException) {
                            return onFailure(call, error)
                        }
                        continuation.resume(answer)
                    }
                },
            )
        }
    }

    private class OneShotJson(private val json: ByteArray) : RequestBody() {
        override fun contentType(): MediaType = JSON
        override fun contentLength(): Long = json.size.toLong()
        override fun isOneShot(): Boolean = true
        override fun writeTo(sink: BufferedSink) {
            sink.write(json)
        }
    }

    companion object {
        /** As on iOS: each call has Homegate hash the number and ask its SMS provider. */
        const val TIMEOUT_SECONDS = 30L

        /** Homegate's answers are a few hundred bytes. */
        private const val MAX_BODY = 64L * 1024
        private val JSON = "application/json".toMediaType()
    }
}
