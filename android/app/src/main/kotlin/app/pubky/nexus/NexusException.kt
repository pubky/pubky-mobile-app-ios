package app.pubky.nexus

/**
 * Why a Nexus request failed: the iPhone app's `NexusError` (`PubkyApp/Nexus/NexusClient.swift`), case for case.
 *
 * A caller whose coroutine is cancelled gets Kotlin's own `CancellationException`, never one of these: the request is
 * aborted and the cancellation travels on as structured concurrency expects. [Cancelled] is only for a request that
 * something other than the caller cancelled while the caller still waited (the HTTP client shut down, say), which iOS
 * reports as `URLError.cancelled` and maps to `.cancelled`. Like iOS's, it is not a failure worth showing.
 */
sealed class NexusException(message: String, cause: Throwable? = null) : Exception(message, cause) {
    /** No answer: DNS, connection, TLS, timeout, or the body could not be read. */
    class Network(cause: Throwable? = null) : NexusException("Nexus could not be reached", cause)

    /** The request was cancelled by something other than the caller's own cancellation. */
    class Cancelled : NexusException("The Nexus request was cancelled")

    /** HTTP 404. */
    class NotFound : NexusException("Nexus answered 404")

    /** Any other status outside 200–299. */
    class BadStatus(val status: Int) : NexusException("Nexus answered $status")

    /** A 2xx answer whose body is not the expected JSON. [detail] never quotes it, and there is no cause, as the serializer's does. */
    class Decoding(val detail: String) : NexusException("Undecodable Nexus answer: $detail")

    /** A request body that could not be encoded. */
    class Encoding(cause: Throwable? = null) : NexusException("Could not encode the Nexus request", cause)
}
