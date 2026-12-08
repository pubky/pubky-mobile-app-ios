import Foundation

/// What the viewer wants a saved feed to be: the form's fields, as the raw spec values a stored feed carries (web
/// `TFeedCreateParams`). Plain data, so it can be validated, normalised and compared without a view.
struct CustomFeedDraft: Equatable, Sendable {
    var name: String
    var icon: String
    var tags: [String]
    var domainTags: [String]
    /// `following`, `followers`, `friends`, `all`, `wot` or `me`.
    var reach: String
    /// `recent` or `popularity`.
    var sort: String
    /// `columns`, `wide`, `visual`, `list` or `cards`.
    var layout: String
    /// A post kind (`short`, `long`, `image`, `video`, `link`, `file`, `collection`), nil for all.
    var content: String?

    /// A new feed's defaults (web `.types.ts`): the default icon, reach All, sort Recent, layout Columns, content All.
    static let defaults = CustomFeedDraft(
        name: "",
        icon: CustomFeedRules.defaultIcon,
        tags: [],
        domainTags: [],
        reach: "all",
        sort: "recent",
        layout: "columns",
        content: nil
    )
}

extension CustomFeedDraft {
    /// Every stored field of `feed` (web `prepareUpdateParams` starts from the stored feed and merges the changes into
    /// it), so an edit keeps what the form does not offer.
    init(feed: CustomFeed) {
        self.init(
            name: feed.name,
            icon: feed.icon ?? CustomFeedRules.defaultIcon,
            tags: feed.config.tags ?? [],
            domainTags: feed.config.domainTags ?? [],
            reach: feed.config.reach,
            sort: feed.config.sort,
            layout: feed.config.layout,
            content: feed.config.content
        )
    }
}

/// The rules of saving a feed, ported from the web (`FeedNormalizer`, `FeedValidators`, `normalizeTagList`). Pure: no IO,
/// no state.
enum CustomFeedRules {
    /// `DEFAULT_CUSTOM_FEED_ICON`: the icon of a new feed, and what an unusable one becomes.
    static let defaultIcon = "activity"

    /// `feedTagsMaxCount` (web `MAX_TAGS`) for post tags, and again for profile tags.
    static let maxTags: Int = ComposeRules.specsLimit("feedTagsMaxCount") ?? 5

    /// `feedIconMaxLength`: the longest icon name.
    static let iconMaxLength: Int = ComposeRules.specsLimit("feedIconMaxLength") ?? 50

    /// Reaches that take profile tags (web `PROFILE_TAG_SUPPORTED_REACHES`; `network` is Home's name for `wot`).
    static let profileTagReaches: Set<String> = ["network", "wot", "following", "friends", "me"]

    /// Web `normalizeTagList`: v1 frozen-trim + ASCII lowercase, empty ones dropped, repeats dropped (the first stays), in order.
    static func normalizedTags(_ tags: [String]) -> [String] {
        var seen = Set<String>()
        var result: [String] = []
        for tag in tags {
            let normalized = ComposeRules.canonicalLabel(tag)
            if !normalized.isEmpty, seen.insert(normalized).inserted { result.append(normalized) }
        }
        return result
    }

    /// Web `FeedValidators.sanitizeIcon`: trimmed and lower-cased; one that is empty, over `iconMaxLength` or not
    /// lowercase kebab-case (`^[a-z0-9]+(?:-[a-z0-9]+)*$`) becomes `defaultIcon`, so a bad icon degrades instead of
    /// failing the write. A name merely unknown to iOS passes through, so a round trip does not overwrite it.
    static func sanitizeIcon(_ icon: String?) -> String {
        let normalized = (icon ?? "").trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        guard !normalized.isEmpty, normalized.unicodeScalars.count <= iconMaxLength, isKebabCase(normalized) else { return defaultIcon }
        return normalized
    }

    enum Failure: Error, Equatable, Sendable {
        case noTags
        case tooManyTags
        case profileTagsReach

        /// The web's messages (`FeedValidators.validateTagScope`).
        var message: String {
            switch self {
            case .noTags: return "At least one tag is required"
            case .tooManyTags: return "Maximum \(CustomFeedRules.maxTags) tags allowed"
            case .profileTagsReach: return "Profile tags are not supported for this feed reach"
            }
        }
    }

    /// Web `validateTagScope`: at least one post or profile tag, at most `maxTags` of each, and profile tags only under a
    /// reach that supports them. On the normalised lists, as the web checks them.
    static func validateTagScope(_ draft: CustomFeedDraft) throws(Failure) {
        let tags = normalizedTags(draft.tags)
        let domainTags = normalizedTags(draft.domainTags)
        guard !tags.isEmpty || !domainTags.isEmpty else { throw .noTags }
        guard tags.count <= maxTags, domainTags.count <= maxTags else { throw .tooManyTags }
        if !domainTags.isEmpty, !profileTagReaches.contains(draft.reach) { throw .profileTagsReach }
    }

    /// What specs gets (web `FeedNormalizer.to`): tags and profile tags nil when empty (v1 rejects `[]`), profile tags
    /// sorted, the name trimmed, the icon sanitised, and content mapped to v1 post kind names (`note`, `article`, …).
    static func specsInput(_ draft: CustomFeedDraft) -> (name: String, icon: String, tags: [String]?, domainTags: [String]?, reach: String, layout: String, sort: String, content: String?) {
        let tags = normalizedTags(draft.tags)
        // JavaScript's default `sort()` orders by UTF-16 code unit, which the web's `normalizedDomainTags.sort()` relies on.
        let domainTags = normalizedTags(draft.domainTags).sorted { $0.utf16.lexicographicallyPrecedes($1.utf16) }
        let content = draft.content.map { raw in
            PostKind(wireValue: raw)?.rawValue ?? raw
        }
        return (
            name: draft.name.trimmingCharacters(in: .whitespacesAndNewlines),
            icon: sanitizeIcon(draft.icon),
            tags: tags.isEmpty ? nil : tags,
            domainTags: domainTags.isEmpty ? nil : domainTags,
            reach: draft.reach,
            layout: draft.layout,
            sort: draft.sort,
            content: content
        )
    }

    private static func isKebabCase(_ value: String) -> Bool {
        value.range(of: "^[a-z0-9]+(?:-[a-z0-9]+)*$", options: .regularExpression) != nil
    }
}
