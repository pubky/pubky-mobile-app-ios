import Foundation

/// Whether an account has moved to the social v1 data layout: the web (pubky.app 1.15+, since 2026-12-01) migrates every
/// user at sign-in and writes `/pub/social/v1/profile.json` last. That file is the flip itself: Nexus switches the user to
/// `v1` on its PUT, and for a `v1` user it ignores every `pubky.app` write, so this app's writes for such an account would
/// be lost silently. Nexus lags the file, so its details are not asked. Nothing is kept: a migrated account is signed out
/// (`AppSessionModel.signOutMigrated`).
struct SocialEpochProbe: Sendable {
    let sdk: any PubkySDKClient

    /// `pubky://{pubky}/pub/social/v1/profile.json`.
    static func profileURL(_ pubky: String) -> String { "pubky://\(pubky)/pub/social/v1/profile.json" }

    /// One public read of the v1 `profile.json`: a file is true, a 404 false, anything else (no answer, another status,
    /// a refused address) nil.
    func isMigrated(pubky: String) async -> Bool? {
        do throws(PublicReadError) {
            _ = try await sdk.getPublic(url: Self.profileURL(pubky))
            return true
        } catch .notFound {
            return false
        } catch {
            return nil
        }
    }
}
