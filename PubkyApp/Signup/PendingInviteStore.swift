import Foundation
import os

/// The invite code a valid SMS check handed out, waiting for Ring (web `inviteCode` in the persisted onboarding store).
/// Single-use and makes an account: never logged.
struct PendingInvite: Codable, Equatable, Sendable {
    /// Seven days. The homeserver never expires a code (it checks only `used_by`); this only keeps a forgotten code from
    /// coming back months later. The web keeps it with no limit.
    static let maxAge: TimeInterval = 7 * 24 * 60 * 60

    let homeserver: String
    let code: String
    let savedAt: Date

    /// For this homeserver (a build with another configured key drops it), and `now.timeIntervalSince(savedAt) < maxAge`.
    func isUsable(homeserver: String, now: Date) -> Bool {
        self.homeserver == homeserver && now.timeIntervalSince(savedAt) < Self.maxAge
    }
}

protocol PendingInviteStore: Sendable {
    func read() -> PendingInvite?
    func write(_ invite: PendingInvite)
    func remove()
}

/// JSON under `signup.pendingInvite.v1`. Not an `AccountDefaults` key: it belongs to no account yet. A launch with no
/// session runs `AccountDefaults.removeAll` (`AppSessionModel`), which must not drop it.
struct UserDefaultsPendingInviteStore: PendingInviteStore {
    static let key = "signup.pendingInvite.v1"

    /// `UserDefaults` is thread-safe but not marked `Sendable`; the suite name lets us rebuild it.
    private let suiteName: String?

    init(suiteName: String? = nil) {
        self.suiteName = suiteName
    }

    private var defaults: UserDefaults {
        suiteName.flatMap { UserDefaults(suiteName: $0) } ?? .standard
    }

    func read() -> PendingInvite? {
        guard let data = defaults.data(forKey: Self.key) else { return nil }
        return try? JSONDecoder().decode(PendingInvite.self, from: data)
    }

    func write(_ invite: PendingInvite) {
        guard let data = try? JSONEncoder().encode(invite) else { return }
        defaults.set(data, forKey: Self.key)
    }

    func remove() {
        defaults.removeObject(forKey: Self.key)
    }
}

#if DEBUG
/// Tests and previews: the saved invite lives in memory only.
final class InMemoryPendingInviteStore: PendingInviteStore {
    private let saved: OSAllocatedUnfairLock<PendingInvite?>

    init(initial: PendingInvite? = nil) {
        saved = OSAllocatedUnfairLock(initialState: initial)
    }

    func read() -> PendingInvite? { saved.withLock { $0 } }

    func write(_ invite: PendingInvite) { saved.withLock { $0 = invite } }

    func remove() { saved.withLock { $0 = nil } }
}
#endif
