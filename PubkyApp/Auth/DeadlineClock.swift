import Foundation
import os

/// Wall-clock source for attempt deadlines.
///
/// Backed by `ContinuousClock` in production so time spent suspended in the background still
/// counts toward the deadline (`SuspendingClock` would not). Tests inject `ManualDeadlineClock`.
protocol DeadlineClock: Sendable {
    var now: ContinuousClock.Instant { get }
    /// Returns once `now >= instant`, or throws `CancellationError` when the task is cancelled.
    func sleep(until instant: ContinuousClock.Instant) async throws
}

struct SystemDeadlineClock: DeadlineClock {
    var now: ContinuousClock.Instant { ContinuousClock.now }

    func sleep(until instant: ContinuousClock.Instant) async throws {
        try await ContinuousClock().sleep(until: instant)
    }
}

/// A clock tests advance by hand. `sleep(until:)` polls so callers wake after `advance(by:)`.
final class ManualDeadlineClock: DeadlineClock {
    private let current: OSAllocatedUnfairLock<ContinuousClock.Instant>

    init(now: ContinuousClock.Instant = ContinuousClock.now) {
        current = OSAllocatedUnfairLock(initialState: now)
    }

    var now: ContinuousClock.Instant { current.withLock { $0 } }

    func advance(by duration: Duration) {
        current.withLock { $0 = $0.advanced(by: duration) }
    }

    func sleep(until instant: ContinuousClock.Instant) async throws {
        while now < instant {
            try Task.checkCancellation()
            try await Task.sleep(for: .milliseconds(5))
        }
    }
}
