import Foundation

/// The `UserDefaults` keys that hold one account's data, each ending in its pubky. They are named here, once, so
/// the models that write them and the sign-out that removes them cannot drift apart: a key added elsewhere without
/// a prefix in `prefixes` would outlive the account.
enum AccountDefaults {
    static func recentSearchesKey(_ pubky: String) -> String { "recentSearches.\(pubky)" }
    static func notificationsLastSeenKey(_ pubky: String) -> String { "notifications.lastSeen.\(pubky)" }
    static func preferencesKey(_ pubky: String) -> String { "preferences.v1.\(pubky)" }
    /// The homeserver has this account's `profile.json` (web `hasProfile`, persisted per account): it is not checked
    /// again.
    static func profileExistsKey(_ pubky: String) -> String { "profile.exists.\(pubky)" }
    static func composerDraftKey(_ pubky: String) -> String { "composerDraft.v1.\(pubky)" }

    /// What precedes the pubky in each key above.
    private static let prefixes = ["recentSearches.", "notifications.lastSeen.", "preferences.v1.", "profile.exists.", "composerDraft.v1."]

    /// Removes every account's recent searches, notification "last seen" marks, preferences, profile marks and saved
    /// composer draft. The session ended, so nothing recorded for an account may stay on the device (what the web's
    /// logout resets too); the next sign-in reads the preferences and mutes from the homeserver again.
    static func removeAll(from defaults: UserDefaults) {
        for key in defaults.dictionaryRepresentation().keys where prefixes.contains(where: key.hasPrefix) {
            defaults.removeObject(forKey: key)
        }
    }
}
