import Foundation
import os
import Testing
@testable import PubkyApp

private let sessionHomeserver = "8um71us3fyw6h8wbcxb5ar3rwusy1a6u49956ikzojg3gcwd1dty"
private let defaultHomeserver = "ufibwbmed6jeq9k4p583go95wofakh9fwpp4k734trq79pd9u1uy"

private func report(_ homeserver: String, status: UInt16 = 200) -> RouteReportResult {
    RouteReportResult(homeserver: homeserver, endpoints: [], lookupMs: 1, route: .direct, url: "https://\(homeserver)/", finalURL: "https://\(homeserver)/", redirected: false, status: status, failure: nil, requestMs: 2)
}

/// Holds each call until the test releases it, in the order they were made. Offline: nothing here touches the network.
private final class GatedDiagnosticsClient: NetworkDiagnosticsClient, @unchecked Sendable {
    private let state = OSAllocatedUnfairLock(initialState: State())

    private struct State {
        var reports: [CheckedContinuation<RouteReportResult, Never>] = []
        var created: [ProbeSource: Int] = [:]
        var createFailures: [ProbeSource: Int] = [:]
        var lookups: [(source: ProbeSource, key: String)] = []
    }

    var gatesReports = true
    var probeOutcome: ProbeLookupOutcome = .found

    func created(_ source: ProbeSource) -> Int { state.withLock { $0.created[source, default: 0] } }
    var lookups: [(source: ProbeSource, key: String)] { state.withLock { $0.lookups } }
    var pendingReports: Int { state.withLock { $0.reports.count } }

    func failNextCreation(of source: ProbeSource) {
        state.withLock { $0.createFailures[source, default: 0] += 1 }
    }

    /// Answers the oldest held report.
    func releaseReport(status: UInt16) {
        let next = state.withLock { $0.reports.isEmpty ? nil : $0.reports.removeFirst() }
        next?.resume(returning: report(sessionHomeserver, status: status))
    }

    func routeReport(homeserver: String) async throws(DiagnosticCallError) -> RouteReportResult {
        guard gatesReports else { return report(homeserver) }
        return await withCheckedContinuation { continuation in
            state.withLock { $0.reports.append(continuation) }
        }
    }

    func makeProbe(source: ProbeSource) async throws(DiagnosticCallError) -> any DiagnosticProbe {
        // A suspension point, so concurrent asks overlap while the first creation is under way.
        await Task.yield()
        let fails = state.withLock { state -> Bool in
            if state.createFailures[source, default: 0] > 0 {
                state.createFailures[source]! -= 1
                return true
            }
            state.created[source, default: 0] += 1
            return false
        }
        if fails { throw .network }
        return Probe(source: source, client: self)
    }

    fileprivate func record(_ source: ProbeSource, _ key: String) -> ProbeLookupResult {
        state.withLock { $0.lookups.append((source, key)) }
        return ProbeLookupResult(outcome: probeOutcome, endpoints: [], elapsedMs: source == .dht ? 900 : 100)
    }

    private struct Probe: DiagnosticProbe {
        let source: ProbeSource
        let client: GatedDiagnosticsClient

        func resolve(publicKey: String) async throws(DiagnosticCallError) -> ProbeLookupResult {
            client.record(source, publicKey)
        }
    }
}

@MainActor
private func context(_ client: GatedDiagnosticsClient, bound: String?) -> NetworkDiagnosticsContext {
    NetworkDiagnosticsContext(client: client, defaultHomeserver: defaultHomeserver, boundHomeserver: { bound }, environment: "test")
}

@MainActor
private func waitUntil(_ condition: () -> Bool) async {
    for _ in 0..<1_000 where !condition() { await Task.yield() }
}

@MainActor
struct NetworkDiagnosticsTests {
    @Test func signedInRunAsksAboutTheSessionHomeserverThenBothProbes() async {
        let client = GatedDiagnosticsClient()
        client.gatesReports = false
        let model = NetworkDiagnosticsModel(context: context(client, bound: sessionHomeserver))

        await model.run()

        #expect(model.target == DiagnosticTarget(key: sessionHomeserver, reason: .session))
        #expect(model.report == .done(report(sessionHomeserver)))
        guard case .done(let dht) = model.dht, case .done(let relays) = model.relays else {
            Issue.record("both probes should have finished")
            return
        }
        #expect(dht.result.elapsedMs == 900 && dht.probeIsNew)
        #expect(relays.result.elapsedMs == 100 && relays.probeIsNew)
        #expect(client.lookups.map(\.source) == [.dht, .relays])
        #expect(client.lookups.allSatisfy { $0.key == sessionHomeserver })
        #expect(!model.isRunning)
    }

    @Test func signedOutRunAsksAboutTheDefaultHomeserver() async {
        let client = GatedDiagnosticsClient()
        client.gatesReports = false
        let model = NetworkDiagnosticsModel(context: context(client, bound: nil))

        await model.run()

        #expect(model.target == DiagnosticTarget(key: defaultHomeserver, reason: .signedOutDefault))
        #expect(client.lookups.allSatisfy { $0.key == defaultHomeserver })
    }

    @Test func resultsArrivingAfterTheScreenIsGoneAreIgnored() async {
        let client = GatedDiagnosticsClient()
        let model = NetworkDiagnosticsModel(context: context(client, bound: sessionHomeserver))

        let run = Task { await model.run() }
        await waitUntil { client.pendingReports == 1 }
        model.abandon()
        client.releaseReport(status: 200)
        await run.value

        #expect(model.report == .running, "the late report is dropped")
        #expect(client.lookups.isEmpty, "an abandoned run starts no probe lookup")
    }

    @Test func aNewerRunWinsOverAnOlderRunsLateResult() async {
        let client = GatedDiagnosticsClient()
        let model = NetworkDiagnosticsModel(context: context(client, bound: sessionHomeserver))

        let first = Task { await model.run() }
        await waitUntil { client.pendingReports == 1 }
        let second = Task { await model.run() }
        await waitUntil { client.pendingReports == 2 }
        client.releaseReport(status: 500) // the first run's, now stale
        await first.value
        #expect(model.report == .running)
        client.releaseReport(status: 200)
        await second.value

        #expect(model.report == .done(report(sessionHomeserver, status: 200)))
        #expect(client.lookups.count == 2, "only the newer run went on to the probes")
    }

    @Test func oneDhtProbePerProcessAcrossRunsScreensAndConcurrentAsks() async throws {
        let client = GatedDiagnosticsClient()
        client.gatesReports = false
        let shared = context(client, bound: sessionHomeserver)

        async let a = shared.probes.probe(.dht)
        async let b = shared.probes.probe(.dht)
        let (first, second) = try await (a, b)
        #expect([first.created, second.created].filter { $0 }.count == 1)

        // Two screens, each run twice, over the same process-wide context.
        for _ in 0..<2 {
            let model = NetworkDiagnosticsModel(context: shared)
            await model.run()
            await model.run()
            guard case .done(let dht) = model.dht else {
                Issue.record("the DHT probe should have answered")
                return
            }
            #expect(!dht.probeIsNew)
            model.abandon()
        }

        #expect(client.created(.dht) == 1)
        #expect(client.created(.relays) == 1)
    }

    @Test func aFailedCreationBuildsNothingAndTheNextAskTriesAgain() async throws {
        let client = GatedDiagnosticsClient()
        let probes = DiscoveryProbeStore(client: client)
        client.failNextCreation(of: .dht)

        await #expect(throws: DiagnosticCallError.network) { try await probes.probe(.dht) }
        let kept = try await probes.probe(.dht)
        let again = try await probes.probe(.dht)

        #expect(kept.created && !again.created)
        #expect(client.created(.dht) == 1)
    }

    @Test func copiedTextSaysWhatTheApiSaysAndNoMore() {
        let started = Date(timeIntervalSince1970: 1_766_300_000)
        let report = RouteReportResult(
            homeserver: sessionHomeserver,
            endpoints: [.direct(addresses: ["192.0.2.1", "2001:db8::1"], port: 443), .domain(name: "hs.example", port: nil)],
            lookupMs: 15,
            route: .domain("hs.example"),
            url: "https://hs.example/",
            finalURL: "https://hs.example/landed",
            redirected: true,
            status: 200,
            failure: nil,
            requestMs: 1_800
        )
        let unresolved = RouteReportResult(homeserver: sessionHomeserver, endpoints: [], lookupMs: 3, route: .unresolved, url: "https://\(sessionHomeserver)/", finalURL: nil, redirected: false, status: nil, failure: .connection, requestMs: 4)
        let probe = ProbeRun(result: ProbeLookupResult(outcome: .noResponses, endpoints: [], elapsedMs: 5_000), probeCreatedAt: started, probeIsNew: false)

        let text = NetworkDiagnosticsText.render(
            environment: "1.0 (1) Debug, Simulator, iOS 27.2",
            startedAt: started,
            target: DiagnosticTarget(key: sessionHomeserver, reason: .session),
            report: .done(report),
            dht: .done(probe),
            relays: .failed(.network)
        )

        #expect(text.hasPrefix("""
        Pubky network diagnostics
        Build: 1.0 (1) Debug, Simulator, iOS 27.2
        Started: 2025-12-21T06:53:20Z
        Homeserver: \(sessionHomeserver)
        Why this one: signed in: the session's homeserver
        Probe key: the same key, looked up past every cache

        (a) Route report, on the app's own client
        Endpoints: direct 192.0.2.1, 2001:db8::1 port 443; domain hs.example port default
        Route: domain hs.example
        URL: https://hs.example/
        Final URL: https://hs.example/landed
        Redirected: yes: status and final URL are the redirect target's, not the homeserver's
        Status: 200
        Failure: none
        Lookup time: 15 ms
        Request time: 1800 ms (includes the SDK's own lookup and transport choice)

        (b) DHT-only probe, NetworkOnly
        Outcome: no responses
        Endpoints: none
        Query time: 5000 ms (the whole query, not the first answer)
        Probe: reused, created 2025-12-21T06:53:20Z

        (c) Relay-only probe, NetworkOnly
        State: error: network (the client could not be built)

        Notes
        """))
        #expect(text.contains("up to 60 s"))

        let lines = NetworkDiagnosticsText.reportLines(.done(unresolved))
        #expect(lines.first { $0.label == "Route" }?.value == "unresolved (no record, or nobody answered: the report cannot tell which)")
        #expect(lines.first { $0.label == "Redirected" }?.value == "no response")
        #expect(lines.first { $0.label == "Failure" }?.value == "connection")
        let answered = NetworkDiagnosticsText.reportLines(.done(RouteReportResult(homeserver: sessionHomeserver, endpoints: [], lookupMs: 0, route: .direct, url: "u", finalURL: "u", redirected: false, status: 404, failure: nil, requestMs: 0)))
        #expect(answered.first { $0.label == "Redirected" }?.value == "none seen (the final URL is the built URL)")
    }
}
