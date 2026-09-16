import Foundation

/// A single long-lived `Thread` that executes jobs strictly in FIFO order.
///
/// pubky-core-ffi functions are synchronous and each one runs a Tokio `block_on`; they must never
/// run on the main actor or on Swift's cooperative thread pool. The general lane hosts the calls
/// that are expected to return promptly (`startCookieAuthFlow`, `revalidateSession`, `signOut`).
final class SerialLane: @unchecked Sendable {
    private let condition = NSCondition()
    private var queue: [@Sendable () -> Void] = []
    private var isStopped = false

    init(name: String) {
        let thread = Thread { [self] in self.drain() }
        thread.name = name
        thread.qualityOfService = .userInitiated
        thread.start()
    }

    deinit {
        condition.lock()
        isStopped = true
        condition.broadcast()
        condition.unlock()
    }

    /// Runs `body` on the lane thread and resumes the caller with its result.
    func run<T: Sendable>(_ body: @escaping @Sendable () -> T) async -> T {
        await withCheckedContinuation { (continuation: CheckedContinuation<T, Never>) in
            enqueue { continuation.resume(returning: body()) }
        }
    }

    private func enqueue(_ job: @escaping @Sendable () -> Void) {
        condition.lock()
        queue.append(job)
        condition.signal()
        condition.unlock()
    }

    private func drain() {
        while true {
            condition.lock()
            while queue.isEmpty, !isStopped {
                condition.wait()
            }
            if isStopped, queue.isEmpty {
                condition.unlock()
                return
            }
            let job = queue.removeFirst()
            condition.unlock()
            job()
        }
    }
}

/// Runs one job on a dedicated, throwaway `Thread`.
///
/// Used for `awaitCookieAuthApproval`, which can block for the rest of the process lifetime when
/// nobody approves. Each call gets its own thread so a blocked await never starves the general
/// lane; `PubkyAuthService` caps how many of these may be outstanding.
enum DetachedBlockingWorker {
    static func run<T: Sendable>(name: String, _ body: @escaping @Sendable () -> T) async -> T {
        await withCheckedContinuation { (continuation: CheckedContinuation<T, Never>) in
            let thread = Thread { continuation.resume(returning: body()) }
            thread.name = name
            thread.qualityOfService = .userInitiated
            thread.start()
        }
    }
}
