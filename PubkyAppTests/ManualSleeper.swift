import Foundation
import os
@testable import PubkyApp

/// A `DebounceSleep` the test ends by hand, so a debounce is neither slept through nor raced: `sleep` suspends
/// until `fire()` and throws `CancellationError` when its task is cancelled, like `Task.sleep`.
final class ManualSleeper: Sendable {
    private struct Waiter: Sendable {
        let id: UUID
        let continuation: CheckedContinuation<Void, any Error>
    }

    private struct Arrival: Sendable {
        let count: Int
        let continuation: CheckedContinuation<Void, Never>
    }

    private struct State: Sendable {
        var waiters: [Waiter] = []
        var durations: [Duration] = []
        var arrivals: [Arrival] = []
    }

    private let state = OSAllocatedUnfairLock(initialState: State())

    var sleep: DebounceSleep { { [self] duration in try await wait(duration) } }

    /// Every duration asked for so far, in call order (cancelled sleeps included).
    var requested: [Duration] { state.withLock { $0.durations } }

    /// Sleeps that have neither been fired nor cancelled.
    var waiting: Int { state.withLock { $0.waiters.count } }

    /// Ends every sleep that is waiting.
    func fire() {
        let woken = state.withLock { state -> [Waiter] in
            defer { state.waiters = [] }
            return state.waiters
        }
        woken.forEach { $0.continuation.resume() }
    }

    /// Suspends until `count` sleeps have been asked for; no polling. A test that never gets there is stopped by
    /// its time limit.
    func waitUntilRequested(_ count: Int) async {
        await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
            let reached = state.withLock { state -> Bool in
                if state.durations.count >= count { return true }
                state.arrivals.append(Arrival(count: count, continuation: continuation))
                return false
            }
            if reached { continuation.resume() }
        }
    }

    private func wait(_ duration: Duration) async throws {
        let id = UUID()
        try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, any Error>) in
                let outcome = state.withLock { state -> (cancelled: Bool, arrived: [Arrival]) in
                    state.durations.append(duration)
                    let arrived = state.arrivals.filter { $0.count <= state.durations.count }
                    state.arrivals.removeAll { $0.count <= state.durations.count }
                    if Task.isCancelled { return (true, arrived) }
                    state.waiters.append(Waiter(id: id, continuation: continuation))
                    return (false, arrived)
                }
                outcome.arrived.forEach { $0.continuation.resume() }
                if outcome.cancelled { continuation.resume(throwing: CancellationError()) }
            }
        } onCancel: {
            let cancelled = state.withLock { state -> Waiter? in
                guard let index = state.waiters.firstIndex(where: { $0.id == id }) else { return nil }
                return state.waiters.remove(at: index)
            }
            cancelled?.continuation.resume(throwing: CancellationError())
        }
    }
}
