import Foundation
import Observation

/// The users the moderation account flagged (web: the `moderation` table's profile rows). Filled by `NexusRepository`
/// from every user it decodes, saved whole on every change so a relaunch that shows cached pages still blurs, and
/// observed by avatars, so a change reaches those already on screen. One per app, held by the repository.
@MainActor
@Observable
final class ModeratedUsers {
    private(set) var flagged: Set<String>

    @ObservationIgnored private let defaults: UserDefaults?

    /// Starts from the saved set (`AccountDefaults.moderatedUsersKey`), so nothing is recorded before it is read.
    /// `nil`: memory only (fixtures, tests that do not relaunch).
    init(defaults: UserDefaults? = nil) {
        self.defaults = defaults
        flagged = Set(defaults?.stringArray(forKey: AccountDefaults.moderatedUsersKey) ?? [])
    }

    /// Notes each user's flag, true when the moderation account flagged them. On a change, publishes the new set and saves
    /// it; the save is a synchronous write in the order of the changes, so what is saved is always the latest.
    func record(_ flags: [String: Bool]) {
        var next = flagged
        for (pubky, isFlagged) in flags {
            if isFlagged {
                next.insert(pubky)
            } else {
                next.remove(pubky)
            }
        }
        // The same flags again redraw no avatar: `@Observable` already skips an equal set, and so does this check.
        if next != flagged { flagged = next }
        // Saved whenever the stored set differs, also when a sign-out removed the key while the set was in memory.
        guard let defaults else { return }
        if Set(defaults.stringArray(forKey: AccountDefaults.moderatedUsersKey) ?? []) != next {
            defaults.set(next.sorted(), forKey: AccountDefaults.moderatedUsersKey)
        }
    }
}
