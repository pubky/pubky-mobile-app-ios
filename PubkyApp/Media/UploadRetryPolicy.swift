import Foundation

/// Retries of an idempotent blob PUT (§6.2 of the upload plan). The blob is content-addressed, so sending it again is
/// safe; the caller decides whether a HEAD may still skip it (only before the first attempt).
struct UploadRetryPolicy: Sendable {
    /// Per blob PUT, the first attempt included.
    var maxAttempts = 3
    /// 1 s, 2 s, 4 s … before jitter.
    var baseDelay: Duration = .seconds(1)
    var maxDelay: Duration = .seconds(20)
    /// A longer `Retry-After` is surfaced to the user instead of waited out.
    var maxRetryAfter: Duration = .seconds(60)

    /// Whether a failed attempt is worth another one.
    enum Decision: Equatable, Sendable {
        case stop
        /// `retryAfter` is the server's `Retry-After`, when it sent one.
        case retry(retryAfter: Duration?)
    }

    /// The transport-level classes that may succeed on another attempt: throttling (429), locks (412/423 that did not
    /// answer our own `If-None-Match`, which the transport already turned into success), timeouts, gateway and
    /// Cloudflare errors, and connection-level URL errors. Everything else is final.
    static func decision(for error: BlobTransportError) -> Decision {
        switch error {
        case .http(let status, _, _, let retryAfter):
            switch status {
            case 429: return .retry(retryAfter: retryAfter)
            case 408, 412, 423, 500, 502, 503, 504, 520...527, 530: return .retry(retryAfter: nil)
            default: return .stop
            }
        case .transport(let code):
            return retryableURLErrors.contains(code) ? .retry(retryAfter: nil) : .stop
        case .invalidRequest, .redirect, .cancelled:
            return .stop
        }
    }

    static let retryableURLErrors: Set<URLError.Code> = [
        .timedOut, .networkConnectionLost, .cannotConnectToHost, .cannotFindHost, .dnsLookupFailed, .notConnectedToInternet,
    ]

    /// The wait before attempt `attempt` (2 is the first retry): `min(maxDelay, baseDelay × 2^(attempt-2)) × jitter`,
    /// or `Retry-After` when that is longer. `nil` means do not retry: no attempts left, or a `Retry-After` longer than
    /// `maxRetryAfter`.
    func delay(beforeAttempt attempt: Int, retryAfter: Duration?, jitter: Double) -> Duration? {
        guard attempt >= 2, attempt <= maxAttempts else { return nil }
        if let retryAfter, retryAfter > maxRetryAfter { return nil }
        let doubling = baseDelay * (1 << min(attempt - 2, 20))
        let backoff = min(maxDelay, doubling) * min(max(jitter, 0.5), 1.0)
        guard let retryAfter else { return backoff }
        return max(retryAfter, backoff)
    }

    /// Runs `attempt` (numbered from 1) until it succeeds, fails for good, or runs out of attempts. Before each retry
    /// it sleeps through `sleep` (so tests end the wait by hand) and checks `isCurrent` (the session epoch): a stale
    /// session or a cancelled task ends it with `.cancelled` and sends nothing more.
    func run<T: Sendable>(
        sleep: DebounceSleep,
        jitter: @Sendable () -> Double = { Double.random(in: 0.5...1.0) },
        isCurrent: @Sendable () -> Bool = { true },
        _ attempt: (Int) async throws(BlobTransportError) -> T
    ) async throws(BlobTransportError) -> T {
        var number = 1
        while true {
            guard isCurrent(), !Task.isCancelled else { throw .cancelled }
            do {
                return try await attempt(number)
            } catch {
                guard case .retry(let retryAfter) = Self.decision(for: error),
                      let wait = delay(beforeAttempt: number + 1, retryAfter: retryAfter, jitter: jitter())
                else { throw error }
                do { try await sleep(wait) } catch { throw .cancelled }
                number += 1
            }
        }
    }
}

/// `Retry-After`: delta-seconds or an HTTP-date (RFC 9110 §10.2.3).
enum RetryAfter {
    static func parse(_ value: String?, now: Date) -> Duration? {
        guard let value = value?.trimmingCharacters(in: .whitespaces), !value.isEmpty else { return nil }
        if value.allSatisfy({ $0.isASCII && $0.isNumber }) {
            guard let seconds = Int(value) else { return nil }
            return .seconds(seconds)
        }
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "en_US_POSIX")
        formatter.timeZone = TimeZone(identifier: "GMT")
        formatter.dateFormat = "EEE, dd MMM yyyy HH:mm:ss 'GMT'"
        guard let date = formatter.date(from: value) else { return nil }
        return .seconds(max(0, date.timeIntervalSince(now).rounded(.up)))
    }
}
