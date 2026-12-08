import Foundation
import PubkyAppSpecsKit

/// A saved feed built by `pubky-social-specs` and ready to PUT under `/priv/social/v1/feeds/{id}.json`.
struct PreparedFeed: Equatable, Sendable {
    let id: String
    /// `pubky://{author}/priv/social/v1/feeds/{id}.json`.
    let url: String
    let json: String

    /// The feed as written, the way a listing would read it back.
    var feed: CustomFeed? { CustomFeed.parse(id: id, json: json) }
}

extension SocialWriteService {
    /// The v1 feed object from `pubky-social-specs` (`v1CreateFeed`): written to `/priv/social/v1/feeds/{id}.json`.
    func feedObject(_ draft: CustomFeedDraft) throws(SocialWriteError) -> PreparedFeed {
        let input = CustomFeedRules.specsInput(draft)
        let config = V1FeedConfig(
            tags: input.tags,
            domainTags: input.domainTags,
            reach: input.reach,
            layout: input.layout,
            sort: input.sort,
            content: input.content
        )
        do {
            let object = try v1CreateFeed(author: pubky, name: input.name, icon: input.icon, config: config)
            return PreparedFeed(id: object.id, url: object.url, json: object.json)
        } catch {
            throw .invalid(String(describing: error))
        }
    }

    /// Deletes a saved feed using `v1DeletionPaths` (v1 public copy then private copy, 404 ignored).
    func deleteFeed(id: String) async throws(SocialWriteError) {
        let v1Paths: [String]
        do {
            v1Paths = try v1DeletionPaths(kind: "feed", id: id, listings: [])
        } catch {
            throw .invalid(String(describing: error))
        }
        try await deletePaths(v1Paths)
    }
}
