import Foundation

/// `pubky://` URI helpers that read both data layouts: 0.x (`/pub/pubky.app/…`) and social v1 (`/pub/social/v1/…`,
/// `/priv/social/v1/…`), which Nexus serves for migrated users since 2026-12-01. A port of the web's string helpers
/// (`src/core/models/models.utils.ts`: `parsePubkyUri`, `buildCompositeIdFromPubkyUri`, `isV1Address`); they are
/// form-agnostic on purpose, so a reference reads the same in either spelling. Which v1 URIs name media the data model
/// accepts is the crate's question (`v1MediaFilename`), not this file's.
enum SocialURI {
    /// The id segment a composite id is built from: the one after the last `posts` or `files`.
    enum Domain: String, Sendable {
        case posts
        case files
    }

    /// A `pubky://` URI split into its authority (the owner's pubky, case kept) and its path (`""` for a bare host,
    /// else starting with `/`).
    struct Parts: Equatable, Sendable {
        let authority: String
        let path: String
    }

    private static let scheme = "pubky://"

    /// Web `parsePubkyUri`: the scheme is case-insensitive, query and fragment are dropped, and an empty authority or one
    /// with userinfo (`@`) or a port (`:`) is refused.
    static func parse(_ uri: String) -> Parts? {
        guard uri.prefix(scheme.count).lowercased() == scheme else { return nil }
        let afterScheme = uri.dropFirst(scheme.count)
        let rest = afterScheme.prefix(while: { $0 != "?" && $0 != "#" })
        let authority: Substring
        let path: Substring
        if let slash = rest.firstIndex(of: "/") {
            authority = rest[..<slash]
            path = rest[slash...]
        } else {
            authority = rest
            path = ""
        }
        guard !authority.isEmpty, !authority.contains(":"), !authority.contains("@") else { return nil }
        return Parts(authority: String(authority), path: String(path))
    }

    /// Web `buildCompositeIdFromPubkyUri`: `author:id`, the id being the segment after the last `domain` segment. A 0.x
    /// post `posts/{id}`, a v1 reference `posts/{id}` and a v1 version `posts/{id}/{editId}.json` all give `{id}`; a v1
    /// file `files/{hash}.{ext}` gives the hash (cut at the first `.`, how Nexus keys media) and a 0.x file its id.
    static func compositeID(_ uri: String, domain: Domain) -> String? {
        guard let parts = parse(uri) else { return nil }
        let segments = parts.path.split(separator: "/", omittingEmptySubsequences: true)
        guard let index = segments.lastIndex(where: { $0 == domain.rawValue }), index + 1 < segments.count else { return nil }
        let segment = segments[index + 1]
        let id = domain == .files ? segment.prefix(while: { $0 != "." }) : segment
        guard !id.isEmpty else { return nil }
        return "\(parts.authority):\(id)"
    }

    /// The author and id of a post URI of either layout, or nil.
    static func post(_ uri: String) -> (author: String, id: String)? {
        guard let composite = compositeID(uri, domain: .posts), let colon = composite.firstIndex(of: ":") else { return nil }
        return (String(composite[..<colon]), String(composite[composite.index(after: colon)...]))
    }

    /// Web `isV1Address`: the URI addresses the v1 tree at all (`/pub/social/v1/` or `/priv/social/v1/`), whether or not
    /// the data model accepts the name.
    static func isV1Address(_ uri: String) -> Bool {
        guard let path = parse(uri)?.path else { return false }
        return path.hasPrefix("/pub/social/v1/") || path.hasPrefix("/priv/social/v1/")
    }

    /// Whether `path` is a v0 or v1 public profile (`/pub/pubky.app/profile.json`, `/pub/social/v1/profile.json`).
    static func isProfilePath(_ path: String) -> Bool {
        path == "/pub/pubky.app/profile.json" || path == "/pub/social/v1/profile.json"
    }
}
