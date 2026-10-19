import Foundation
import PubkyAppSpecsKit

/// A saved feed built by `pubky-app-specs` and ready to PUT: its id (the hash of its config), where it goes and what is
/// written. Plain fields, so it can cross isolation and be compared.
struct PreparedFeed: Equatable, Sendable {
    let id: String
    /// `pubky://{author}/pub/pubky.app/feeds/{id}`.
    let url: String
    let json: String

    /// The feed as written, the way a listing would read it back.
    var feed: CustomFeed? { CustomFeed.parse(id: id, json: json) }
}

extension SocialWriteService {
    /// The feed object from `pubky-app-specs` (web `createFeed` over `FeedNormalizer`): the draft normalised by
    /// `CustomFeedRules.specsInput`, the id the hash of its config, the path, URL and JSON. Nothing is written; `put(url:json:)`
    /// sends it. `.invalid` when specs rejects it (an unknown value, a tag that is not a valid label, an empty name).
    func feedObject(_ draft: CustomFeedDraft) throws(SocialWriteError) -> PreparedFeed {
        let input = CustomFeedRules.specsInput(draft)
        let config = SpecsFeedConfig(tags: input.tags, domainTags: input.domainTags, reach: input.reach, layout: input.layout, sort: input.sort, content: input.content)
        do {
            let object = try createFeed(author: pubky, name: input.name, icon: input.icon, config: config)
            return PreparedFeed(id: object.id, url: object.url, json: object.json)
        } catch {
            throw .invalid(String(describing: error))
        }
    }

    /// `DELETE /pub/pubky.app/feeds/{id}` (web `FeedApplication.commitDelete`).
    func deleteFeed(id: String) async throws(SocialWriteError) {
        try await delete(url: feedUri(author: pubky, feedId: id))
    }
}
