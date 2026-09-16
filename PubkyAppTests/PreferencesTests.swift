import Foundation
import Testing
@testable import PubkyApp

@MainActor
struct PreferencesModelTests {
    @Test func defaultsMatchTheWebSettingsState() {
        let model = PreferencesModel(store: InMemoryPreferencesStore(), pubky: SDKFixtures.pubky)
        #expect(model.preferences == .default)
        #expect(model.preferences.version == 1)
        #expect(model.preferences.privacy.showConfirm)
        #expect(model.preferences.privacy.blurCensored)
        #expect(!model.preferences.privacy.signOutInactive)
        #expect(model.preferences.notifications.follow)
        #expect(model.preferences.muted.isEmpty)
    }

    @Test func changesPersistPerPubkyAndStampUpdatedAt() {
        let store = InMemoryPreferencesStore()
        let model = PreferencesModel(store: store, pubky: SDKFixtures.pubky)
        model.update { $0.notifications.reply = false }
        model.setMuted(NexusFixtures.author, true)
        #expect(model.isMuted(NexusFixtures.author))
        #expect(model.preferences.updatedAt > 0)

        let reloaded = PreferencesModel(store: store, pubky: SDKFixtures.pubky)
        #expect(!reloaded.preferences.notifications.reply)
        #expect(reloaded.preferences.muted == [NexusFixtures.author])

        let other = PreferencesModel(store: store, pubky: NexusFixtures.author)
        #expect(other.preferences == .default, "another account on the device starts clean")
    }

    @Test func unmuteAndNoOpWritesDoNotStamp() {
        let store = InMemoryPreferencesStore()
        let model = PreferencesModel(store: store, pubky: SDKFixtures.pubky)
        model.update { _ in }
        #expect(model.preferences.updatedAt == 0, "no change, no write")
        model.setMuted(NexusFixtures.author, true)
        model.setMuted(NexusFixtures.author, true)
        #expect(model.preferences.muted == [NexusFixtures.author], "muting twice keeps one entry")
        model.setMuted(NexusFixtures.author, false)
        #expect(model.preferences.muted.isEmpty)
    }

    @Test func encodesWithTheWebFieldNames() throws {
        var prefs = LocalPreferences.default
        prefs.muted = ["abc"]
        let json = try JSONSerialization.jsonObject(with: JSONEncoder().encode(prefs)) as? [String: Any]
        #expect((json?["notifications"] as? [String: Any])?["tagProfile"] as? Bool == true)
        #expect((json?["privacy"] as? [String: Any])?["hideWhoToFollow"] as? Bool == false)
        #expect(json?["muted"] as? [String] == ["abc"])
        #expect(json?["version"] as? Int == 1)
    }

    @Test func userDefaultsStoreRoundTrips() {
        let suite = "PreferencesTests.\(UUID().uuidString)"
        let store = UserDefaultsPreferencesStore(suiteName: suite)
        defer { UserDefaults(suiteName: suite)?.removePersistentDomain(forName: suite) }
        #expect(store.read(pubky: "x") == nil)
        var prefs = LocalPreferences.default
        prefs.privacy.showConfirm = false
        store.write(prefs, pubky: "x")
        #expect(store.read(pubky: "x")?.privacy.showConfirm == false)
    }
}
