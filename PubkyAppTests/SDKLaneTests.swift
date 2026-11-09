import Foundation
import Testing
@testable import PubkyApp

/// Parks a lane's thread until `release()`: a call that never answers.
private final class Gate: @unchecked Sendable {
    private let semaphore = DispatchSemaphore(value: 0)

    /// Returns once `lane`'s thread is blocked, so every job enqueued afterwards is behind it.
    func park(_ lane: SerialLane) async {
        await withCheckedContinuation { (parked: CheckedContinuation<Void, Never>) in
            Task {
                await lane.run {
                    parked.resume()
                    self.semaphore.wait()
                }
            }
        }
    }

    func release() { semaphore.signal() }
}

/// Resumes a continuation once, whichever of the two racers gets there first.
private final class FirstResult<T: Sendable>: @unchecked Sendable {
    private let lock = NSLock()
    private var continuation: CheckedContinuation<T?, Never>?

    init(_ continuation: CheckedContinuation<T?, Never>) { self.continuation = continuation }

    func resume(_ value: T?) {
        let pending = lock.withLock { () -> CheckedContinuation<T?, Never>? in
            defer { continuation = nil }
            return continuation
        }
        pending?.resume(returning: value)
    }
}

/// Runs `body`; `nil` if it has not finished after `timeout`, so a call stuck behind a parked lane fails the
/// test instead of hanging it (a task group would wait for the stuck call too). The timeout only elapses when
/// the thing under test is broken.
private func finishes<T: Sendable>(within timeout: Duration = .seconds(5), _ body: @escaping @Sendable () async -> T) async -> T? {
    await withCheckedContinuation { (continuation: CheckedContinuation<T?, Never>) in
        let first = FirstResult(continuation)
        Task { first.resume(await body()) }
        Task {
            try? await Task.sleep(for: timeout)
            first.resume(nil)
        }
    }
}

struct SerialLaneTests {
    @Test func aParkedLaneDoesNotDelayAnother() async {
        let one = SerialLane(name: "test.one")
        let two = SerialLane(name: "test.two")
        let gate = Gate()
        await gate.park(one)

        let result = await finishes { await two.run { 42 } }
        #expect(result == 42, "the second lane answered while the first was parked")

        gate.release()
    }

    @Test func aLaneRunsItsJobsInOrder() async {
        let lane = SerialLane(name: "test.order")
        let log = LockedLog()
        async let a: Void = lane.run { log.append(1) }
        _ = await a
        async let b: Void = lane.run { log.append(2) }
        _ = await b
        #expect(log.values == [1, 2])
    }
}

private final class LockedLog: @unchecked Sendable {
    private let lock = NSLock()
    private var storage: [Int] = []
    func append(_ value: Int) { lock.withLock { storage.append(value) } }
    var values: [Int] { lock.withLock { storage } }
}

/// The public reads run on the homeserver lane. These call the real bindings with inputs the SDK rejects before any
/// network hop, so they are offline and return at once; a call that ran on no lane would answer instead of waiting.
struct LivePubkySDKClientLaneTests {
    private static let garbageURL = "not a pubky url"

    @Test func dataCallsWaitBehindAParkedHomeserverLane() async {
        let homeserver = SerialLane(name: "test.homeserver")
        let client = LivePubkySDKClient(homeserverLane: homeserver)
        let gate = Gate()
        await gate.park(homeserver)

        let wait = Duration.milliseconds(500)
        async let listed = finishes(within: wait) { await client.listPublic(url: Self.garbageURL) }
        async let read = finishes(within: wait) { await client.getPublic(url: Self.garbageURL) }
        async let resolvedHomeserver = finishes(within: wait) { await client.getHomeserver(pubky: Self.garbageURL) }
        async let records = finishes(within: wait) { await client.resolveHttps(publicKey: Self.garbageURL) }
        let results = await [listed, read, resolvedHomeserver, records]
        #expect(results.allSatisfy { $0 == nil }, "every data call waited for the homeserver lane: \(results)")

        gate.release()
        let after = await finishes { await client.getPublic(url: Self.garbageURL) }
        #expect(after?.first == "true", "and runs once it is free")
    }
}
