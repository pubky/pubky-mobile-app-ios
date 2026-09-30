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

        init() {}

        /// Lenient: fields missing from an older document keep their defaults.
        init(from decoder: Decoder) throws {
            let c = try decoder.container(keyedBy: CodingKeys.self)
            follow = try c.decodeIfPresent(Bool.self, forKey: .follow) ?? follow
            newFriend = try c.decodeIfPresent(Bool.self, forKey: .newFriend) ?? newFriend
            tagPost = try c.decodeIfPresent(Bool.self, forKey: .tagPost) ?? tagPost
            tagProfile = try c.decodeIfPresent(Bool.self, forKey: .tagProfile) ?? tagProfile
            mention = try c.decodeIfPresent(Bool.self, forKey: .mention) ?? mention
            reply = try c.decodeIfPresent(Bool.self, forKey: .reply) ?? reply
            repost = try c.decodeIfPresent(Bool.self, forKey: .repost) ?? repost
            postDeleted = try c.decodeIfPresent(Bool.self, forKey: .postDeleted) ?? postDeleted
            postEdited = try c.decodeIfPresent(Bool.self, forKey: .postEdited) ?? postEdited
        }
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
        /// Web-only bookkeeping (`privacy.moderationBot`): preserved so a full-document write from
        /// this app never erases it.
        var moderationBot: String? = nil

        init() {}

        init(from decoder: Decoder) throws {
            let c = try decoder.container(keyedBy: CodingKeys.self)
            showConfirm = try c.decodeIfPresent(Bool.self, forKey: .showConfirm) ?? showConfirm
            blurCensored = try c.decodeIfPresent(Bool.self, forKey: .blurCensored) ?? blurCensored
            signOutInactive = try c.decodeIfPresent(Bool.self, forKey: .signOutInactive) ?? signOutInactive
            requirePin = try c.decodeIfPresent(Bool.self, forKey: .requirePin) ?? requirePin
            hideWhoToFollow = try c.decodeIfPresent(Bool.self, forKey: .hideWhoToFollow) ?? hideWhoToFollow
            hideActiveFriends = try c.decodeIfPresent(Bool.self, forKey: .hideActiveFriends) ?? hideActiveFriends
            hideSearch = try c.decodeIfPresent(Bool.self, forKey: .hideSearch) ?? hideSearch
            neverShowPosts = try c.decodeIfPresent(Bool.self, forKey: .neverShowPosts) ?? neverShowPosts
            moderationBot = try c.decodeIfPresent(String.self, forKey: .moderationBot)
        }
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

    private func key(_ pubky: String) -> String { AccountDefaults.preferencesKey(pubky) }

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

/// The signed-in account's preferences: persisted on this device on every change and, when a sync
/// service is attached, mirrored to the homeserver the way the web does (`settings.json` for the
/// toggles, one `mutes/{pubky}` object per mute). Installed in the environment by `MainView`.
@MainActor
@Observable
final class PreferencesModel {
    private(set) var preferences: LocalPreferences
    let pubky: String
    /// Last homeserver failure, for a transient notice; cleared on the next attempt.
    private(set) var lastError: SocialWriteError?
    private(set) var isSyncing = false

    /// How long a toggle waits for the next one before `settings.json` is written.
    static let pushDebounce: Duration = .milliseconds(600)

    private let store: PreferencesStore
    private let sync: PreferencesSyncService?
    private let pushDebounce: Duration
    private let sleep: DebounceSleep
    @ObservationIgnored private var pushTask: Task<Void, Never>?
    /// Mute writes in flight, one per target. A target is pending from the tap until the homeserver answered.
    @ObservationIgnored private var muteTasks: [String: Task<Void, Never>] = [:]
    /// Targets the viewer muted or unmuted since the current sync started reading the `mutes/` listing: that
    /// listing may predate the change even when its write has already finished (see `syncFromHomeserver`).
    @ObservationIgnored private var mutesChangedSinceListing: Set<String> = []

    init(store: PreferencesStore, pubky: String, sync: PreferencesSyncService? = nil, pushDebounce: Duration = PreferencesModel.pushDebounce, sleep: @escaping DebounceSleep = systemSleep) {
        self.store = store
        self.pubky = pubky
        self.sync = sync
        self.pushDebounce = pushDebounce
        self.sleep = sleep
        self.preferences = store.read(pubky: pubky) ?? .default
    }

    var mutedSet: Set<String> { Set(preferences.muted) }

    func isMuted(_ pubky: String) -> Bool { preferences.muted.contains(pubky) }

    func isMutePending(_ pubky: String) -> Bool { muteTasks[pubky] != nil }

    /// Changes the toggles locally and schedules a push of `settings.json`.
    func update(_ change: (inout LocalPreferences) -> Void) {
        guard apply(change) else { return }
        schedulePush()
    }

    /// Mutes or unmutes optimistically, writes the mute object, rolls back if the homeserver refuses.
    func setMuted(_ target: String, _ muted: Bool) {
        guard target != pubky, muteTasks[target] == nil, isMuted(target) != muted else { return }
        _ = apply { prefs in
            prefs.muted.removeAll { $0 == target }
            if muted { prefs.muted.append(target) }
        }
        guard let sync else { return }
        mutesChangedSinceListing.insert(target)
        lastError = nil
        muteTasks[target] = Task {
            defer { muteTasks[target] = nil }
            do {
                if muted { try await sync.mute(target) } else { try await sync.unmute(target) }
            } catch {
                _ = apply { prefs in
                    prefs.muted.removeAll { $0 == target }
                    if !muted { prefs.muted.append(target) }
                }
                lastError = error as? SocialWriteError ?? .homeserver(String(describing: error))
            }
        }
    }

    func unmuteAll() {
        for target in preferences.muted { setMuted(target, false) }
    }

    func reset() {
        update { $0 = .default }
    }

    func dismissError() { lastError = nil }

    // MARK: Homeserver sync

    /// Sign-in / foreground: adopt the remote document when it is newer (web `initializeSettings`),
    /// otherwise push ours; then take the homeserver's mute list as the truth.
    ///
    /// Up to three homeserver round trips that cannot be interrupted, so the task's cancellation is checked
    /// after each: once the caller is gone (the account signed out) the sync stops before its next call and
    /// changes nothing after the one in flight, and a cancelled sync is not an error to show.
    func syncFromHomeserver() async {
        guard let sync, !isSyncing else { return }
        isSyncing = true
        defer { isSyncing = false }
        do {
            let local = SettingsDocument(preferences)
            let fetched = try await sync.fetchSettings()
            guard !Task.isCancelled else { return }
            if let remote = fetched {
                if remote.isNewer(than: local) {
                    _ = apply { prefs in
                        prefs.notifications = remote.notifications
                        prefs.privacy = remote.privacy
                        prefs.updatedAt = remote.updatedAt
                        prefs.version = remote.version
                    }
                } else if local.updatedAt != remote.updatedAt || local.notifications != remote.notifications || local.privacy != remote.privacy {
                    // Ours is newer: carry the remote-only moderation-bot mark so a full-document
                    // replace never erases it (web `withRemoteModerationBot`).
                    if preferences.privacy.moderationBot == nil, let bot = remote.privacy.moderationBot {
                        _ = apply { $0.privacy.moderationBot = bot }
                    }
                    try await sync.pushSettings(preferences)
                }
            } else {
                if preferences.updatedAt == 0 { _ = apply { $0.updatedAt = Int64(Date().timeIntervalSince1970 * 1000) } }
                try await sync.pushSettings(preferences)
            }
            guard !Task.isCancelled else { return }
            mutesChangedSinceListing = []
            let listed = try await sync.fetchMutes()
            guard !Task.isCancelled else { return }
            // The listing is a snapshot from before any mute the viewer made while it was read: for those targets
            // the local answer is the newer one (an unmute, too), and it is what their own write will confirm or roll back.
            let keep = mutesChangedSinceListing.union(muteTasks.keys)
            _ = apply { $0.muted = Self.merged(listed: listed, local: $0.muted, keeping: keep) }
        } catch {
            guard !Task.isCancelled else { return }
            lastError = error
        }
    }

    /// The homeserver's mute list with the viewer's own answer kept for the targets in `keeping`.
    static func merged(listed: [String], local: [String], keeping: Set<String>) -> [String] {
        listed.filter { !keeping.contains($0) } + local.filter { keeping.contains($0) }
    }

    /// Debounced full-document PUT; the local copy is already saved, so a failure only shows a notice.
    private func schedulePush() {
        guard let sync else { return }
        pushTask?.cancel()
        pushTask = Task { [pushDebounce, sleep] in
            try? await sleep(pushDebounce)
            guard !Task.isCancelled else { return }
            do {
                try await sync.pushSettings(preferences)
            } catch {
                lastError = error as? SocialWriteError ?? .homeserver(String(describing: error))
            }
        }
    }

    /// Returns once the writes started so far have finished: the pending `settings.json` push and every mute.
    /// For tests, which must not guess how long the debounce and the homeserver take.
    func awaitIdle() async {
        await pushTask?.value
        for task in Array(muteTasks.values) { await task.value }
    }

    /// Applies a change, persists it and, when it touches what `settings.json` holds, stamps `updatedAt`.
    /// Returns `false` for a no-op.
    ///
    /// `muted` is not part of that document (the web stores mutes one object each under `mutes/`, and its
    /// `SettingsNormalizer.to` leaves them out), so a mute must not make this copy look newer than another
    /// device's toggles: the next sync would push the stale toggles over them.
    @discardableResult
    private func apply(_ change: (inout LocalPreferences) -> Void) -> Bool {
        var next = preferences
        change(&next)
        guard next != preferences else { return false }
        let touchesDocument = next.notifications != preferences.notifications || next.privacy != preferences.privacy
        if next.updatedAt == preferences.updatedAt, touchesDocument { next.updatedAt = Int64(Date().timeIntervalSince1970 * 1000) }
        preferences = next
        store.write(next, pubky: self.pubky)
        return true
    }
}
