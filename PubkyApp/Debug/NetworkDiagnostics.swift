#if DEBUG
import Foundation
import Observation

// The Debug network diagnostics screen's logic (docs/networking.md, "Network diagnostics screen"): which homeserver it
// asks about, one run of the route report and the two discovery probes, the probes kept for the life of the process, and
// the text a tester copies. The crate's calls sit behind `NetworkDiagnosticsClient`, so all of this runs on fakes in tests.

/// One HTTPS endpoint of a record (the crate's `RouteEndpoint`).
enum DiagnosticEndpoint: Equatable, Sendable {
    case direct(addresses: [String], port: UInt16?)
    case domain(name: String, port: UInt16?)
}

/// The transport the SDK chose for the report's request (the crate's `RouteKind`).
enum DiagnosticRoute: Equatable, Sendable {
    case direct
    case domain(String)
    case unresolved
}

/// Why the report's request got no answer: a category, never error text (the crate's `RouteFailure`).
enum DiagnosticFailure: String, Equatable, Sendable {
    case timeout
    case connection
    case tlsVerification = "TLS verification"
    case other
}

/// One route report (the crate's `RouteReport`).
struct RouteReportResult: Equatable, Sendable {
    var homeserver: String
    var endpoints: [DiagnosticEndpoint]
    var lookupMs: UInt64
    var route: DiagnosticRoute
    var url: String?
    var finalURL: String?
    var redirected: Bool
    var status: UInt16?
    var failure: DiagnosticFailure?
    var requestMs: UInt64
}

/// The one source a probe asks (the crate's `DiscoverySource`).
enum ProbeSource: String, CaseIterable, Sendable {
    case dht = "DHT"
    case relays
}

/// How a probe's lookup ended (the crate's `ProbeOutcome`, pkarr's meanings).
enum ProbeLookupOutcome: String, Equatable, Sendable {
    case found
    case notFound = "not found"
    case noDhtNodesQueried = "no DHT nodes queried"
    case noResponses = "no responses"
    case noUsableResponses = "no usable responses"
    case invalidResponses = "invalid responses"
}

/// One probe lookup (the crate's `ProbeResolution`).
struct ProbeLookupResult: Equatable, Sendable {
    var outcome: ProbeLookupOutcome
    var endpoints: [DiagnosticEndpoint]
    var elapsedMs: UInt64
}

/// A call that returned an error instead of a result: the crate's `AppError` case, never its text.
enum DiagnosticCallError: Error, Equatable, Sendable {
    case validation
    case network
    case other
}

/// A probe kept by its caller: one lookup per call, past every cache.
protocol DiagnosticProbe: Sendable {
    func resolve(publicKey: String) async throws(DiagnosticCallError) -> ProbeLookupResult
}

/// The crate's read-only diagnostics. None of the calls can be cancelled: once started, each runs to its end.
protocol NetworkDiagnosticsClient: Sendable {
    func routeReport(homeserver: String) async throws(DiagnosticCallError) -> RouteReportResult
    /// Builds a new probe (for the DHT, a new socket). Only `DiscoveryProbeStore` calls it.
    func makeProbe(source: ProbeSource) async throws(DiagnosticCallError) -> any DiagnosticProbe
}

/// A probe and when this process created it.
struct KeptProbe: Sendable {
    let probe: any DiagnosticProbe
    let createdAt: Date
}

/// One probe per source for the life of the process: the second ask for a source gets the first one's probe, even while
/// it is still being built. A creation that fails built nothing, so the next ask tries again.
actor DiscoveryProbeStore {
    private let client: any NetworkDiagnosticsClient
    private let now: @Sendable () -> Date
    private var probes: [ProbeSource: Task<KeptProbe, any Error>] = [:]

    init(client: any NetworkDiagnosticsClient, now: @escaping @Sendable () -> Date = { Date() }) {
        self.client = client
        self.now = now
    }

    /// The source's probe, and whether this ask created it.
    func probe(_ source: ProbeSource) async throws(DiagnosticCallError) -> (probe: KeptProbe, created: Bool) {
        let task: Task<KeptProbe, any Error>
        let created: Bool
        if let existing = probes[source] {
            task = existing
            created = false
        } else {
            let client = client
            let now = now
            task = Task {
                let probe = try await client.makeProbe(source: source)
                return KeptProbe(probe: probe, createdAt: now())
            }
            probes[source] = task
            created = true
        }
        do {
            return try await (task.value, created)
        } catch {
            // Another ask may already have replaced a failed task; only the failed one is dropped.
            if probes[source] == task { probes[source] = nil }
            throw error as? DiagnosticCallError ?? .other
        }
    }
}

/// What the screen needs from the app, kept in `AppDependencies` for the life of the process.
struct NetworkDiagnosticsContext: Sendable {
    let client: any NetworkDiagnosticsClient
    let probes: DiscoveryProbeStore
    /// The app's default homeserver (`AppConfiguration.homeserver`), asked about when signed out.
    let defaultHomeserver: String
    /// The signed-in session's homeserver, nil when signed out.
    let boundHomeserver: @Sendable () async -> String?
    /// App version, build configuration and device, for the copied text.
    let environment: String

    init(client: any NetworkDiagnosticsClient, defaultHomeserver: String, boundHomeserver: @escaping @Sendable () async -> String?, environment: String) {
        self.client = client
        probes = DiscoveryProbeStore(client: client)
        self.defaultHomeserver = defaultHomeserver
        self.boundHomeserver = boundHomeserver
        self.environment = environment
    }
}

/// The homeserver a run asks about, and why that one.
struct DiagnosticTarget: Equatable, Sendable {
    enum Reason: Equatable, Sendable {
        /// Signed in: the session's homeserver.
        case session
        /// Signed out: the app's default homeserver.
        case signedOutDefault
    }

    let key: String
    let reason: Reason
}

/// Where one of the three checks is.
enum DiagnosticStep<Value: Equatable & Sendable>: Equatable, Sendable {
    case notRun
    case running
    case done(Value)
    case failed(DiagnosticCallError)
}

/// A probe lookup, with when its probe was created and whether this run created it.
struct ProbeRun: Equatable, Sendable {
    let result: ProbeLookupResult
    let probeCreatedAt: Date
    let probeIsNew: Bool
}

/// One screen's runs. Owned by the screen: when it goes, `abandon()` makes every result still on its way land nowhere.
@MainActor
@Observable
final class NetworkDiagnosticsModel {
    private(set) var target: DiagnosticTarget?
    private(set) var startedAt: Date?
    private(set) var report: DiagnosticStep<RouteReportResult> = .notRun
    private(set) var dht: DiagnosticStep<ProbeRun> = .notRun
    private(set) var relays: DiagnosticStep<ProbeRun> = .notRun
    private(set) var isRunning = false

    private let context: NetworkDiagnosticsContext
    private let now: () -> Date
    /// Bumped by each run and by `abandon()`; a result is kept only while its run is still the current one.
    private var generation = 0

    init(context: NetworkDiagnosticsContext, now: @escaping () -> Date = { Date() }) {
        self.context = context
        self.now = now
    }

    /// Runs (a) the route report, then (b) the DHT probe and (c) the relay probe, one after the other so their timings
    /// do not overlap. Starting again leaves the earlier run's calls going (they cannot be cancelled) and ignores them.
    func run() async {
        generation += 1
        let run = generation
        isRunning = true
        report = .running
        dht = .running
        relays = .running
        startedAt = now()
        target = nil

        let bound = await context.boundHomeserver()
        guard run == generation else { return }
        let target = bound.map { DiagnosticTarget(key: $0, reason: .session) } ?? DiagnosticTarget(key: context.defaultHomeserver, reason: .signedOutDefault)
        self.target = target

        let reportResult: DiagnosticStep<RouteReportResult>
        do {
            reportResult = try await .done(context.client.routeReport(homeserver: target.key))
        } catch {
            reportResult = .failed(error)
        }
        guard run == generation else { return }
        report = reportResult

        guard let dhtResult = await probe(.dht, key: target.key, run: run), run == generation else { return }
        dht = dhtResult

        guard let relaysResult = await probe(.relays, key: target.key, run: run), run == generation else { return }
        relays = relaysResult
        isRunning = false
    }

    /// The screen is gone: whatever its runs still bring back is dropped.
    func abandon() {
        generation += 1
        isRunning = false
    }

    /// Nil when `run` stopped being current while the probe was fetched: no lookup is started for it, so it cannot
    /// overlap a newer run's timing.
    private func probe(_ source: ProbeSource, key: String, run: Int) async -> DiagnosticStep<ProbeRun>? {
        do {
            let (kept, created) = try await context.probes.probe(source)
            guard run == generation else { return nil }
            let result = try await kept.probe.resolve(publicKey: key)
            return .done(ProbeRun(result: result, probeCreatedAt: kept.createdAt, probeIsNew: created))
        } catch {
            return .failed(error)
        }
    }

    var environment: String { context.environment }

    var text: String {
        NetworkDiagnosticsText.render(
            environment: context.environment,
            startedAt: startedAt,
            target: target,
            report: report,
            dht: dht,
            relays: relays
        )
    }
}

/// One labelled value, as the screen shows it and the copied text writes it (`label: value`).
struct DiagnosticLine: Equatable, Identifiable, Sendable {
    let label: String
    let value: String
    var id: String { label }
}

/// The screen's sections and the text a tester copies, from the same lines. Holds the homeserver's public key and
/// nothing of the session: no user key, token or secret reaches these functions.
enum NetworkDiagnosticsText {
    static let reportTitle = "(a) Route report, on the app's own client"
    static let dhtTitle = "(b) DHT-only probe, NetworkOnly"
    static let relaysTitle = "(c) Relay-only probe, NetworkOnly"

    static let notes = [
        "Nothing runs until Run is tapped. Calls cannot be cancelled: results that arrive after this screen closes, or after a newer run started, are ignored.",
        "A report can leave the direct-or-domain choice cached in the app's client for up to 60 s, so the app's next requests to this homeserver may reuse it.",
        "The probes are created once per process and kept, so a DHT probe that still finds the record after time in the background shows its socket recovered. The app's own client asks relays only.",
        "The DHT probe starts a DHT node of its own. After time in the background that node can use a full core until the app is force-quit, so force-quit the app when you are done.",
    ]

    static func render(environment: String, startedAt: Date?, target: DiagnosticTarget?, report: DiagnosticStep<RouteReportResult>, dht: DiagnosticStep<ProbeRun>, relays: DiagnosticStep<ProbeRun>) -> String {
        var sections: [String] = []
        sections.append((["Pubky network diagnostics"] + headerLines(environment: environment, startedAt: startedAt, target: target).map(format)).joined(separator: "\n"))
        sections.append(([reportTitle] + reportLines(report).map(format)).joined(separator: "\n"))
        sections.append(([dhtTitle] + probeLines(dht).map(format)).joined(separator: "\n"))
        sections.append(([relaysTitle] + probeLines(relays).map(format)).joined(separator: "\n"))
        sections.append((["Notes"] + notes.map { "- \($0)" }).joined(separator: "\n"))
        return sections.joined(separator: "\n\n") + "\n"
    }

    static func headerLines(environment: String, startedAt: Date?, target: DiagnosticTarget?) -> [DiagnosticLine] {
        var lines = [DiagnosticLine(label: "Build", value: environment)]
        lines.append(DiagnosticLine(label: "Started", value: startedAt.map(timestamp) ?? "not run"))
        if let target {
            lines.append(DiagnosticLine(label: "Homeserver", value: target.key))
            let reason = switch target.reason {
            case .session: "signed in: the session's homeserver"
            case .signedOutDefault: "signed out: the app's default homeserver"
            }
            lines.append(DiagnosticLine(label: "Why this one", value: reason))
            lines.append(DiagnosticLine(label: "Probe key", value: "the same key, looked up past every cache"))
        }
        return lines
    }

    static func reportLines(_ step: DiagnosticStep<RouteReportResult>) -> [DiagnosticLine] {
        let report: RouteReportResult
        switch step {
        case .notRun: return [DiagnosticLine(label: "State", value: "not run")]
        case .running: return [DiagnosticLine(label: "State", value: "running")]
        case .failed(let error): return [DiagnosticLine(label: "State", value: "error: \(name(error))")]
        case .done(let value): report = value
        }
        let route = switch report.route {
        case .direct: "direct (PubkyTLS to the key)"
        case .domain(let name): "domain \(name)"
        case .unresolved: "unresolved (no record, or nobody answered: the report cannot tell which)"
        }
        let redirected: String = if report.finalURL == nil {
            "no response"
        } else if report.redirected {
            "yes: status and final URL are the redirect target's, not the homeserver's"
        } else {
            "none seen (the final URL is the built URL)"
        }
        return [
            DiagnosticLine(label: "Endpoints", value: endpoints(report.endpoints, empty: "none found (no record, or nobody answered)")),
            DiagnosticLine(label: "Route", value: route),
            DiagnosticLine(label: "URL", value: report.url ?? "none built"),
            DiagnosticLine(label: "Final URL", value: finalURL(report)),
            DiagnosticLine(label: "Redirected", value: redirected),
            DiagnosticLine(label: "Status", value: report.status.map(String.init) ?? "none"),
            DiagnosticLine(label: "Failure", value: report.failure?.rawValue ?? "none"),
            DiagnosticLine(label: "Lookup time", value: "\(report.lookupMs) ms"),
            DiagnosticLine(label: "Request time", value: "\(report.requestMs) ms (includes the SDK's own lookup and transport choice)"),
        ]
    }

    /// The last response's URL. The built URL as it is; another URL (a redirect's target) only as scheme, host and port,
    /// since its user info, path, query or fragment may carry a token, and a fixed text when it cannot be parsed.
    static func finalURL(_ report: RouteReportResult) -> String {
        guard let final = report.finalURL else { return "none (no response)" }
        if final == report.url { return final }
        guard let components = URLComponents(string: final), let scheme = components.scheme, let host = components.host, !host.isEmpty else {
            return "another URL (unreadable, not shown)"
        }
        let shownHost = host.contains(":") ? "[\(host)]" : host
        let port = components.port.map { ":\($0)" } ?? ""
        return "\(scheme)://\(shownHost)\(port) (another URL: user info, path, query and fragment not shown)"
    }

    static func probeLines(_ step: DiagnosticStep<ProbeRun>) -> [DiagnosticLine] {
        let run: ProbeRun
        switch step {
        case .notRun: return [DiagnosticLine(label: "State", value: "not run")]
        case .running: return [DiagnosticLine(label: "State", value: "running")]
        case .failed(let error): return [DiagnosticLine(label: "State", value: "error: \(name(error))")]
        case .done(let value): run = value
        }
        return [
            DiagnosticLine(label: "Outcome", value: run.result.outcome.rawValue),
            DiagnosticLine(label: "Endpoints", value: endpoints(run.result.endpoints, empty: "none")),
            DiagnosticLine(label: "Query time", value: "\(run.result.elapsedMs) ms (the whole query, not the first answer)"),
            DiagnosticLine(label: "Probe", value: "\(run.probeIsNew ? "created by this run" : "reused"), created \(timestamp(run.probeCreatedAt))"),
        ]
    }

    static func endpoints(_ endpoints: [DiagnosticEndpoint], empty: String) -> String {
        guard !endpoints.isEmpty else { return empty }
        return endpoints.map { endpoint in
            switch endpoint {
            case .direct(let addresses, let port):
                "direct \(addresses.isEmpty ? "(no address)" : addresses.joined(separator: ", ")) port \(port.map(String.init) ?? "default")"
            case .domain(let name, let port):
                "domain \(name) port \(port.map(String.init) ?? "default")"
            }
        }.joined(separator: "; ")
    }

    static func name(_ error: DiagnosticCallError) -> String {
        switch error {
        case .validation: "validation (the key is not bare z-base32)"
        case .network: "network (the client could not be built)"
        case .other: "other"
        }
    }

    private static func format(_ line: DiagnosticLine) -> String { "\(line.label): \(line.value)" }

    private static func timestamp(_ date: Date) -> String { date.ISO8601Format() }
}
#endif
