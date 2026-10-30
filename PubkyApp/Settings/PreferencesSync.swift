import Foundation
import PubkyAppSpecsKit

/// What the web stores at `pubky://{pubky}/pub/pubky.app/settings.json` (`SettingsJson`): the
/// preferences minus `muted`, which lives as one object per mutee under `mutes/`.
struct SettingsDocument: Codable, Equatable, Sendable {
    var notifications: LocalPreferences.Notifications
    var privacy: LocalPreferences.Privacy
    var updatedAt: Int64
    var version: Int

    init(_ preferences: LocalPreferences) {
        notifications = preferences.notifications
        privacy = preferences.privacy
        updatedAt = preferences.updatedAt
        version = preferences.version
    }

    /// Lenient decode: missing nested fields keep their defaults, unknown keys are ignored, like the
    /// web's `SettingsNormalizer.from`.
    static func parse(_ json: String) -> SettingsDocument? {
        guard let data = json.data(using: .utf8),
              let object = try? JSONSerialization.jsonObject(with: data) as? [String: Any]
        else { return nil }
        var document = SettingsDocument(.default)
        if let notifications = object["notifications"] as? [String: Any], let data = try? JSONSerialization.data(withJSONObject: notifications) {
            document.notifications = (try? Self.lenient.decode(LocalPreferences.Notifications.self, from: data)) ?? document.notifications
        }
        if let privacy = object["privacy"] as? [String: Any], let data = try? JSONSerialization.data(withJSONObject: privacy) {
            document.privacy = (try? Self.lenient.decode(LocalPreferences.Privacy.self, from: data)) ?? document.privacy
        }
        document.updatedAt = (object["updatedAt"] as? NSNumber)?.int64Value ?? 0
        document.version = (object["version"] as? NSNumber)?.intValue ?? 1
        return document
    }

    /// Web conflict rule: remote wins on a higher version, or the same version with a newer stamp.
    func isNewer(than other: SettingsDocument) -> Bool {
        version > other.version || (version == other.version && updatedAt > other.updatedAt)
    }

    private static let lenient = JSONDecoder()
}

/// Reads and writes the signed-in user's settings document, mute objects and notifications read mark on their
/// homeserver. Reads go through the SDK's public storage (no session); writes use the Keychain session.
struct PreferencesSyncService: Sendable {
    let sdk: any PubkySDKClient
    let store: any SessionStore
    let pubky: String

    var settingsURL: String { "pubky://\(pubky)/pub/pubky.app/settings.json" }
    var mutesDirectory: String { "pubky://\(pubky)/pub/pubky.app/mutes/" }
    /// `PubkyAppLastRead`: until when the notifications have been read, in Unix ms, shared with the web and every
    /// other device. pubky-app #2990 moves it to `/priv/app.pubky/v1/last_read.json` with social v1.
    var lastReadURL: String { "pubky://\(pubky)/pub/pubky.app/last_read" }

    /// `nil` when the file does not exist yet.
    func fetchSettings() async throws(SocialWriteError) -> SettingsDocument? {
        let raw = await sdk.getPublic(url: settingsURL)
        switch SDKResponseDecoder.payload(from: raw) {
        case .success(let json):
            guard let document = SettingsDocument.parse(json) else { throw .homeserver("malformed settings.json") }
            return document
        case .failure(.sdk(let message)) where message.contains("404"):
            return nil
        case .failure(.sdk(let message)):
            throw .homeserver(message)
        case .failure:
            throw .homeserver("malformed response")
        }
    }

    func pushSettings(_ preferences: LocalPreferences) async throws(SocialWriteError) {
        let document = SettingsDocument(preferences)
        guard let data = try? JSONEncoder().encode(document) else { throw .invalid("settings") }
        let secret = try sessionSecret()
        try Self.check(await sdk.putWithSession(url: settingsURL, content: String(decoding: data, as: UTF8.self), sessionSecret: secret))
    }

    /// `nil` when the file does not exist yet (the web writes it on its first sign-in).
    func fetchLastRead() async throws(SocialWriteError) -> NexusTimestamp? {
        let raw = await sdk.getPublic(url: lastReadURL)
        switch SDKResponseDecoder.payload(from: raw) {
        case .success(let json):
            guard let data = json.data(using: .utf8),
                  let object = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
                  let timestamp = (object["timestamp"] as? NSNumber)?.int64Value
            else { throw .homeserver("malformed last_read") }
            return timestamp
        case .failure(.sdk(let message)) where message.contains("404"):
            return nil
        case .failure(.sdk(let message)):
            throw .homeserver(message)
        case .failure:
            throw .homeserver("malformed response")
        }
    }

    /// `PUT /pub/pubky.app/last_read` (web `NotificationController.markAllAsRead`).
    func pushLastRead(_ timestamp: NexusTimestamp) async throws(SocialWriteError) {
        guard timestamp > 0 else { throw .invalid("last_read") }
        let secret = try sessionSecret()
        try Self.check(await sdk.putWithSession(url: lastReadURL, content: #"{"timestamp":\#(timestamp)}"#, sessionSecret: secret))
    }

    /// Mutee pubkys from the `mutes/` directory listing; a missing directory is an empty list.
    func fetchMutes() async throws(SocialWriteError) -> [String] {
        let raw = await sdk.listPublic(url: mutesDirectory)
        switch SDKResponseDecoder.payload(from: raw) {
        case .success(let json):
            guard let data = json.data(using: .utf8), let urls = try? JSONDecoder().decode([String].self, from: data) else { throw .homeserver("malformed listing") }
            return urls.compactMap { $0.split(separator: "/").last.map(String.init) }.filter { !$0.isEmpty }
        case .failure(.sdk(let message)) where message.contains("404"):
            return []
        case .failure(.sdk(let message)):
            throw .homeserver(message)
        case .failure:
            throw .homeserver("malformed response")
        }
    }

    /// `PUT /pub/pubky.app/mutes/{target}`.
    func mute(_ target: String) async throws(SocialWriteError) {
        let object: SpecsObject
        do { object = try createMute(author: pubky, mutee: target) } catch { throw .invalid(String(describing: error)) }
        let secret = try sessionSecret()
        try Self.check(await sdk.putWithSession(url: object.url, content: object.json, sessionSecret: secret))
    }

    /// `DELETE /pub/pubky.app/mutes/{target}`.
    func unmute(_ target: String) async throws(SocialWriteError) {
        let object: SpecsObject
        do { object = try createMute(author: pubky, mutee: target) } catch { throw .invalid(String(describing: error)) }
        let secret = try sessionSecret()
        try Self.check(await sdk.deleteWithSession(url: object.url, sessionSecret: secret))
    }

    private func sessionSecret() throws(SocialWriteError) -> String {
        guard case .supported(let stored)? = try? store.read(), stored.pubky == pubky else { throw .notSignedIn }
        return stored.sessionSecret
    }

    private static func check(_ raw: [String]) throws(SocialWriteError) {
        switch SDKResponseDecoder.acknowledgement(from: raw) {
        case .success: return
        case .failure(.sdk(let message)): throw .homeserver(message)
        case .failure: throw .homeserver("malformed response")
        }
    }
}
