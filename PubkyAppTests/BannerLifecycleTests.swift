import Foundation
import Testing
@testable import PubkyApp

/// The error banner's timer had no id: when a second error replaced the first while the banner showed, the timer was
/// not restarted, and (because a cancelled sleep fell through to `dismissError()`) the first one's timer cleared the
/// newer error early. Nothing was announced to VoiceOver (review L6).
@MainActor
struct BannerLifecycleTests {
    /// A sleep the test finishes by hand, so nothing waits on the clock.
    @MainActor
    private final class Gate {
        private var continuation: CheckedContinuation<Void, Error>?

        func sleep(_ duration: Duration) async throws {
            try await withTaskCancellationHandler {
                try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
                    if Task.isCancelled {
                        continuation.resume(throwing: CancellationError())
                    } else {
                        self.continuation = continuation
                    }
                }
            } onCancel: {
                Task { @MainActor in self.cancel() }
            }
        }

        func open() { continuation?.resume(); continuation = nil }
        private func cancel() { continuation?.resume(throwing: CancellationError()); continuation = nil }
    }

    private final class Log {
        var announced: [String] = []
        var dismissed: [String] = []
    }

    private func run(_ name: String, gate: Gate, log: Log) -> Task<Void, Never> {
        Task { @MainActor in
            await BannerLifecycle.run(announcing: name, lifetime: .seconds(5), announce: { log.announced.append($0) }, sleep: { try await gate.sleep($0) }, dismiss: { log.dismissed.append(name) })
        }
    }

    @Test func announcesTheMessageAndDismissesAfterTheLifetime() async {
        let gate = Gate(), log = Log()
        let task = run("first", gate: gate, log: log)
        await Task.yield()
        #expect(log.announced == ["first"], "VoiceOver hears it as it appears")
        #expect(log.dismissed.isEmpty)
        gate.open()
        await task.value
        #expect(log.dismissed == ["first"])
    }

    @Test func aBannerThatIsReplacedOrRemovedNeverDismissesAnything() async {
        let gate = Gate(), log = Log()
        let task = run("first", gate: gate, log: log)
        await Task.yield()
        task.cancel()
        await task.value
        #expect(log.dismissed.isEmpty, "a cancelled wait is not an expired one")
    }

    @Test func aSecondErrorGetsItsOwnTimerAndTheFirstCannotClearIt() async {
        let first = Gate(), second = Gate(), log = Log()
        let a = run("first", gate: first, log: log)
        await Task.yield()
        // What `.task(id: error)` does when the error changes: cancels the old task and starts a new one.
        a.cancel()
        let b = run("second", gate: second, log: log)
        await a.value
        await Task.yield()
        #expect(log.announced == ["first", "second"], "both are announced")
        #expect(log.dismissed.isEmpty, "the first one's timer did not dismiss the second error")
        second.open()
        await b.value
        #expect(log.dismissed == ["second"], "the second is dismissed after its own wait")
    }

    @Test func theMessageIsWhatTheBannerShows() {
        #expect(WriteErrorBanner.message(for: .notSignedIn, undone: true) == "Your session expired. Sign in again to save changes.")
        #expect(WriteErrorBanner.message(for: .homeserver("x"), undone: true).hasSuffix("Your change was undone."))
        #expect(WriteErrorBanner.message(for: .homeserver("x"), undone: false).contains("saved on this device"))
    }
}
