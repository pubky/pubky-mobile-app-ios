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

/// Reads and writes the signed-in user's private settings document, mute objects and notifications read mark on their
/// homeserver through the held session (`/priv/app.pubky/v1/settings.json`, `/priv/app.pubky/v1/last_read.json`,
/// `/priv/social/v1/mutes/`).
struct PreferencesSyncService: Sendable {
    let sdk: any PubkySDKClient
    let holder: SessionHolder
    let pubky: String

    var settingsURL: String { "pubky://\(pubky)/priv/app.pubky/v1/settings.json" }
    var legacySettingsURL: String { "pubky://\(pubky)/pub/pubky.app/settings.json" }
    var mutesDirectory: String { "pubky://\(pubky)/priv/social/v1/mutes/" }
    /// `PubkyAppLastRead`: until when the notifications have been read, in Unix ms, under `/priv/app.pubky/v1/last_read.json`.
    var lastReadURL: String { "pubky://\(pubky)/priv/app.pubky/v1/last_read.json" }
    var legacyLastReadURL: String { "pubky://\(pubky)/pub/pubky.app/last_read" }

    /// `nil` when neither the v1 private settings file nor a legacy 0.x copy exists yet.
    func fetchSettings() async throws(SocialWriteError) -> SettingsDocument? {
        let json: String?
        if let v1 = try await getText(url: settingsURL) {
            json = v1
        } else {
            json = try? await sdk.getPublic(url: legacySettingsURL)
        }
        guard let json else { return nil }
        guard let document = SettingsDocument.parse(json) else { throw .homeserver("malformed settings.json") }
        return document
    }

    func pushSettings(_ preferences: LocalPreferences) async throws(SocialWriteError) {
        let document = SettingsDocument(preferences)
        guard let data = try? JSONEncoder().encode(document) else { throw .invalid("settings") }
        try await put(url: settingsURL, content: String(decoding: data, as: UTF8.self))
    }

    /// `nil` when neither `/priv/app.pubky/v1/last_read.json` nor a legacy `/pub/pubky.app/last_read` exists yet.
    func fetchLastRead() async throws(SocialWriteError) -> NexusTimestamp? {
        let json: String?
        if let v1 = try await getText(url: lastReadURL) {
            json = v1
        } else {
            json = try? await sdk.getPublic(url: legacyLastReadURL)
        }
        guard let json else { return nil }
        guard let data = json.data(using: .utf8),
              let object = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let timestamp = (object["timestamp"] as? NSNumber)?.int64Value
        else { throw .homeserver("malformed last_read") }
        return timestamp
    }

    /// `PUT /priv/app.pubky/v1/last_read.json` (web `NotificationController.markAllAsRead`).
    func pushLastRead(_ timestamp: NexusTimestamp) async throws(SocialWriteError) {
        guard timestamp > 0 else { throw .invalid("last_read") }
        try await put(url: lastReadURL, content: #"{"timestamp":\#(timestamp)}"#)
    }

    /// Mutee pubkys from `/priv/social/v1/mutes/`; a missing directory is an empty list.
    func fetchMutes() async throws(SocialWriteError) -> [String] {
        let urls: [String]
        do {
            urls = try await holder.perform(owner: pubky) { session in
                try await session.listAll(path: mutesDirectory)
            }
        } catch {
            throw SocialWriteError(sessionFailure: error)
        }
        return urls.compactMap { url -> String? in
            if let parsed = try? v1ParseUri(uri: url), parsed.resource == "mutes", let id = parsed.resourceId, !id.isEmpty {
                return id
            }
            guard let leaf = url.split(separator: "/").last.map(String.init), !leaf.isEmpty else { return nil }
            return leaf.hasSuffix(".json") ? String(leaf.dropLast(5)) : leaf
        }
    }

    /// `PUT /priv/social/v1/mutes/{target}.json`.
    func mute(_ target: String) async throws(SocialWriteError) {
        let object: SpecsObject
        do { object = try v1CreateMute(author: pubky, mutee: target) } catch { throw .invalid(String(describing: error)) }
        try await put(url: object.url, content: object.json)
    }

    /// Cross-epoch `DELETE` of a mute: legacy `/pub/pubky.app/mutes/{target}` first (404 ignored), then
    /// `/priv/social/v1/mutes/{target}.json`.
    func unmute(_ target: String) async throws(SocialWriteError) {
        let paths: [String]
        do { paths = try v1DeletionPaths(kind: "mute", id: target, listings: []) } catch { throw .invalid(String(describing: error)) }
        for raw in paths {
            let url = raw.hasPrefix("pubky://") ? raw : "pubky://\(pubky)\(raw.hasPrefix("/") ? raw : "/\(raw)")"
            do {
                try await delete(url: url)
            } catch {
                if error.httpStatus == 404 { continue }
                throw error
            }
        }
    }

    private func getText(url: String) async throws(SocialWriteError) -> String? {
        do {
            return try await holder.perform(owner: pubky) { session in
                try await session.getText(path: url)
            }
        } catch {
            throw SocialWriteError(sessionFailure: error)
        }
    }

    private func delete(url: String) async throws(SocialWriteError) {
        do {
            try await holder.perform(owner: pubky) { session in
                try await session.delete(path: url)
            }
        } catch {
            throw SocialWriteError(sessionFailure: error)
        }
    }

    private func put(url: String, content: String) async throws(SocialWriteError) {
        do {
            try await holder.perform(owner: pubky) { session in
                try await session.putText(path: url, text: content)
            }
        } catch {
            throw SocialWriteError(sessionFailure: error)
        }
    }
}
