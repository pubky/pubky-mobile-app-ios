import Foundation

/// `kind: collection` posts store `{"name", "description", "items", "cover_image", "layout"}` in
/// `content` (web `parseCollectionContent`). Only `name` is required.
struct CollectionContent: Equatable, Sendable {
    let name: String
    let description: String?
    /// `pubky://…/posts/{id}` URIs of the collected posts.
    let items: [String]
    /// Free-form: an `http(s)` URL or a homeserver `pubky://{owner}/pub/pubky.app/files/{id}` URI.
    let coverImage: String?

    static func parse(_ raw: String) -> CollectionContent? {
        guard let data = raw.data(using: .utf8),
              let object = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let name = object["name"] as? String
        else { return nil }
        return CollectionContent(
            name: name,
            description: object["description"] as? String,
            items: (object["items"] as? [Any])?.compactMap { $0 as? String } ?? [],
            coverImage: object["cover_image"] as? String
        )
    }

    /// Resolves `cover_image` the way the web's `resolveCollectionCoverImage` does: web URLs as-is,
    /// homeserver file URIs through the CDN (`feed` rendition), anything else no cover.
    func coverURL(endpoints: NexusEndpoints) -> URL? {
        guard let raw = coverImage?.trimmingCharacters(in: .whitespacesAndNewlines), !raw.isEmpty else { return nil }
        if raw.hasPrefix("pubky://") {
            let path = raw.dropFirst("pubky://".count).split(separator: "/").map(String.init)
            // owner / pub / pubky.app / files / id
            guard path.count == 5, path[1] == "pub", path[2] == "pubky.app", path[3] == "files" else { return nil }
            return endpoints.fileURL(relativePath: "\(path[0])/\(path[4])/feed")
        }
        guard let url = URL(string: raw), let scheme = url.scheme?.lowercased(), scheme == "http" || scheme == "https" else { return nil }
        return url
    }
}
