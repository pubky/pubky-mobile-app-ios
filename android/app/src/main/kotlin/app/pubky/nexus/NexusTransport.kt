package app.pubky.nexus

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Headers.Companion.toHeaders
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** One HTTP request as [NexusClient] builds it. [body] is the encoded JSON of a POST, empty for a PUT, null for a GET. */
class NexusHttpRequest(
    val method: String,
    val url: String,
    val headers: Map<String, String>,
    val body: ByteArray?,
)

/** The status and the whole body of an answer. */
class NexusHttpResponse(
    val status: Int,
    val body: ByteArray,
)

/**
 * Sends one request: the iPhone app's `HTTPClient` protocol. Any status is an answer, not a failure. A request that
 * got no answer throws an [IOException]; one cancelled by something other than the caller throws
 * [NexusException.Cancelled]. Cancelling the calling coroutine aborts the request and resumes with
 * `CancellationException`.
 */
fun interface NexusTransport {
    suspend fun execute(request: NexusHttpRequest): NexusHttpResponse
}

/** [NexusTransport] over OkHttp. */
class OkHttpNexusTransport(private val client: OkHttpClient) : NexusTransport {
    override suspend fun execute(request: NexusHttpRequest): NexusHttpResponse {
        val call = client.newCall(request.toOkHttp())
        return suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        // When the caller was cancelled, its continuation is already resumed with CancellationException
                        // and this resume is dropped. Otherwise a cancelled call was cancelled by someone else.
                        continuation.resumeWithException(if (call.isCanceled()) NexusException.Cancelled() else e)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        val answer = try {
                            response.use { NexusHttpResponse(it.code, it.body.bytes()) }
                        } catch (e: IOException) {
                            onFailure(call, e)
                            return
                        }
                        continuation.resume(answer)
                    }
                },
            )
        }
    }

    private fun NexusHttpRequest.toOkHttp(): Request {
        val builder = Request.Builder().url(url).headers(headers.toHeaders())
        if (body != null) {
            builder.method(method, body.toRequestBody(headers[CONTENT_TYPE]?.toMediaType()))
        } else {
            builder.method(method, null)
        }
        return builder.build()
    }

    companion object {
        private const val CONTENT_TYPE = "Content-Type"

        /**
         * The iPhone app's `timeoutInterval = 20`: `URLRequest`'s timeout is an idle timeout (no data for that long),
         * which OkHttp's connect, read and write timeouts are; there is no limit on the whole call, as on iOS.
         */
        const val TIMEOUT_SECONDS = 20L

        /** The client the app uses. Tests build their own with shorter timeouts. */
        fun defaultClient(): OkHttpClient =
            OkHttpClient.Builder()
                .connectTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .readTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .writeTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .build()
    }
}
