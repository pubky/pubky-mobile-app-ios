import Foundation
import PubkyPulse

/// The Pubky Pulse client key and ingest host a build was made with (`PULSE_CLIENT_KEY`, `PULSE_ENDPOINT`, see
/// Config/Shared.xcconfig: Release builds carry the key, Debug builds only when Local.xcconfig sets one). Nil when the build has no key: Pulse, its consent prompt and its Settings switch are
/// then all absent, as on the web.
struct PulseSettings: Equatable, Sendable {
    let clientKey: String
    /// Nil uses the SDK's default, Pubky's hosted ingest.
    let endpoint: String?

    init(clientKey: String, endpoint: String? = nil) {
        self.clientKey = clientKey
        self.endpoint = endpoint
    }

    static func from(infoDictionary: [String: Any]) -> PulseSettings? {
        func value(_ key: String) -> String? {
            let trimmed = (infoDictionary[key] as? String)?.trimmingCharacters(in: .whitespaces) ?? ""
            return trimmed.isEmpty ? nil : trimmed
        }
        guard let clientKey = value("PulseClientKey") else { return nil }
        return PulseSettings(clientKey: clientKey, endpoint: value("PulseEndpoint"))
    }

    /// What this process may use: none while it runs tests (`CrashReporting.isRunningTests`), so neither unit nor UI
    /// tests send events or meet the consent prompt.
    static func forCurrentProcess(bundle: Bundle = .main, process: ProcessInfo = .processInfo) -> PulseSettings? {
        guard !CrashReporting.isRunningTests(environment: process.environment, arguments: process.arguments) else {
            return nil
        }
        return from(infoDictionary: bundle.infoDictionary ?? [:])
    }
}

/// Starts and stops the Pulse SDK. A protocol so `PulseConsentModel` is testable without the SDK.
@MainActor
protocol PulseClient: AnyObject {
    func start(_ settings: PulseSettings) throws
    /// Stops the SDK's own collectors and gives this install a new anonymous ID, so a later consent starts afresh.
    func stop()
}

/// The SDK has no `beforeSend` hook, so it is configured to collect nothing on its own beyond its session event:
/// no URLSession instrumentation (request URLs carry homeserver hosts and pubkys), no Apple Search Ads attribution,
/// no console echo. Any event the app sends later must pass its text through `TelemetryScrubber` first.
@MainActor
final class LivePulseClient: PulseClient {
    func start(_ settings: PulseSettings) throws {
        try Pulse.configure(
            endpoint: settings.endpoint ?? PulseConfiguration.defaultEndpoint,
            apiKey: settings.clientKey,
            networkTrackingEnabled: false,
            consoleLogging: false,
            attributionEnabled: false
        )
    }

    func stop() {
        // The SDK cannot discard what it already buffered: shutdown() sends those events, all recorded before the
        // withdrawal, and stops its flush timer and lifecycle observer. Nothing new reaches it after this.
        Pulse.clearUser(newAnonymousId: true)
        Task { await Pulse.shutdown() }
    }
}
