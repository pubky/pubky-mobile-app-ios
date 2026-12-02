import Foundation
import PubkyAppSpecsKit

/// `kind: collection` posts store `{"name", "description", "items", "cover_image", "layout"}` in
/// `content` (web `parseCollectionContent`). Only `name` is required. Every reader of a collection's members goes
/// through here; `CollectionRules.parse`, the strict one, is for the membership write alone.
struct CollectionContent: Equatable, Sendable {
    let name: String
    let description: String?
    /// `pubky://…/posts/{id}` URIs of the collected posts, in either layout's spelling.
    let items: [String]
    /// Free-form: an `http(s)` URL or a homeserver file URI (`pubky://{owner}/pub/pubky.app/files/{id}`, or a v1
    /// `pubky://{owner}/pub/social/v1/files/{hash}.{ext}`).
    let coverImage: String?

    /// Web `parseCollectionContent`, in either spelling of `items`: 0.x plain URIs, or v1 `{uri, note}` objects, whose
    /// notes are not shown and are dropped here; anything else in the list is skipped.
    static func parse(_ raw: String) -> CollectionContent? {
        guard let data = raw.data(using: .utf8),
              let object = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let name = object["name"] as? String
        else { return nil }
        return CollectionContent(
            name: name,
            description: object["description"] as? String,
            items: (object["items"] as? [Any])?.compactMap(Self.itemURI) ?? [],
            coverImage: object["cover_image"] as? String
        )
    }

    /// Web `collectionItemUris`: a string, or the string `uri` of an object.
    private static func itemURI(_ item: Any) -> String? {
        if let uri = item as? String { return uri }
        return (item as? [String: Any])?["uri"] as? String
    }

    /// The members as `author:id`, in order and without repeats: what membership is compared by, so a post is a member
    /// whichever layout's spelling the envelope holds it in (web `collectionItemsToPostIds`).
    var memberIDs: [String] { NexusRepository.compositeIDs(fromPostURIs: items) }

    /// Resolves `cover_image` the way the web's `resolveCollectionCoverImage` does: web URLs as-is, a 0.x or v1 public
    /// homeserver file through the CDN (`feed` rendition, the v1 route for a v1 file), anything else no cover.
    func coverURL(endpoints: NexusEndpoints) -> URL? {
        guard let raw = coverImage?.trimmingCharacters(in: .whitespacesAndNewlines), !raw.isEmpty else { return nil }
        if raw.hasPrefix("pubky://") {
            guard let parts = SocialURI.parse(raw) else { return nil }
            if let filename = v1MediaFilename(uri: raw) {
                return endpoints.fileURL(relativePath: "\(parts.authority)/\(filename)/feed")
            }
            let path = parts.path.split(separator: "/", omittingEmptySubsequences: false).dropFirst().map(String.init)
            // pub / pubky.app / files / id
            guard path.count == 4, path[0] == "pub", path[1] == "pubky.app", path[2] == "files", !path[3].isEmpty, !path[3].contains(".") else { return nil }
            return endpoints.fileURL(relativePath: "\(parts.authority)/\(path[3])/feed")
        }
        guard let url = URL(string: raw), let scheme = url.scheme?.lowercased(), scheme == "http" || scheme == "https" else { return nil }
        return url
    }
}
