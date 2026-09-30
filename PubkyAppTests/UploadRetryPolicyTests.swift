import Foundation
import os
import Testing
@testable import PubkyApp

/// §6.2 of the upload plan: backoff, jitter, `Retry-After`, what is retried, and how a wait ends.
struct UploadRetryPolicyTests {
    private let policy = UploadRetryPolicy()
    private let unavailable = BlobTransportError.http(status: 503, contentType: "text/plain", bodyPrefix: "x", retryAfter: nil)

    @Test func delaysDoubleUpToTheCapAndStopAfterTheLastAttempt() {
        #expect(policy.delay(beforeAttempt: 2, retryAfter: nil, jitter: 1.0) == .seconds(1))
        #expect(policy.delay(beforeAttempt: 3, retryAfter: nil, jitter: 1.0) == .seconds(2))
        #expect(policy.delay(beforeAttempt: 4, retryAfter: nil, jitter: 1.0) == nil, "three attempts in all")
        #expect(policy.delay(beforeAttempt: 1, retryAfter: nil, jitter: 1.0) == nil)

        let long = UploadRetryPolicy(maxAttempts: 10)
        #expect(long.delay(beforeAttempt: 7, retryAfter: nil, jitter: 1.0) == .seconds(20), "32 s capped at 20 s")
    }

    @Test func jitterStaysBetweenHalfAndWhole() {
        #expect(policy.delay(beforeAttempt: 3, retryAfter: nil, jitter: 0.5) == .seconds(1))
        #expect(policy.delay(beforeAttempt: 3, retryAfter: nil, jitter: 0.1) == .seconds(1), "clamped to 0.5")
        #expect(policy.delay(beforeAttempt: 3, retryAfter: nil, jitter: 3.0) == .seconds(2), "clamped to 1.0")
    }

    @Test func retryAfterWinsWhenLongerAndIsSurfacedWhenTooLong() {
        #expect(policy.delay(beforeAttempt: 2, retryAfter: .seconds(30), jitter: 1.0) == .seconds(30))
        #expect(policy.delay(beforeAttempt: 3, retryAfter: .seconds(1), jitter: 1.0) == .seconds(2), "backoff when longer")
        #expect(policy.delay(beforeAttempt: 2, retryAfter: .seconds(60), jitter: 1.0) == .seconds(60))
        #expect(policy.delay(beforeAttempt: 2, retryAfter: .seconds(61), jitter: 1.0) == nil, "over a minute: tell the user")
    }

    @Test func onlyTransientClassesAreRetried() {
        for status in [408, 412, 423, 429, 500, 502, 503, 504, 520, 527, 530] {
            #expect(UploadRetryPolicy.decision(for: .http(status: status, contentType: nil, bodyPrefix: "", retryAfter: nil)) == .retry(retryAfter: nil), "\(status)")
        }
        for status in [400, 401, 403, 404, 409, 413, 418, 501, 507] {
            #expect(UploadRetryPolicy.decision(for: .http(status: status, contentType: nil, bodyPrefix: "", retryAfter: nil)) == .stop, "\(status)")
        }
        #expect(UploadRetryPolicy.decision(for: .http(status: 429, contentType: nil, bodyPrefix: "", retryAfter: .seconds(5))) == .retry(retryAfter: .seconds(5)))
        #expect(UploadRetryPolicy.decision(for: .transport(.timedOut)) == .retry(retryAfter: nil))
        #expect(UploadRetryPolicy.decision(for: .transport(.notConnectedToInternet)) == .retry(retryAfter: nil))
        for final in [BlobTransportError.transport(.serverCertificateUntrusted), .transport(.dataNotAllowed), .redirect(status: 307), .cancelled, .invalidRequest(.badBlobID)] {
            #expect(UploadRetryPolicy.decision(for: final) == .stop, "\(final)")
        }
    }

    @Test func retryAfterParsesSecondsAndDates() throws {
        let now = try #require(ISO8601DateFormatter().date(from: "1994-11-06T08:49:00Z"))
        #expect(RetryAfter.parse("120", now: now) == .seconds(120))
        #expect(RetryAfter.parse(" 5 ", now: now) == .seconds(5))
        #expect(RetryAfter.parse("Sun, 06 Nov 1994 08:49:37 GMT", now: now) == .seconds(37))
        #expect(RetryAfter.parse("Sun, 06 Nov 1994 08:48:00 GMT", now: now) == .zero, "a date in the past is no wait")
        #expect(RetryAfter.parse(nil, now: now) == nil)
        #expect(RetryAfter.parse("soon", now: now) == nil)
        #expect(RetryAfter.parse("-3", now: now) == nil)
    }

    // MARK: Running

    @Test(.timeLimit(.minutes(1))) func aTransientFailureIsRetriedAfterTheBackoff() async throws {
        let sleeper = ManualSleeper()
        let attempts = OSAllocatedUnfairLock(initialState: 0)
        let unavailable = unavailable
        let policy = policy
        let task = Task {
            try await policy.run(sleep: sleeper.sleep, jitter: { 1.0 }) { (number: Int) throws(BlobTransportError) -> Int in
                attempts.withLock { $0 += 1 }
                if number < 3 { throw unavailable }
                return number
            }
        }
        await sleeper.waitUntilRequested(1)
        sleeper.fire()
        await sleeper.waitUntilRequested(2)
        sleeper.fire()
        #expect(try await task.value == 3)
        #expect(sleeper.requested == [.seconds(1), .seconds(2)])
        #expect(attempts.withLock { $0 } == 3)
    }

    @Test func aFinalFailureIsNotRetried() async {
        let sleeper = ManualSleeper()
        let attempts = OSAllocatedUnfairLock(initialState: 0)
        do {
            _ = try await policy.run(sleep: sleeper.sleep) { (_: Int) throws(BlobTransportError) -> Int in
                attempts.withLock { $0 += 1 }
                throw .http(status: 403, contentType: "text/plain", bodyPrefix: "User is disabled", retryAfter: nil)
            }
            Issue.record("expected a failure")
        } catch {
            #expect(error == .http(status: 403, contentType: "text/plain", bodyPrefix: "User is disabled", retryAfter: nil))
        }
        #expect(attempts.withLock { $0 } == 1)
        #expect(sleeper.requested.isEmpty)
    }

    @Test func runningOutOfAttemptsSurfacesTheLastError() async {
        let sleeper = ManualSleeper()
        let attempts = OSAllocatedUnfairLock(initialState: 0)
        let unavailable = unavailable
        let task = Task {
            try await UploadRetryPolicy(maxAttempts: 2).run(sleep: sleeper.sleep, jitter: { 1.0 }) { (_: Int) throws(BlobTransportError) -> Int in
                attempts.withLock { $0 += 1 }
                throw unavailable
            }
        }
        await sleeper.waitUntilRequested(1)
        sleeper.fire()
        #expect(await failure(of: task) == unavailable)
        #expect(attempts.withLock { $0 } == 2)
    }

    @Test(.timeLimit(.minutes(1))) func cancellingDuringTheWaitEndsWithCancelledAndSendsNothingMore() async {
        let sleeper = ManualSleeper()
        let attempts = OSAllocatedUnfairLock(initialState: 0)
        let unavailable = unavailable
        let policy = policy
        let task = Task {
            try await policy.run(sleep: sleeper.sleep) { (_: Int) throws(BlobTransportError) -> Int in
                attempts.withLock { $0 += 1 }
                throw unavailable
            }
        }
        await sleeper.waitUntilRequested(1)
        task.cancel()
        #expect(await failure(of: task) == .cancelled)
        #expect(attempts.withLock { $0 } == 1)
    }

    @Test(.timeLimit(.minutes(1))) func aStaleSessionAfterTheWaitSendsNothingMore() async {
        let sleeper = ManualSleeper()
        let attempts = OSAllocatedUnfairLock(initialState: 0)
        let current = OSAllocatedUnfairLock(initialState: true)
        let unavailable = unavailable
        let policy = policy
        let task = Task {
            try await policy.run(sleep: sleeper.sleep, isCurrent: { current.withLock { $0 } }) { (_: Int) throws(BlobTransportError) -> Int in
                attempts.withLock { $0 += 1 }
                throw unavailable
            }
        }
        await sleeper.waitUntilRequested(1)
        current.withLock { $0 = false }  // signed out during the backoff
        sleeper.fire()
        #expect(await failure(of: task) == .cancelled)
        #expect(attempts.withLock { $0 } == 1)
    }

    /// The transport error a task ended with; `nil` when it succeeded or failed with anything else.
    private func failure(of task: Task<Int, any Error>) async -> BlobTransportError? {
        do {
            _ = try await task.value
            return nil
        } catch let error as BlobTransportError {
            return error
        } catch {
            return nil
        }
    }
}
