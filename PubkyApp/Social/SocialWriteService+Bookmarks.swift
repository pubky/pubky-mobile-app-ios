import Foundation
import PubkyAppSpecsKit

extension SocialWriteService {
    /// `PUT /pub/pubky.app/bookmarks/{hash(uri)}` (web `BookmarkController.commitCreate`). `uri` is the bookmarked
    /// post's `pubky://…/pub/pubky.app/posts/{id}`.
    func bookmark(uri: String) async throws(SocialWriteError) {
        let object = try bookmarkObject(uri: uri)
        try await put(url: object.url, json: object.json)
    }

    /// `DELETE` of the same URL: the id is the hash of `uri`, so specs rebuilds it (web `commitDelete`).
    func unbookmark(uri: String) async throws(SocialWriteError) {
        let object = try bookmarkObject(uri: uri)
        try await delete(url: object.url)
    }

    /// The bookmark object from `pubky-app-specs` (web `createBookmark(uri)`): its hash id, path, URL and JSON.
    /// Nothing is written.
    private func bookmarkObject(uri: String) throws(SocialWriteError) -> SpecsObject {
        do {
            return try createBookmark(author: pubky, uri: uri)
        } catch {
            throw .invalid(String(describing: error))
        }
    }
}
