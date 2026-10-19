import Foundation

/// Why a saved-feed write did not happen.
enum FeedWriteError: Error, Equatable, Sendable {
    /// The draft broke a rule the web checks before it writes (`CustomFeedRules.validateTagScope`).
    case rules(CustomFeedRules.Failure)
    /// Specs refused the object, or the homeserver or the session did.
    case write(SocialWriteError)
}

/// Creates, updates and deletes the viewer's saved feeds (web `FeedApplication`): build with specs, then PUT or DELETE.
/// Built on `SocialWriteService`, which stays the only type that touches the SDK and the session.
struct FeedWriteService: Sendable {
    let service: SocialWriteService

    /// Validates, builds and PUTs a new feed; returns it as written.
    func create(_ draft: CustomFeedDraft) async throws(FeedWriteError) -> CustomFeed {
        let prepared = try prepare(draft)
        try await put(prepared)
        return try written(prepared)
    }

    /// Writes `existing` again as `draft`. The id is the hash of the config, so a new name or icon keeps it and the PUT
    /// goes to the same URL; a change to anything else is a new file: the new one is PUT, then the old one DELETEd,
    /// its failure ignored (web `persist` with `existingId`; the new file is already there, so a stale old one is not
    /// worth failing the edit for). The old file is the one `existing.id` names, where the listing found it.
    func update(_ existing: CustomFeed, to draft: CustomFeedDraft) async throws(FeedWriteError) -> CustomFeed {
        let prepared = try prepare(draft)
        try await put(prepared)
        if prepared.id != existing.id {
            try? await service.deleteFeed(id: existing.id)
        }
        return try written(prepared)
    }

    /// DELETEs the feed's file. No confirmation, as the web's Delete Feed.
    func delete(_ feed: CustomFeed) async throws(FeedWriteError) {
        do throws(SocialWriteError) {
            try await service.deleteFeed(id: feed.id)
        } catch {
            throw .write(error)
        }
    }

    private func prepare(_ draft: CustomFeedDraft) throws(FeedWriteError) -> PreparedFeed {
        do throws(CustomFeedRules.Failure) {
            try CustomFeedRules.validateTagScope(draft)
        } catch {
            throw .rules(error)
        }
        do throws(SocialWriteError) {
            return try service.feedObject(draft)
        } catch {
            throw .write(error)
        }
    }

    private func put(_ prepared: PreparedFeed) async throws(FeedWriteError) {
        do throws(SocialWriteError) {
            try await service.put(url: prepared.url, json: prepared.json)
        } catch {
            throw .write(error)
        }
    }

    private func written(_ prepared: PreparedFeed) throws(FeedWriteError) -> CustomFeed {
        guard let feed = prepared.feed else { throw .write(.invalid("the feed just built does not read back")) }
        return feed
    }
}
