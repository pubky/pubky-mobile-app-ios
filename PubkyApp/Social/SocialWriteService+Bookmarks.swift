import Foundation
import PubkyAppSpecsKit

extension SocialWriteService {
    /// `PUT /priv/social/v1/bookmarks/{filename}.json` (web `BookmarkController.commitCreate`).
    func bookmark(uri: String) async throws(SocialWriteError) {
        let canonical = Self.canonicalTargetURI(uri)
        let object: SpecsObject
        do {
            object = try v1CreateBookmark(author: pubky, target: canonical)
        } catch {
            throw .invalid(String(describing: error))
        }
        try await put(url: object.url, json: object.json)
    }

    /// `DELETE /priv/social/v1/bookmarks/{filename}.json` (`v1DeletionPaths`).
    func unbookmark(uri: String) async throws(SocialWriteError) {
        let canonical = Self.canonicalTargetURI(uri)
        let paths: [String]
        do {
            let filename = try v1BookmarkFilename(target: canonical)
            paths = try v1DeletionPaths(kind: "bookmark", id: filename, listings: [])
        } catch {
            throw .invalid(String(describing: error))
        }
        try await deletePaths(paths)
    }

    /// Lists `/priv/social/v1/bookmarks/` through the held session and resolves each entry's target post URI
    /// (inline via `v1BookmarkTarget`, or reading the JSON for `~<hash>.json` overflow entries).
    func fetchBookmarkedURIs() async throws(SocialWriteError) -> [String] {
        let prefix = "/priv/social/v1/bookmarks/"
        let entries: [String]
        do {
            entries = try await holder.perform(owner: pubky, epoch: pinnedEpoch) { session in
                try await session.listAll(path: prefix)
            }
        } catch {
            throw SocialWriteError(sessionFailure: error)
        }
        var uris: [String] = []
        for entry in entries {
            guard let leaf = entry.split(separator: "/").last.map(String.init),
                  leaf.hasSuffix(".json")
            else { continue }
            let stem = String(leaf.dropLast(5))
            if !stem.hasPrefix("~"), let decoded = try? v1BookmarkTarget(filename: stem, json: "{}") {
                uris.append(decoded)
            } else {
                let raw: String?
                do {
                    raw = try await holder.perform(owner: pubky, epoch: pinnedEpoch) { session in
                        try await session.getText(path: entry)
                    }
                } catch {
                    continue
                }
                if let raw, let decoded = try? v1BookmarkTarget(filename: stem, json: raw) {
                    uris.append(decoded)
                }
            }
        }
        return uris
    }
}
