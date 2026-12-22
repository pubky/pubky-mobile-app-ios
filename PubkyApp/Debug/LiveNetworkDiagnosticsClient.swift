#if DEBUG
import Foundation
@preconcurrency import PubkyAppSpecsKit

/// The crate's read-only diagnostics (`rust/pubky-app-specs-ffi/src/route_report.rs`) in app types. Debug builds only.
struct LiveNetworkDiagnosticsClient: NetworkDiagnosticsClient {
    func routeReport(homeserver: String) async throws(DiagnosticCallError) -> RouteReportResult {
        let report: RouteReport
        do {
            report = try await PubkyAppSpecsKit.routeReport(homeserver: homeserver)
        } catch {
            throw DiagnosticCallError(generated: error)
        }
        return RouteReportResult(
            homeserver: report.homeserver,
            endpoints: report.endpoints.map(DiagnosticEndpoint.init),
            lookupMs: report.lookupMs,
            route: DiagnosticRoute(report.route),
            url: report.url,
            finalURL: report.finalUrl,
            redirected: report.redirected,
            status: report.status,
            failure: report.failure.map(DiagnosticFailure.init),
            requestMs: report.requestMs
        )
    }

    func makeProbe(source: ProbeSource) async throws(DiagnosticCallError) -> any DiagnosticProbe {
        do {
            return try await LiveDiagnosticProbe(probe: createDiscoveryProbe(source: source == .dht ? .dht : .relays))
        } catch {
            throw DiagnosticCallError(generated: error)
        }
    }
}

/// The crate's `DiscoveryProbe`, a Rust object behind an `Arc` that may be used from any thread.
private final class LiveDiagnosticProbe: DiagnosticProbe, @unchecked Sendable {
    private let probe: DiscoveryProbe

    init(probe: DiscoveryProbe) {
        self.probe = probe
    }

    func resolve(publicKey: String) async throws(DiagnosticCallError) -> ProbeLookupResult {
        let resolution: ProbeResolution
        do {
            resolution = try await probe.resolve(publicKey: publicKey)
        } catch {
            throw DiagnosticCallError(generated: error)
        }
        return ProbeLookupResult(
            outcome: ProbeLookupOutcome(resolution.outcome),
            endpoints: resolution.endpoints.map(DiagnosticEndpoint.init),
            elapsedMs: resolution.elapsedMs
        )
    }
}

private extension DiagnosticCallError {
    init(generated error: any Error) {
        switch error as? AppError {
        case .Validation?: self = .validation
        case .Network?, .RecordUnresolved?, .HomeserverUnreachable?: self = .network
        default: self = .other
        }
    }
}

private extension DiagnosticEndpoint {
    init(_ endpoint: RouteEndpoint) {
        switch endpoint {
        case .direct(let addresses, let port): self = .direct(addresses: addresses, port: port)
        case .domain(let name, let port): self = .domain(name: name, port: port)
        }
    }
}

private extension DiagnosticRoute {
    init(_ route: RouteKind) {
        switch route {
        case .direct: self = .direct
        case .domain(let name): self = .domain(name)
        case .unresolved: self = .unresolved
        }
    }
}

private extension DiagnosticFailure {
    init(_ failure: RouteFailure) {
        switch failure {
        case .timeout: self = .timeout
        case .connection: self = .connection
        case .tlsVerification: self = .tlsVerification
        case .other: self = .other
        }
    }
}

private extension ProbeLookupOutcome {
    init(_ outcome: ProbeOutcome) {
        switch outcome {
        case .found: self = .found
        case .notFound: self = .notFound
        case .noDhtNodesQueried: self = .noDhtNodesQueried
        case .noResponses: self = .noResponses
        case .noUsableResponses: self = .noUsableResponses
        case .invalidResponses: self = .invalidResponses
        }
    }
}

/// Fixed answers for the `-uiFixture` runs, so the screen's UI test never reaches the network.
struct FixtureNetworkDiagnosticsClient: NetworkDiagnosticsClient {
    func routeReport(homeserver: String) async throws(DiagnosticCallError) -> RouteReportResult {
        RouteReportResult(
            homeserver: homeserver,
            endpoints: [.direct(addresses: ["192.0.2.10"], port: 443), .domain(name: "homeserver.example", port: 443)],
            lookupMs: 12,
            route: .domain("homeserver.example"),
            url: "https://homeserver.example/",
            finalURL: "https://homeserver.example/",
            redirected: false,
            status: 200,
            failure: nil,
            requestMs: 340
        )
    }

    func makeProbe(source: ProbeSource) async throws(DiagnosticCallError) -> any DiagnosticProbe {
        FixtureDiagnosticProbe(elapsedMs: source == .dht ? 2_100 : 450)
    }
}

private struct FixtureDiagnosticProbe: DiagnosticProbe {
    let elapsedMs: UInt64

    func resolve(publicKey: String) async throws(DiagnosticCallError) -> ProbeLookupResult {
        ProbeLookupResult(outcome: .found, endpoints: [.direct(addresses: ["192.0.2.10"], port: 443), .domain(name: "homeserver.example", port: 443)], elapsedMs: elapsedMs)
    }
}
#endif
