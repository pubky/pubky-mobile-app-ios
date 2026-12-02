import Foundation

/// Why a collection write did not happen.
enum CollectionWriteError: Error, Equatable, Sendable {
    /// The content broke one of the envelope's rules.
    case rules(CollectionRules.Failure)
    /// The collection is not on the homeserver (a 404), or it is a deleted one.
    case notFound
    /// The collection's content is not a collection envelope.
    case invalidContent
    /// The cover image could not be uploaded.
    case cover(ComposeFailure)
    /// Specs, the homeserver or the session refused.
    case write(SocialWriteError)

    /// The web's toast when adding a post to a collection or removing it fails (`usePostSaveTargets`): the error's own
    /// message, else "Failed to update collection.".
    var membershipMessage: String {
        switch self {
        case .rules(let failure): return failure.message
        case .notFound: return "Collection not found"
        case .invalidContent: return "Collection content is invalid"
        case .cover, .write: return "Failed to update collection."
        }
    }

    /// The web's toast when creating a collection fails (`useCreateCollection`): a lost session first, then the image
    /// size limits, else the error's own message, else "Failed to create collection.". A cover that did not upload
    /// without one of those reasons is "Failed to upload collection cover image".
    var createMessage: String {
        switch self {
        case .rules(let failure):
            return failure.message
        case .write(let error):
            return error == .notSignedIn || error.httpStatus == 401 ? ComposeFailure.sessionExpiredMessage : "Failed to create collection."
        case .cover(let failure):
            if failure.isSessionExpired { return ComposeFailure.sessionExpiredMessage }
            if case .media(.preparation(let error)) = failure {
                switch error {
                case .tooLarge: return ComposeFailure.rawSizeLimitMessage
                case .gifTooLarge: return ComposeFailure.gifSizeLimitMessage
                case .cannotCompress: return ComposeFailure.rasterSizeLimitMessage
                case .unsupportedType, .unreadable: break
                }
            }
            return "Failed to upload collection cover image"
        case .notFound, .invalidContent:
            return "Failed to create collection."
        }
    }
}

/// The envelope content now on the homeserver, and whether this write changed it (false: the fresh read already had it).
struct CollectionMembershipWrite: Equatable, Sendable {
    let content: String
    let changed: Bool
}

/// Creates collections and changes their members (web `PostController.commitCreateCollection` and
/// `commitUpdateCollectionItem`): the content is built and validated by `CollectionRules` and `pubky-app-specs`, then PUT
/// through `SocialWriteService`. Callers run it one write at a time (`LocalCollectionsModel.withWriteLock`).
struct CollectionWriteService: Sendable {
    let service: SocialWriteService
    let media: MediaWriteService

    /// A new collection holding `items` (post URIs), under a new post id. The cover goes up first when there is one (a
    /// blob, then its file record; the post's `cover_image` is the file's URI), then the post. Nothing is rolled back when
    /// the post is refused: the cover stays, as on the web. The session is read once. Returns the post and the cover as
    /// uploaded, whose file the caller owns from then on.
    func create(name: String, description: String, layout: CollectionRules.Layout, cover: URL?, items: [String]) async throws(CollectionWriteError) -> (post: PreparedPost, cover: UploadedAttachment?) {
        // The rules first, without the cover that is not uploaded yet, so nothing is uploaded for a form they refuse.
        do throws(CollectionRules.Failure) {
            _ = try CollectionRules.normalize(name: name, description: description, items: items, coverImage: nil, layout: layout.rawValue)
        } catch {
            throw .rules(error)
        }
        let pinned = try await pinnedService()
        var uploaded: UploadedAttachment?
        if let cover {
            do throws(MediaPublishError) {
                uploaded = try await media.uploadImage(cover, with: pinned)
            } catch {
                switch error {
                case .failed(let failure), .postOutcomeUnknown(let failure, _, _): throw .cover(failure)
                case .cancelled: throw .cover(.cancelled)
                }
            }
        }
        let envelope: CollectionRules.Envelope
        do throws(CollectionRules.Failure) {
            envelope = try CollectionRules.normalize(name: name, description: description, items: items, coverImage: uploaded?.fileURI, layout: layout.rawValue)
        } catch {
            throw .rules(error)
        }
        do throws(SocialWriteError) {
            let post = try pinned.collectionObject(envelope)
            try await pinned.put(url: post.url, json: post.json)
            return (post, uploaded)
        } catch {
            throw .write(error)
        }
    }

    /// Adds `itemURI` to the collection `id`, or removes it. Reads the collection fresh from the homeserver (the iOS
    /// stand-in for the web's local row: Nexus lags, so a second add read from there would drop the first, and the
    /// homeserver's copy keeps the lock and anything else on the post), changes its members and PUTs it back under the same
    /// id. When the fresh read already has the change (an add of a member that is there, a remove of one that is not)
    /// nothing is sent (web `commitUpdateCollectionItem`).
    func setMembership(of itemURI: String, inCollection id: String, add: Bool) async throws(CollectionWriteError) -> CollectionMembershipWrite {
        let pinned = try await pinnedService()
        let json: String
        do throws(SocialWriteError) {
            json = try await pinned.publishedPost(id: id)
        } catch {
            if error.httpStatus == 404 { throw .notFound }
            throw .write(error)
        }
        guard let content = Self.content(ofPostJSON: json) else { throw .invalidContent }
        // A deleted collection that Nexus keeps (replies, tags): the homeserver has nothing, but a stale copy could say so.
        guard content != PostTombstone.content else { throw .notFound }
        // Strict on purpose: an envelope with a non-string item (a v1 `{uri, note}`) is refused before any PUT, so a 0.x
        // write never drops a note. The readers use the lenient `CollectionContent.parse`.
        guard let current = CollectionRules.parse(content) else { throw .invalidContent }
        let next: CollectionRules.Envelope
        do throws(CollectionRules.Failure) {
            next = try add ? CollectionRules.adding(itemURI, to: current) : CollectionRules.removing(itemURI, from: current)
        } catch {
            throw .rules(error)
        }
        guard next.items != current.items else { return CollectionMembershipWrite(content: content, changed: false) }
        do throws(SocialWriteError) {
            let edited = try pinned.editedCollectionObject(id: id, postJSON: json, envelope: next)
            try await pinned.put(url: edited.url, json: edited.json)
            return CollectionMembershipWrite(content: edited.content, changed: true)
        } catch {
            throw .write(error)
        }
    }

    private func pinnedService() async throws(CollectionWriteError) -> SocialWriteService {
        do throws(SocialWriteError) {
            return try await service.pinned()
        } catch {
            throw .write(error)
        }
    }

    /// The `content` of a post's JSON.
    private static func content(ofPostJSON json: String) -> String? {
        guard let data = json.data(using: .utf8), let object = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else { return nil }
        return object["content"] as? String
    }
}
