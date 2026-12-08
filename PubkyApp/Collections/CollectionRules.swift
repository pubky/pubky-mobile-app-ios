import Foundation

/// The rules of a collection's content envelope, ported from the web (`CollectionPostContent` in `post.collection.ts`,
/// `config/collections.ts`): what a name, description, member list and cover must be, and how adding or removing a post
/// changes it. A collection is a post of kind `collection` whose `content` is the JSON `{name, description, items,
/// cover_image, layout}`; the JSON itself is written by `pubky-app-specs` (`create_collection_post`,
/// `edit_collection_post`), so its key order is serde's. Pure: no IO, no state.
enum CollectionRules {
    /// The layout a collection asks to be shown in. `grid` is the wire value of what the web calls Cards.
    enum Layout: String, CaseIterable, Sendable {
        case grid
        case list
        case visual

        var title: String {
            switch self {
            case .grid: return "Cards"
            case .list: return "List"
            case .visual: return "Visual"
            }
        }
    }

    static let defaultLayout = Layout.grid

    /// Limits from `pubky-social-specs`, read once so a specs bump follows; counted in Unicode scalars, as specs counts them.
    static let nameMaxLength: Int = ComposeRules.specsLimit("collectionNameMaxLength") ?? 100
    static let descriptionMaxLength: Int = ComposeRules.specsLimit("collectionDescriptionMaxLength") ?? 500
    static let itemsMaxCount: Int = ComposeRules.specsLimit("collectionItemsMaxCount") ?? 100
    /// A member URI (`referenceUriMaxLength` in v1: 1024).
    static let uriMaxLength: Int = ComposeRules.specsLimit("referenceUriMaxLength") ?? 1024
    /// A collection cover URL (`imageUrlMaxLength` in v1: 300).
    static let coverMaxLength: Int = ComposeRules.specsLimit("imageUrlMaxLength") ?? 300

    /// The schemes a member URI or a cover URL may have (web `COLLECTION_COVER_IMAGE_ALLOWED_PROTOCOLS`).
    private static let allowedSchemes: Set<String> = ["pubky", "http", "https"]

    /// One member of a v1 collection (`{uri, note?}`).
    struct Item: Equatable, Sendable {
        var uri: String
        var note: String?
    }

    /// A collection's content, normalised.
    struct Envelope: Equatable, Sendable {
        var name: String
        var description: String
        /// Members, newest first (preserving per-item curator notes from v1 `{uri, note?}`).
        var entries: [Item]
        var coverImage: String?
        var layout: Layout

        /// Member URIs in order, matching the 0.x string list shape.
        var items: [String] { entries.map(\.uri) }

        init(name: String, description: String, entries: [Item], coverImage: String?, layout: Layout) {
            self.name = name
            self.description = description
            self.entries = entries
            self.coverImage = coverImage
            self.layout = layout
        }

        init(name: String, description: String, items: [String], coverImage: String?, layout: Layout) {
            self.init(
                name: name,
                description: description,
                entries: items.map { Item(uri: $0, note: nil) },
                coverImage: coverImage,
                layout: layout
            )
        }
    }

    /// Why the content was refused, with the web's messages.
    enum Failure: Error, Equatable, Sendable {
        case nameRequired
        case nameTooLong
        case descriptionTooLong
        case tooManyItems
        case itemRequired
        case itemTooLong
        case itemInvalid
        case coverTooLong
        case coverInvalid

        var message: String {
            switch self {
            case .nameRequired: return "Collection name is required"
            case .nameTooLong: return "Collection name is too long"
            case .descriptionTooLong: return "Collection description is too long"
            case .tooManyItems: return "Collection has too many items"
            case .itemRequired: return "Collection item URI is required"
            case .itemTooLong: return "Collection item URI is too long"
            case .itemInvalid: return "Collection item URI is invalid"
            case .coverTooLong: return "Collection cover image URL is too long"
            case .coverInvalid: return "Collection cover image URL is invalid"
            }
        }
    }

    /// Web `normalize`, in its order: the name and description trimmed (a missing description is `""`), the items trimmed
    /// and deduplicated (the first stays; an empty one, one over `uriMaxLength` or one that is not a `pubky`, `http` or
    /// `https` URL is refused), the cover trimmed and left out when empty, a layout that is none of the three becomes
    /// Cards; then the name, description and member count are checked.
    static func normalize(name: String, description: String?, items: [String], coverImage: String?, layout: String?) throws(Failure) -> Envelope {
        try normalizeEntries(
            name: name,
            description: description,
            entries: items.map { Item(uri: $0, note: nil) },
            coverImage: coverImage,
            layout: layout
        )
    }

    static func normalizeEntries(name: String, description: String?, entries rawEntries: [Item], coverImage: String?, layout: String?) throws(Failure) -> Envelope {
        let name = trimmed(name)
        let description = trimmed(description ?? "")
        let entries = try normalizedEntries(rawEntries)
        let cover = try normalizedCover(coverImage)
        let layout = layout.flatMap(Layout.init(rawValue:)) ?? defaultLayout

        guard !name.isEmpty else { throw .nameRequired }
        guard length(name) <= nameMaxLength else { throw .nameTooLong }
        guard length(description) <= descriptionMaxLength else { throw .descriptionTooLong }
        guard entries.count <= itemsMaxCount else { throw .tooManyItems }
        return Envelope(name: name, description: description, entries: entries, coverImage: cover, layout: layout)
    }

    /// Web `parse`: the envelope of a collection post's `content`, or nil when it is not one. Accepts both v1
    /// `{uri, note?}` item objects (preserving notes) and legacy 0.x string items.
    static func parse(_ content: String) -> Envelope? {
        guard let data = content.data(using: .utf8),
              let object = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let name = object["name"] as? String
        else { return nil }
        let description: String?
        switch object["description"] {
        case nil: description = nil
        case let value as String: description = value
        default: return nil
        }
        let entries: [Item]
        switch object["items"] {
        case nil: entries = []
        case let values as [Any]:
            var parsed: [Item] = []
            for value in values {
                if let uri = value as? String {
                    parsed.append(Item(uri: uri, note: nil))
                } else if let dict = value as? [String: Any], let uri = dict["uri"] as? String {
                    let note: String?
                    switch dict["note"] {
                    case nil, is NSNull: note = nil
                    case let s as String: note = s
                    default: return nil
                    }
                    parsed.append(Item(uri: uri, note: note))
                } else {
                    return nil
                }
            }
            entries = parsed
        default: return nil
        }
        let cover: String?
        switch object["cover_image"] {
        case nil, is NSNull: cover = nil
        case let value as String: cover = value
        default: return nil
        }
        return try? normalizeEntries(name: name, description: description, entries: entries, coverImage: cover, layout: object["layout"] as? String)
    }

    /// Web `addItem`: `uri` first, as the newest; the same envelope when that post is already present in any spelling
    /// (composite-id match, web `postReferenceSpellings`). Existing items' notes are preserved.
    static func adding(_ uri: String, to envelope: Envelope) throws(Failure) -> Envelope {
        let uri = trimmed(uri)
        let targetID = SocialURI.compositeID(uri, domain: .posts)
        guard !envelope.entries.contains(where: { matches($0.uri, uri: uri, compositeID: targetID) }) else { return envelope }
        return try normalizeEntries(
            name: envelope.name,
            description: envelope.description,
            entries: [Item(uri: uri, note: nil)] + envelope.entries,
            coverImage: envelope.coverImage,
            layout: envelope.layout.rawValue
        )
    }

    /// Web `removeItem`: the envelope without `uri` or any other spelling of the same post (matched by composite id,
    /// web `postReferenceSpellings`); the same envelope when nothing matches. Existing items' notes are preserved.
    static func removing(_ uri: String, from envelope: Envelope) throws(Failure) -> Envelope {
        let uri = trimmed(uri)
        let targetID = SocialURI.compositeID(uri, domain: .posts)
        let remaining = envelope.entries.filter { !matches($0.uri, uri: uri, compositeID: targetID) }
        guard remaining.count != envelope.entries.count else { return envelope }
        return try normalizeEntries(
            name: envelope.name,
            description: envelope.description,
            entries: remaining,
            coverImage: envelope.coverImage,
            layout: envelope.layout.rawValue
        )
    }

    // MARK: Pieces

    /// Whether `item` names the same member as `uri` (by composite id for post URIs of either layout, else exact).
    private static func matches(_ item: String, uri: String, compositeID: String?) -> Bool {
        if item == uri { return true }
        guard let compositeID else { return false }
        return SocialURI.compositeID(item, domain: .posts) == compositeID
    }

    private static func normalizedEntries(_ raw: [Item]) throws(Failure) -> [Item] {
        var entries: [Item] = []
        var seenURIs = Set<String>()
        var seenCompositeIDs = Set<String>()
        for entry in raw {
            let uri = trimmed(entry.uri)
            guard !uri.isEmpty else { throw .itemRequired }
            if seenURIs.contains(uri) { continue }
            if let compositeID = SocialURI.compositeID(uri, domain: .posts), seenCompositeIDs.contains(compositeID) {
                continue
            }
            guard length(uri) <= uriMaxLength else { throw .itemTooLong }
            guard hasAllowedScheme(uri) else { throw .itemInvalid }
            seenURIs.insert(uri)
            if let compositeID = SocialURI.compositeID(uri, domain: .posts) {
                seenCompositeIDs.insert(compositeID)
            }
            let note = entry.note.map(trimmed).flatMap { $0.isEmpty ? nil : $0 }
            entries.append(Item(uri: uri, note: note))
        }
        return entries
    }

    private static func normalizedCover(_ raw: String?) throws(Failure) -> String? {
        guard let raw else { return nil }
        let cover = trimmed(raw)
        guard !cover.isEmpty else { return nil }
        guard length(cover) <= coverMaxLength else { throw .coverTooLong }
        guard hasAllowedScheme(cover) else { throw .coverInvalid }
        return cover
    }

    /// Web `new URL(value)` and its protocol check.
    private static func hasAllowedScheme(_ value: String) -> Bool {
        guard let scheme = URL(string: value)?.scheme?.lowercased() else { return false }
        return allowedSchemes.contains(scheme)
    }

    private static func trimmed(_ value: String) -> String {
        value.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    /// Unicode scalars, the way specs counts (`chars().count()`).
    private static func length(_ value: String) -> Int {
        value.unicodeScalars.count
    }
}
