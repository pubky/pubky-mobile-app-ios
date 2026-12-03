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

    /// Limits from `pubky-app-specs`, read once so a specs bump follows; counted in Unicode scalars, as specs counts them.
    static let nameMaxLength: Int = ComposeRules.specsLimit("collectionNameMaxLength") ?? 100
    static let descriptionMaxLength: Int = ComposeRules.specsLimit("collectionDescriptionMaxLength") ?? 500
    static let itemsMaxCount: Int = ComposeRules.specsLimit("collectionItemsMaxCount") ?? 100
    /// A member URI and the cover URL (`postAttachmentUrlMaxLength`).
    static let uriMaxLength: Int = ComposeRules.specsLimit("postAttachmentUrlMaxLength") ?? 200

    /// The schemes a member URI or a cover URL may have (web `COLLECTION_COVER_IMAGE_ALLOWED_PROTOCOLS`).
    private static let allowedSchemes: Set<String> = ["pubky", "http", "https"]

    /// A collection's content, normalised.
    struct Envelope: Equatable, Sendable {
        var name: String
        var description: String
        /// `pubky://…/posts/{id}` URIs, newest first.
        var items: [String]
        var coverImage: String?
        var layout: Layout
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
        let name = trimmed(name)
        let description = trimmed(description ?? "")
        let items = try normalizedItems(items)
        let cover = try normalizedCover(coverImage)
        let layout = layout.flatMap(Layout.init(rawValue:)) ?? defaultLayout

        guard !name.isEmpty else { throw .nameRequired }
        guard length(name) <= nameMaxLength else { throw .nameTooLong }
        guard length(description) <= descriptionMaxLength else { throw .descriptionTooLong }
        guard items.count <= itemsMaxCount else { throw .tooManyItems }
        return Envelope(name: name, description: description, items: items, coverImage: cover, layout: layout)
    }

    /// Web `parse`: the envelope of a collection post's `content`, or nil when it is not one. The name must be a string
    /// and the description, items and cover must be of their types when present (a number for the cover, say, is not a
    /// collection); then it is normalised, and whatever normalisation refuses is not a collection either.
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
        let items: [String]
        switch object["items"] {
        case nil: items = []
        case let values as [Any]:
            let strings = values.compactMap { $0 as? String }
            guard strings.count == values.count else { return nil }
            items = strings
        default: return nil
        }
        let cover: String?
        switch object["cover_image"] {
        case nil, is NSNull: cover = nil
        case let value as String: cover = value
        default: return nil
        }
        return try? normalize(name: name, description: description, items: items, coverImage: cover, layout: object["layout"] as? String)
    }

    /// Web `addItem`: `uri` first, as the newest; the same envelope when that post is already present in any spelling
    /// (composite-id match). Differs from the web's `addItem`, which checks exact string equality.
    static func adding(_ uri: String, to envelope: Envelope) throws(Failure) -> Envelope {
        let uri = trimmed(uri)
        let targetID = SocialURI.compositeID(uri, domain: .posts)
        guard !envelope.items.contains(where: { matches($0, uri: uri, compositeID: targetID) }) else { return envelope }
        return try normalize(name: envelope.name, description: envelope.description, items: [uri] + envelope.items, coverImage: envelope.coverImage, layout: envelope.layout.rawValue)
    }

    /// Web `removeItem`: the envelope without `uri` or any other spelling of the same post (matched by composite id); the
    /// same envelope when nothing matches.
    static func removing(_ uri: String, from envelope: Envelope) throws(Failure) -> Envelope {
        let uri = trimmed(uri)
        let targetID = SocialURI.compositeID(uri, domain: .posts)
        let remaining = envelope.items.filter { !matches($0, uri: uri, compositeID: targetID) }
        guard remaining.count != envelope.items.count else { return envelope }
        return try normalize(name: envelope.name, description: envelope.description, items: remaining, coverImage: envelope.coverImage, layout: envelope.layout.rawValue)
    }

    // MARK: Pieces

    /// Whether `item` names the same member as `uri` (by composite id for post URIs of either layout, else exact).
    private static func matches(_ item: String, uri: String, compositeID: String?) -> Bool {
        if item == uri { return true }
        guard let compositeID else { return false }
        return SocialURI.compositeID(item, domain: .posts) == compositeID
    }

    private static func normalizedItems(_ raw: [String]) throws(Failure) -> [String] {
        var items: [String] = []
        var seen = Set<String>()
        for entry in raw {
            let item = trimmed(entry)
            guard !item.isEmpty else { throw .itemRequired }
            if seen.contains(item) { continue }
            guard length(item) <= uriMaxLength else { throw .itemTooLong }
            guard hasAllowedScheme(item) else { throw .itemInvalid }
            seen.insert(item)
            items.append(item)
        }
        return items
    }

    private static func normalizedCover(_ raw: String?) throws(Failure) -> String? {
        guard let raw else { return nil }
        let cover = trimmed(raw)
        guard !cover.isEmpty else { return nil }
        guard length(cover) <= uriMaxLength else { throw .coverTooLong }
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
