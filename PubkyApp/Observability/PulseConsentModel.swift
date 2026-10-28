import Foundation
import Observation

/// The user's Pubky Pulse choice and the SDK's state under it, like the web's `pulse-consent.ts`: opt-in, asked
/// once, changeable in Settings ▸ Privacy and Safety. Pulse starts only after an Accept, at launch or when it is given,
/// and stops when it is withdrawn.
@MainActor
@Observable
final class PulseConsentModel {
    enum Choice: String, Sendable {
        case accepted
        case declined
    }

    /// The web's key, versioned the same way: a new version asks again when the disclosed purposes change.
    static let defaultsKey = "pubky-pulse-consent-v1"

    /// Nil until the user answers.
    private(set) var choice: Choice?
    /// False when the build has no Pulse key or the process runs tests: no prompt, no switch, no SDK.
    var isAvailable: Bool { settings != nil }
    /// The first-launch prompt is due.
    var needsAnswer: Bool { isAvailable && choice == nil }

    @ObservationIgnored private let settings: PulseSettings?
    @ObservationIgnored private let client: PulseClient
    @ObservationIgnored private let defaults: UserDefaults
    @ObservationIgnored private var isRunning = false

    init(settings: PulseSettings?, client: PulseClient, defaults: UserDefaults = .standard) {
        self.settings = settings
        self.client = client
        self.defaults = defaults
        choice = defaults.string(forKey: Self.defaultsKey).flatMap(Choice.init(rawValue:))
    }

    static func live() -> PulseConsentModel {
        PulseConsentModel(settings: .forCurrentProcess(), client: LivePulseClient())
    }

    /// Starts Pulse when consent was given on an earlier launch.
    func start() {
        guard choice == .accepted else { return }
        startClient()
    }

    func choose(accepted: Bool) {
        guard isAvailable else { return }
        let next: Choice = accepted ? .accepted : .declined
        defaults.set(next.rawValue, forKey: Self.defaultsKey)
        choice = next
        if accepted {
            startClient()
        } else {
            // Also when it never ran in this process: an earlier launch may have left an anonymous ID behind.
            client.stop()
            isRunning = false
        }
    }

    private func startClient() {
        guard let settings, !isRunning else { return }
        // A key the SDK refuses leaves Pulse off; the choice stands and the next launch tries again.
        isRunning = (try? client.start(settings)) != nil
    }
}
