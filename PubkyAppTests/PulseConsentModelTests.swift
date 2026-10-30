import Foundation
import Testing
@testable import PubkyApp

@MainActor
private final class RecordingPulseClient: PulseClient {
    struct Refused: Error {}

    private(set) var events: [String] = []
    var refuses = false

    func start(_ settings: PulseSettings) throws {
        events.append("start:\(settings.clientKey)")
        if refuses { throw Refused() }
    }

    func stop() { events.append("stop") }
}

private let settings = PulseSettings(clientKey: "pulse_client_test")

/// A fresh, empty defaults suite per test.
private func makeDefaults() -> UserDefaults {
    let name = "PulseConsentModelTests.\(UUID().uuidString)"
    let defaults = UserDefaults(suiteName: name)!
    defaults.removePersistentDomain(forName: name)
    return defaults
}

@MainActor
struct PulseConsentModelTests {
    @Test func aFirstLaunchAsksAndStartsNothing() {
        let client = RecordingPulseClient()
        let consent = PulseConsentModel(settings: settings, client: client, defaults: makeDefaults())
        consent.start()
        #expect(consent.needsAnswer)
        #expect(consent.choice == nil)
        #expect(client.events.isEmpty)
    }

    @Test func acceptingStoresTheChoiceAndStartsPulseOnce() {
        let client = RecordingPulseClient()
        let defaults = makeDefaults()
        let consent = PulseConsentModel(settings: settings, client: client, defaults: defaults)
        consent.choose(accepted: true)
        consent.choose(accepted: true)
        #expect(consent.choice == .accepted)
        #expect(!consent.needsAnswer)
        #expect(defaults.string(forKey: PulseConsentModel.defaultsKey) == "accepted")
        #expect(client.events == ["start:pulse_client_test"])
    }

    @Test func anEarlierAcceptStartsPulseAtLaunch() {
        let client = RecordingPulseClient()
        let defaults = makeDefaults()
        defaults.set("accepted", forKey: PulseConsentModel.defaultsKey)
        let consent = PulseConsentModel(settings: settings, client: client, defaults: defaults)
        consent.start()
        #expect(client.events == ["start:pulse_client_test"])
    }

    @Test func anEarlierDeclineStaysOffAndDoesNotAskAgain() {
        let client = RecordingPulseClient()
        let defaults = makeDefaults()
        defaults.set("declined", forKey: PulseConsentModel.defaultsKey)
        let consent = PulseConsentModel(settings: settings, client: client, defaults: defaults)
        consent.start()
        #expect(!consent.needsAnswer)
        #expect(client.events.isEmpty)
    }

    @Test func withdrawingStopsPulseAndAReAcceptStartsItAgain() {
        let client = RecordingPulseClient()
        let defaults = makeDefaults()
        let consent = PulseConsentModel(settings: settings, client: client, defaults: defaults)
        consent.choose(accepted: true)
        consent.choose(accepted: false)
        #expect(defaults.string(forKey: PulseConsentModel.defaultsKey) == "declined")
        consent.choose(accepted: true)
        #expect(client.events == ["start:pulse_client_test", "stop", "start:pulse_client_test"])
    }

    @Test func decliningFirstStillClearsWhatAnEarlierLaunchLeft() {
        let client = RecordingPulseClient()
        let consent = PulseConsentModel(settings: settings, client: client, defaults: makeDefaults())
        consent.choose(accepted: false)
        #expect(client.events == ["stop"])
    }

    @Test func aRefusedKeyKeepsTheChoiceAndRetriesOnTheNextAccept() {
        let client = RecordingPulseClient()
        client.refuses = true
        let consent = PulseConsentModel(settings: settings, client: client, defaults: makeDefaults())
        consent.choose(accepted: true)
        #expect(consent.choice == .accepted)
        client.refuses = false
        consent.choose(accepted: true)
        #expect(client.events == ["start:pulse_client_test", "start:pulse_client_test"])
    }

    @Test func withoutAKeyThereIsNoPromptAndNoChoice() {
        let client = RecordingPulseClient()
        let defaults = makeDefaults()
        let consent = PulseConsentModel(settings: nil, client: client, defaults: defaults)
        #expect(!consent.isAvailable)
        #expect(!consent.needsAnswer)
        consent.choose(accepted: true)
        consent.start()
        #expect(defaults.string(forKey: PulseConsentModel.defaultsKey) == nil)
        #expect(client.events.isEmpty)
    }
}

struct PulseSettingsTests {
    @Test func readsTheKeyAndEndpointFromInfoPlist() {
        let parsed = PulseSettings.from(infoDictionary: [
            "PulseClientKey": " pulse_client_abc ",
            "PulseEndpoint": "https://ingest.example.com",
        ])
        #expect(parsed == PulseSettings(clientKey: "pulse_client_abc", endpoint: "https://ingest.example.com"))
    }

    @Test func anEmptyEndpointUsesTheSDKDefault() {
        let parsed = PulseSettings.from(infoDictionary: ["PulseClientKey": "pulse_client_abc", "PulseEndpoint": ""])
        #expect(parsed?.endpoint == nil)
    }

    @Test func anEmptyOrMissingKeyMeansNoPulse() {
        #expect(PulseSettings.from(infoDictionary: ["PulseClientKey": "  "]) == nil)
        #expect(PulseSettings.from(infoDictionary: [:]) == nil)
    }

    @Test func aTestProcessGetsNoPulse() {
        // This test runs hosted in the app, so the process is a test process whatever the build's key.
        #expect(PulseSettings.forCurrentProcess() == nil)
    }
}
