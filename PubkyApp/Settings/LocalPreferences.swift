import Foundation
import Observation

/// Per-account preferences, shaped like the web's `SettingsState` (version 1) so they can later
/// round-trip with the homeserver `settings.json`. Stored on this device only for now.
struct LocalPreferences: Codable, Equatable, Sendable {
    struct Notifications: Codable, Equatable, Sendable {
        var follow = true
        var newFriend = true
        var tagPost = true
        var tagProfile = true
        var mention = true
        var reply = true
        var repost = true
        var postDeleted = true
        var postEdited = true
    }

    struct Privacy: Codable, Equatable, Sendable {
        var showConfirm = true
        var blurCensored = true
        var signOutInactive = false
        var requirePin = false
        var hideWhoToFollow = false
        var hideActiveFriends = false
        var hideSearch = false
        var neverShowPosts = false
    }

    var notifications = Notifications()
    var privacy = Privacy()
    /// Pubkys whose posts are hidden from feeds on this device.
    var muted: [String] = []
    /// Epoch milliseconds of the last change.
    var updatedAt: Int64 = 0
    var version = 1

    static let `default` = LocalPreferences()
}

/// Where preferences live. Keyed by pubky so accounts on one device don't share them.
protocol PreferencesStore: Sendable {
    func read(pubky: String) -> LocalPreferences?
    func write(_ preferences: LocalPreferences, pubky: String)
}

struct UserDefaultsPreferencesStore: PreferencesStore {
    /// `UserDefaults` is thread-safe but not marked `Sendable`; the suite name lets us rebuild it.
    private let suiteName: String?

    init(suiteName: String? = nil) {
        self.suiteName = suiteName
    }

    private var defaults: UserDefaults {
        suiteName.flatMap { UserDefaults(suiteName: $0) } ?? .standard
    }

    private func key(_ pubky: String) -> String { "preferences.v1.\(pubky)" }

    func read(pubky: String) -> LocalPreferences? {
        guard let data = defaults.data(forKey: key(pubky)) else { return nil }
        return try? JSONDecoder().decode(LocalPreferences.self, from: data)
    }

    func write(_ preferences: LocalPreferences, pubky: String) {
        guard let data = try? JSONEncoder().encode(preferences) else { return }
        defaults.set(data, forKey: key(pubky))
    }
}

/// Test and fixture store.
final class InMemoryPreferencesStore: PreferencesStore, @unchecked Sendable {
    private var values: [String: LocalPreferences]
    private let lock = NSLock()

    init(initial: [String: LocalPreferences] = [:]) {
        values = initial
    }

    func read(pubky: String) -> LocalPreferences? {
        lock.withLock { values[pubky] }
    }

    func write(_ preferences: LocalPreferences, pubky: String) {
        lock.withLock { values[pubky] = preferences }
    }
}

/// The signed-in account's preferences, persisted on every change. Installed in the environment
/// by `MainView` so feeds (muted authors), link opening (confirmation) and the settings screens
/// read one source.
@MainActor
@Observable
final class PreferencesModel {
    private(set) var preferences: LocalPreferences
    let pubky: String

    private let store: PreferencesStore

    init(store: PreferencesStore, pubky: String) {
        self.store = store
        self.pubky = pubky
        self.preferences = store.read(pubky: pubky) ?? .default
    }

    var mutedSet: Set<String> { Set(preferences.muted) }

    func isMuted(_ pubky: String) -> Bool { preferences.muted.contains(pubky) }

    func update(_ change: (inout LocalPreferences) -> Void) {
        var next = preferences
        change(&next)
        guard next != preferences else { return }
        next.updatedAt = Int64(Date().timeIntervalSince1970 * 1000)
        preferences = next
        store.write(next, pubky: self.pubky)
    }

    func setMuted(_ target: String, _ muted: Bool) {
        update { prefs in
            prefs.muted.removeAll { $0 == target }
            if muted { prefs.muted.append(target) }
        }
    }

    func reset() {
        update { $0 = .default }
    }
}
