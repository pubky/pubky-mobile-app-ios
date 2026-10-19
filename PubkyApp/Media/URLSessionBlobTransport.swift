import Foundation
import os

extension URLSessionConfiguration {
    /// The configuration of the only session that ever carries a homeserver session cookie: no cookie jar, no cache, no
    /// credential store, a User-Agent but never a Cookie in the shared headers, bounded timeouts, TLS 1.2 or later. A
    /// new instance every call, so a test can add URLProtocol stubs to its own copy.
    static func homeserverUploads() -> URLSessionConfiguration {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.httpCookieStorage = nil
        configuration.httpShouldSetCookies = false
        configuration.httpCookieAcceptPolicy = .never
        configuration.urlCredentialStorage = nil
        configuration.urlCache = nil
        configuration.requestCachePolicy = .reloadIgnoringLocalCacheData
        configuration.httpAdditionalHeaders = ["User-Agent": UserAgent.value]
        // Idle timeout: bandwidth throttling slows a request down, it never stalls it for a minute.
        configuration.timeoutIntervalForRequest = 60
        // Whole task: the largest file specs allows (100 MiB) over a slow uplink; the 60 s idle timeout catches a stall.
        configuration.timeoutIntervalForResource = 3600
        // Fail fast; the user retries.
        configuration.waitsForConnectivity = false
        configuration.tlsMinimumSupportedProtocolVersion = .TLSv12
        configuration.httpMaximumConnectionsPerHost = 2
        return configuration
    }
}

extension URLSession {
    /// The upload session. Never `URLSession.shared`, never the Nexus client's session (which has a jar and a cache),
    /// never a background session (those follow redirects without asking the delegate).
    static func homeserverUploads(policy: TransportSecurityPolicy = .production, configuration: URLSessionConfiguration = .homeserverUploads()) -> URLSession {
        URLSession(configuration: configuration, delegate: HomeserverSessionDelegate(trust: HomeserverTrust(policy: policy)), delegateQueue: nil)
    }
}

/// Fallback for a task without its own delegate (the transport gives every task an `UploadTaskDelegate`, so none today):
/// refuses redirects, stops 1xx hand-offs and answers server-trust challenges the same way.
///
/// It deliberately implements only the **task-level** challenge method. URLSession sends server-trust challenges to a
/// session-level `urlSession(_:didReceive:)` when one exists, which would bypass the task delegate that records a
/// rejection; without it they reach the task's delegate first, and this one only when a task has none.
final class HomeserverSessionDelegate: NSObject, URLSessionTaskDelegate, Sendable {
    let trust: HomeserverTrust

    init(trust: HomeserverTrust) {
        self.trust = trust
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse, newRequest request: URLRequest) async -> URLRequest? {
        nil
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didReceive challenge: URLAuthenticationChallenge) async -> (URLSession.AuthChallengeDisposition, URLCredential?) {
        let answer = trust.disposition(for: challenge)
        return (answer.disposition, answer.credential)
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didReceiveInformationalResponse response: HTTPURLResponse) {
        if UploadTaskDelegate.isHandOff(response.statusCode) { task.cancel() }
    }
}

/// One task's delegate: refuses redirects, evaluates trust, forwards upload progress and caps the response body. Its
/// mutable state is behind a lock, so it is checked `Sendable`.
final class UploadTaskDelegate: NSObject, URLSessionDataDelegate, Sendable {
    /// How much of a response body is kept and read.
    struct Limits: Sendable {
        /// Bytes kept (the prefix error payloads carry, or the `/info` JSON).
        let keep: Int
        /// Bytes received after which the task is cancelled.
        let cap: Int
        /// Cancel at once when `Content-Length` already says more than `cap`. Off for HEAD, whose `Content-Length`
        /// is the size of the resource, not of a body.
        let checksDeclaredLength: Bool

        static let put = Limits(keep: 256, cap: 64 * 1024, checksDeclaredLength: true)
        static let info = Limits(keep: 16 * 1024, cap: 16 * 1024, checksDeclaredLength: true)
        static let head = Limits(keep: 0, cap: 0, checksDeclaredLength: false)
        /// A listing page: 500 lines of about 100 bytes, with room to spare. A page cut at the cap fails.
        static let list = Limits(keep: 1 << 20, cap: 1 << 20, checksDeclaredLength: true)
    }

    /// How the task ended, in Sendable pieces (header names lower-cased).
    struct Outcome: Sendable {
        var status: Int?
        var headers: [String: String] = [:]
        var body = Data()
        /// `nil` when the task completed without an error; a non-URLError is `.unknown`.
        var errorCode: URLError.Code?
        /// The body went over `Limits.cap` and the task was cancelled for it: the status is still the answer.
        var bodyTruncated = false
        /// The anchored trust evaluation failed, which surfaces as `-999`.
        var trustRejected = false
        /// A 1xx other than 100 (resumable uploads' `104 Upload Resumption Supported`) stopped the task.
        var informational: Int?
    }

    private struct State: Sendable {
        var outcome = Outcome()
        var received = 0
        var finished = false
        var waiter: CheckedContinuation<Outcome, Never>?
    }

    private let trust: HomeserverTrust
    private let limits: Limits
    private let progress: UploadProgress?
    private let state = OSAllocatedUnfairLock(initialState: State())

    init(trust: HomeserverTrust, limits: Limits, progress: UploadProgress? = nil) {
        self.trust = trust
        self.limits = limits
        self.progress = progress
    }

    /// Suspends until the task completes. Resumed exactly once, from `didCompleteWithError` or here if it already ran.
    func outcome() async -> Outcome {
        await withCheckedContinuation { (continuation: CheckedContinuation<Outcome, Never>) in
            let done = state.withLock { state -> Outcome? in
                if state.finished { return state.outcome }
                state.waiter = continuation
                return nil
            }
            if let done { continuation.resume(returning: done) }
        }
    }

    // MARK: URLSessionTaskDelegate

    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse, newRequest request: URLRequest) async -> URLRequest? {
        // URLSession would forward the hand-set Cookie and the whole body to wherever `Location` points.
        nil
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didReceive challenge: URLAuthenticationChallenge) async -> (URLSession.AuthChallengeDisposition, URLCredential?) {
        let answer = trust.disposition(for: challenge)
        if answer.rejected { state.withLock { $0.outcome.trustRejected = true } }
        return (answer.disposition, answer.credential)
    }

    /// Defence in depth. An upload task (from a file or a stream) is a resumable upload in Apple's draft: after a
    /// `104 Upload Resumption Supported` with a `Location`, URLSession sends a HEAD to that Location, on any host and
    /// with the hand-set Cookie, without asking the redirect delegate. This callback only notifies, asynchronously, so
    /// cancelling here cannot reliably stop that HEAD. The real protection is that the PUT is a data task with the body in
    /// memory, which URLSession never treats as resumable; this only makes sure a stray 1xx ends the task and is reported
    /// like a refused redirect.
    func urlSession(_ session: URLSession, task: URLSessionTask, didReceiveInformationalResponse response: HTTPURLResponse) {
        let status = response.statusCode
        guard Self.isHandOff(status) else { return }
        state.withLock { $0.outcome.informational = status }
        task.cancel()
    }

    /// Every 1xx but `100 Continue` (which URLSession does not send for, but costs nothing to let pass).
    static func isHandOff(_ status: Int) -> Bool {
        (101...199).contains(status)
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didSendBodyData bytesSent: Int64, totalBytesSent: Int64, totalBytesExpectedToSend: Int64) {
        progress?(totalBytesSent, totalBytesExpectedToSend)
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: (any Error)?) {
        let code: URLError.Code? = error.map { ($0 as? URLError)?.code ?? .unknown }
        let resume = state.withLock { state -> (CheckedContinuation<Outcome, Never>, Outcome)? in
            guard !state.finished else { return nil }
            state.finished = true
            state.outcome.errorCode = code
            guard let waiter = state.waiter else { return nil }
            state.waiter = nil
            return (waiter, state.outcome)
        }
        if case let (waiter, outcome)? = resume { waiter.resume(returning: outcome) }
    }

    // MARK: URLSessionDataDelegate

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive response: URLResponse) async -> URLSession.ResponseDisposition {
        let http = response as? HTTPURLResponse
        let status = http?.statusCode
        let headers = Self.headers(of: http)
        let tooLong = limits.checksDeclaredLength && response.expectedContentLength > Int64(limits.cap)
        state.withLock { state in
            state.outcome.status = status
            state.outcome.headers = headers
            if tooLong { state.outcome.bodyTruncated = true }
        }
        return tooLong ? .cancel : .allow
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        let keep = limits.keep
        let cap = limits.cap
        let overCap = state.withLock { state -> Bool in
            state.received += data.count
            let room = keep - state.outcome.body.count
            if room > 0 { state.outcome.body.append(data.prefix(room)) }
            guard state.received > cap else { return false }
            state.outcome.bodyTruncated = true
            return true
        }
        if overCap { dataTask.cancel() }
    }

    private static func headers(of response: HTTPURLResponse?) -> [String: String] {
        var headers: [String: String] = [:]
        for (key, value) in response?.allHeaderFields ?? [:] {
            guard let name = key as? String else { continue }
            headers[name.lowercased()] = value as? String ?? "\(value)"
        }
        return headers
    }
}

/// The URLSession transport (architecture.md, Binary uploads). Every request runs as a data task with a per-task
/// delegate, never through the async `upload(for:…)`/`data(for:)`, which buffer the whole response body and skip the
/// delegate's data callbacks.
///
/// The PUT body is the file, mapped, and sent as a data task, not as an upload task from the file: an upload task is a
/// resumable upload (`Upload-Draft-Interop-Version`, `Upload-Complete`), which a server can hand to another URL with a
/// `104` that URLSession follows with the cookie before any delegate can stop it. The file is mapped from disk, so a
/// 100 MiB body is never copied into memory.
final class URLSessionBlobTransport: BlobTransport {
    private let session: URLSession
    private let builder: StorageRequestBuilder
    private let trust: HomeserverTrust

    init(session: URLSession, builder: StorageRequestBuilder) {
        self.session = session
        self.builder = builder
        self.trust = HomeserverTrust(policy: builder.policy)
    }

    func info(at endpoint: HomeserverEndpoint) async -> ProbeResponse {
        let request: URLRequest
        do {
            request = try builder.info(at: endpoint)
        } catch {
            return Self.refused(error)
        }
        let outcome = await run(UploadTaskDelegate(trust: trust, limits: .info)) { session.dataTask(with: request) }
        var response = Self.probe(outcome)
        // An oversized body ends as a cancelled task, so it has an error code too: no features.
        if response.errorCode == nil, response.status == 200, let info = try? JSONDecoder().decode(InfoPayload.self, from: outcome.body) {
            response.features = Set(info.features)
        }
        return response
    }

    func head(_ upload: BlobUpload, at storage: ResolvedStorage) async -> ProbeResponse {
        let request: URLRequest
        do {
            request = try builder.head(upload, at: storage)
        } catch {
            return Self.refused(error)
        }
        return Self.probe(await run(UploadTaskDelegate(trust: trust, limits: .head)) { session.dataTask(with: request) })
    }

    /// A probe's outcome as reported: the trust rule as for PUTs, and the final status even when the task then failed.
    private static func probe(_ outcome: UploadTaskDelegate.Outcome) -> ProbeResponse {
        let errorCode = outcome.errorCode.map { code -> URLError.Code in outcome.trustRejected ? .serverCertificateUntrusted : code }
        return ProbeResponse(status: outcome.informational ?? outcome.status, errorCode: errorCode, refused: nil, etag: outcome.headers["etag"], features: nil)
    }

    private static func refused(_ error: BlobTransportError) -> ProbeResponse {
        guard case .invalidRequest(let reason) = error else { return ProbeResponse(errorCode: .unknown) }
        return ProbeResponse(refused: reason)
    }

    func put(
        _ upload: BlobUpload,
        cookie: SessionCookie,
        at storage: ResolvedStorage,
        progress: UploadProgress?
    ) async throws(BlobTransportError) -> PutOutcome {
        var request = try builder.put(upload, cookie: cookie, at: storage)
        // The allow-rule once more, right before the cookie leaves.
        guard request.url?.host(percentEncoded: false)?.lowercased() == storage.endpoint.host else { throw .invalidRequest(.hostMismatch) }
        guard !Task.isCancelled else { throw .cancelled }
        do {
            request.httpBody = try BlobFile.contents(of: upload.fileURL)
        } catch {
            throw .transport(.cannotOpenFile)
        }
        let outcome = await run(UploadTaskDelegate(trust: trust, limits: .put, progress: progress)) { session.dataTask(with: request) }
        let status = try Self.status(of: outcome)
        switch status {
        case 201: return .created
        case 200...299: return .accepted(status: status)
        case 300...399: throw .redirect(status: status)
        default:
            throw .http(
                status: status,
                contentType: outcome.headers["content-type"],
                bodyPrefix: Self.prefix(of: outcome.body)
            )
        }
    }

    func listPage(owner: String, cursor: String?, limit: Int, at storage: ResolvedStorage) async throws(BlobTransportError) -> [String] {
        let request = try builder.list(owner: owner, cursor: cursor, limit: limit, at: storage)
        guard !Task.isCancelled else { throw .cancelled }
        let outcome = await run(UploadTaskDelegate(trust: trust, limits: .list)) { session.dataTask(with: request) }
        // A listing cut at the cap would leave files out of a deletion.
        if outcome.bodyTruncated { throw .transport(.dataLengthExceedsMaximum) }
        let status = try Self.status(of: outcome)
        switch status {
        case 200: return Self.lines(of: outcome.body)
        case 300...399: throw .redirect(status: status)
        default: throw .http(status: status, contentType: outcome.headers["content-type"], bodyPrefix: Self.prefix(of: outcome.body))
        }
    }

    /// pubky 0.10 `ListBuilder.send`'s parse: lossy UTF-8, one entry per line, trimmed, empty lines skipped.
    static func lines(of body: Data) -> [String] {
        String(decoding: body, as: UTF8.self)
            .split(whereSeparator: \.isNewline)
            .map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }
            .filter { !$0.isEmpty }
    }

    /// At most 256 bytes of the body as text. A character cut in half becomes U+FFFD (3 bytes), so the text is trimmed
    /// again after decoding.
    static func prefix(of body: Data) -> String {
        var text = String(decoding: body.prefix(256), as: UTF8.self)
        while text.utf8.count > 256 { text.removeLast() }
        return text
    }

    /// The status a task ended with, or the error it ended with. A body over the cap still has its status; a trust
    /// rejection is an untrusted certificate, not a cancellation.
    static func status(of outcome: UploadTaskDelegate.Outcome) throws(BlobTransportError) -> Int {
        // Before anything else: a hand-off was stopped, whatever the task ended with.
        if let informational = outcome.informational { throw .redirect(status: informational) }
        if let code = outcome.errorCode {
            if outcome.bodyTruncated, let status = outcome.status { return status }
            if outcome.trustRejected { throw .transport(.serverCertificateUntrusted) }
            if code == .cancelled { throw .cancelled }
            throw .transport(code)
        }
        guard let status = outcome.status else { throw .transport(.badServerResponse) }
        return status
    }

    /// Starts the task with `delegate` and waits for it. Cancelling the calling task cancels the URLSession task, whose
    /// completion is still the single resume point.
    private func run(_ delegate: UploadTaskDelegate, makeTask: () -> URLSessionTask) async -> UploadTaskDelegate.Outcome {
        let handle = TaskHandle()
        return await withTaskCancellationHandler {
            let task = makeTask()
            task.delegate = delegate
            handle.start(task)
            return await delegate.outcome()
        } onCancel: {
            handle.cancel()
        }
    }

    private struct InfoPayload: Decodable {
        let features: [String]
    }
}

/// The URLSession task of one request, cancellable from a cancellation handler that may run before it exists.
private final class TaskHandle: Sendable {
    private struct State {
        var task: URLSessionTask?
        var cancelled = false
    }

    private let state = OSAllocatedUnfairLock(initialState: State())

    /// Resumes `task`, or cancels it at once when the caller was cancelled before it started.
    func start(_ task: URLSessionTask) {
        let cancelled = state.withLock { state -> Bool in
            state.task = task
            return state.cancelled
        }
        task.resume()
        if cancelled { task.cancel() }
    }

    func cancel() {
        let task = state.withLock { state -> URLSessionTask? in
            state.cancelled = true
            return state.task
        }
        task?.cancel()
    }
}
