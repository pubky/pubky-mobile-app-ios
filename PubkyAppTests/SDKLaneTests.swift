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

/// The routing is what the lanes are for: auth calls never wait behind data calls, and the other way round.
/// These call the real bindings with inputs the SDK rejects before any network hop, so they are offline and
/// return at once; the only thing that can make them hang is a call landing on the parked lane.
struct LivePubkySDKClientLaneTests {
    private static let garbageSecret = "not a session secret"
    private static let garbageURL = "not a pubky url"

    @Test func dataCallsDoNotWaitBehindAParkedAuthLane() async {
        let general = SerialLane(name: "test.general")
        let homeserver = SerialLane(name: "test.homeserver")
        let client = LivePubkySDKClient(generalLane: general, homeserverLane: homeserver)
        let gate = Gate()
        await gate.park(general)

        let listed = await finishes { await client.listPublic(url: Self.garbageURL) }
        let read = await finishes { await client.getPublic(url: Self.garbageURL) }
        let written = await finishes { await client.putWithSession(url: Self.garbageURL, content: "{}", sessionSecret: Self.garbageSecret) }
        let deleted = await finishes { await client.deleteWithSession(url: Self.garbageURL, sessionSecret: Self.garbageSecret) }
        // A key the SDK cannot parse fails before any PKARR lookup.
        let resolvedHomeserver = await finishes { await client.getHomeserver(pubky: Self.garbageURL) }
        let records = await finishes { await client.resolveHttps(publicKey: Self.garbageURL) }
        #expect(listed?.first == "true", "list ran on the homeserver lane (an error from the SDK, not a hang)")
        #expect(read?.first == "true", "get ran on the homeserver lane")
        #expect(written?.first == "true", "put ran on the homeserver lane")
        #expect(deleted?.first == "true", "delete ran on the homeserver lane")
        #expect(resolvedHomeserver?.first == "true", "getHomeserver ran on the homeserver lane")
        #expect(records?.first == "true", "resolveHttps ran on the homeserver lane")
        #expect(resolvedHomeserver?.last?.hasPrefix("Invalid public key") == true)

        gate.release()
    }

    /// The tests above show a call is not on the other lane; this shows it is on its own. A call that ran on no lane
    /// at all would answer at once (the inputs fail before any network hop) instead of waiting behind the parked one.
    @Test func dataCallsWaitBehindAParkedHomeserverLane() async {
        let general = SerialLane(name: "test.general")
        let homeserver = SerialLane(name: "test.homeserver")
        let client = LivePubkySDKClient(generalLane: general, homeserverLane: homeserver)
        let gate = Gate()
        await gate.park(homeserver)

        let wait = Duration.milliseconds(500)
        async let listed = finishes(within: wait) { await client.listPublic(url: Self.garbageURL) }
        async let read = finishes(within: wait) { await client.getPublic(url: Self.garbageURL) }
        async let written = finishes(within: wait) { await client.putWithSession(url: Self.garbageURL, content: "{}", sessionSecret: Self.garbageSecret) }
        async let deleted = finishes(within: wait) { await client.deleteWithSession(url: Self.garbageURL, sessionSecret: Self.garbageSecret) }
        async let resolvedHomeserver = finishes(within: wait) { await client.getHomeserver(pubky: Self.garbageURL) }
        async let records = finishes(within: wait) { await client.resolveHttps(publicKey: Self.garbageURL) }
        let results = await [listed, read, written, deleted, resolvedHomeserver, records]
        #expect(results.allSatisfy { $0 == nil }, "every data call waited for the homeserver lane: \(results)")

        gate.release()
        let after = await finishes { await client.getPublic(url: Self.garbageURL) }
        #expect(after?.first == "true", "and runs once it is free")
    }

    @Test func authCallsWaitBehindAParkedGeneralLane() async {
        let general = SerialLane(name: "test.general")
        let homeserver = SerialLane(name: "test.homeserver")
        let client = LivePubkySDKClient(generalLane: general, homeserverLane: homeserver)
        let gate = Gate()
        await gate.park(general)

        let wait = Duration.milliseconds(500)
        async let restored = finishes(within: wait) { await client.revalidateSession(sessionSecret: Self.garbageSecret) }
        async let signedOut = finishes(within: wait) { await client.signOut(sessionSecret: Self.garbageSecret) }
        let results = await [restored, signedOut]
        #expect(results.allSatisfy { $0 == nil }, "both waited for the general lane: \(results)")

        gate.release()
    }

    @Test func authCallsDoNotWaitBehindAParkedHomeserverLane() async {
        let general = SerialLane(name: "test.general")
        let homeserver = SerialLane(name: "test.homeserver")
        let client = LivePubkySDKClient(generalLane: general, homeserverLane: homeserver)
        let gate = Gate()
        await gate.park(homeserver)

        let restored = await finishes { await client.revalidateSession(sessionSecret: Self.garbageSecret) }
        let signedOut = await finishes { await client.signOut(sessionSecret: Self.garbageSecret) }
        #expect(restored?.first == "true", "revalidate ran on the general lane")
        #expect(signedOut?.first == "true", "sign-out ran on the general lane")

        gate.release()
    }
}
