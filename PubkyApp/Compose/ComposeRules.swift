import Foundation
import PubkyAppSpecsKit

/// The kind of a post, as social v1 (`pubky-social-specs`) stores it in `kind`. An article is never inferred: the
/// article composer sets it. `init?(wireValue:)` also accepts legacy 0.x `"short"` / `"long"` spellings.
enum PostKind: String, Equatable, Sendable {
    case note
    /// An article; never inferred, the article composer sets it.
    case article
    case link
    case video
    /// An image attachment and no link in the text.
    case image
    /// Attachments, none of them an image or a video, and no link in the text.
    case file
    /// A collection: its content is the JSON envelope of `CollectionRules`, never inferred from text.
    case collection

    static let short: PostKind = .note
    static let long: PostKind = .article

    /// Accepts both v1 (`note`, `article`) and legacy 0.x (`short`, `long`) wire values.
    init?(wireValue: String) {
        switch wireValue.lowercased() {
        case "short", "note": self = .note
        case "long", "article": self = .article
        default: self.init(rawValue: wireValue.lowercased())
        }
    }
}

/// The rules of writing a post, ported from the web app (`post.kind.ts`, `videoUrl.ts`, `hashtags.ts`,
/// `utils.ts`): what counts as a character, which kind a text infers, which hashtags become tags and how
/// they merge with the explicit ones. Pure: no IO, no state.
enum ComposeRules {
    // MARK: Limits

    /// `postNoteContentMaxLength` from `pubky-social-specs` (2000 today), read once so a specs bump follows.
    /// Also the limit of `link` and `video` posts.
    static let postMaxLength: Int = specsLimit("postNoteContentMaxLength") ?? specsLimit("postShortContentMaxLength") ?? 2000

    /// `articleContentMaxLength` / `postLongContentMaxLength`: the most an article's whole `content` JSON may hold (50 000 today).
    static let articleContentMaxLength: Int = specsLimit("articleContentMaxLength") ?? specsLimit("postLongContentMaxLength") ?? 50_000

    /// `feedTagsMaxCount` (web `POST_MAX_TAGS`): explicit plus hashtag-derived tags on one post.
    static let maxTags: Int = specsLimit("feedTagsMaxCount") ?? 5

    /// `tagLabelMaxLength` (web `TAG_MAX_LENGTH`): the longest tag label, in the same characters as content.
    static let tagMaxLength: Int = specsLimit("tagLabelMaxLength") ?? 20

    /// `postAttachmentsMaxCount` (web `POST_ATTACHMENT_MAX_FILES`): files on one post.
    static let maxAttachments: Int = specsLimit("postAttachmentsMaxCount") ?? 10

    /// What the composer counts and stops at (web `getEnforcedCharacterCount`, the measure of the textarea's
    /// `maxLength`): JavaScript `.length`, so UTF-16 units of the text as typed, leading and trailing spaces included.
    /// An emoji is 2, a family emoji 8. Never lower than `specsCharacterCount`, so a post within the limit is one specs
    /// accepts.
    static func length(_ text: String) -> Int { text.utf16.count }

    /// What of `replacement` lands when it replaces `range` (UTF-16) of `text` in a field that holds at most `limit`
    /// units, the way a browser field with `maxLength` lets an insertion land: all of it when it fits, else its longest
    /// start that fits (a paste that would run over lands the part that fits; a keystroke at the limit lands nothing).
    /// Unlike a browser, which only keeps a surrogate pair whole, the cut falls between characters (grapheme
    /// clusters): an emoji with its skin tone, or a letter with its accent, lands whole or not at all. A deletion
    /// always lands, over the limit too. Nil: nothing of a non-empty `replacement` fits, and the edit is refused
    /// whole (a selection it would have replaced stays).
    static func fittingReplacement(_ replacement: String, for range: NSRange, in text: String, limit: Int) -> String? {
        let room = limit - (length(text) - range.length)
        if replacement.isEmpty || length(replacement) <= room { return replacement }
        var fitted = ""
        var used = 0
        for character in replacement {
            let units = character.utf16.count
            guard used + units <= room else { break }
            fitted.append(character)
            used += units
        }
        return fitted.isEmpty ? nil : fitted
    }

    /// Characters as specs counts them, what the write path validates with (`PostWriteService`): Rust
    /// `content.trim().chars().count()`, i.e. Unicode scalars of the trimmed text. Not `String.count` (grapheme
    /// clusters: a family emoji is 1, specs counts 5) and not UTF-16, which the composer counts (`length`).
    /// Trimming uses the Unicode `White_Space` property, the set of Rust's `char::is_whitespace`.
    static func specsCharacterCount(_ text: String) -> Int {
        let scalars = text.unicodeScalars
        guard let first = scalars.firstIndex(where: { !$0.properties.isWhitespace }),
              let last = scalars.lastIndex(where: { !$0.properties.isWhitespace })
        else { return 0 }
        return scalars.distance(from: first, to: last) + 1
    }

    // MARK: Kind (web `inferContentKind`)

    /// Web `inferContentKind`, first match wins: a video URL in the text → `video`, any other URL → `link`; then the
    /// attachments' MIME types: any `video/*` → `video`, any `image/*` → `image`, any other → `file`; else `short`.
    static func inferKind(_ content: String, attachmentContentTypes: [String] = []) -> PostKind {
        if let url = firstLink(in: content) {
            return isVideoURL(url) ? .video : .link
        }
        if attachmentContentTypes.contains(where: { $0.hasPrefix("video/") }) { return .video }
        if attachmentContentTypes.contains(where: { $0.hasPrefix("image/") }) { return .image }
        return attachmentContentTypes.isEmpty ? .short : .file
    }

    /// The first link in `content` as typed (no scheme added), or nil. Ignores `[text](url)` (web strips
    /// them first), anything that is not http(s) (linkify-it is told to drop `mailto:` and `ftp:`, and knows
    /// no other schemes) and text the renderer shows as a hashtag or mention (`#foo.com` is a tag).
    /// Bare domains (`example.com`) count, like linkify-it's `fuzzyLink`.
    static func firstLink(in content: String) -> String? {
        let text = markdownLinkPattern.stringByReplacingMatches(in: content, range: NSRange(content.startIndex..., in: content), withTemplate: "<stripped-link>")
        let whole = NSRange(text.startIndex..., in: text)
        let claimed = (PostContentParser.hashtagPattern.matches(in: text, range: whole) + PostContentParser.mentionPattern.matches(in: text, range: whole))
            .map { $0.range(at: 2) }
        for match in linkDetector.matches(in: text, range: whole) {
            guard let range = Range(match.range, in: text), let scheme = match.url?.scheme?.lowercased(), scheme == "http" || scheme == "https" else { continue }
            if claimed.contains(where: { NSIntersectionRange($0, match.range).length > 0 }) { continue }
            return String(text[range])
        }
        return nil
    }

    /// Web `isVideoUrl`: a YouTube or Vimeo URL that carries a video id (a channel or profile page stays a
    /// link), or a direct video file. `value` may lack its scheme.
    static func isVideoURL(_ value: String) -> Bool {
        let trimmed = value.trimmingCharacters(in: .whitespacesAndNewlines)
        let whole = NSRange(trimmed.startIndex..., in: trimmed)
        guard let parts = urlPartsPattern.firstMatch(in: trimmed, range: whole) else { return false }
        func group(_ index: Int) -> String? { Range(parts.range(at: index), in: trimmed).map { String(trimmed[$0]) } }
        if let scheme = group(1)?.lowercased(), scheme != "http", scheme != "https" { return false }
        guard let host = group(2)?.lowercased(), !host.isEmpty else { return false }

        if youtubeDomains.contains(host) {
            return youtubePatterns.contains { $0.firstMatch(in: trimmed, range: whole) != nil }
        }
        if vimeoDomains.contains(host) {
            return vimeoPatterns.contains { $0.firstMatch(in: trimmed, range: whole) != nil }
        }
        let path = (group(3) ?? "").lowercased()
        return videoExtensions.contains { path.hasSuffix($0) }
    }

    /// Web `extractYouTubeVideoId`: the 11-character id of a YouTube link, as written (ids are case-sensitive), or
    /// nil when `value` is not a YouTube video URL. The host must be YouTube's, so `notyoutube.com/watch?v=…` is not.
    static func youTubeVideoID(_ value: String) -> String? {
        let trimmed = value.trimmingCharacters(in: .whitespacesAndNewlines)
        let whole = NSRange(trimmed.startIndex..., in: trimmed)
        guard let parts = urlPartsPattern.firstMatch(in: trimmed, range: whole),
              let host = Range(parts.range(at: 2), in: trimmed).map({ trimmed[$0].lowercased() }),
              youtubeDomains.contains(host)
        else { return nil }
        for pattern in youtubePatterns {
            guard let match = pattern.firstMatch(in: trimmed, range: whole), let id = Range(match.range(at: 1), in: trimmed) else { continue }
            return String(trimmed[id])
        }
        return nil
    }

    // MARK: Tags (web `hashtags.ts`)

    /// Canonical labels of the hashtags the renderer shows as tappable, in order of first appearance and
    /// without duplicates. Extraction is `PostContentParser`'s own tokenizer (inline code, autolinked URLs
    /// and in-app links are skipped), so a tag written always has a visible hashtag behind it and vice
    /// versa. Labels specs would reject (over 20 characters, banned characters) stay plain hashtags.
    /// Canonical is specs' own `trim().lowercased()`, the form stored and indexed.
    static func hashtagLabels(in content: String) -> [String] {
        var seen = Set<String>()
        var labels: [String] = []
        for raw in PostContentParser.hashtagLabels(in: content) {
            guard let label = SocialWriteService.sanitizedLabel(raw), seen.insert(label).inserted else { continue }
            labels.append(label)
        }
        return labels
    }

    /// Web `mergeTagLabels`: the explicit labels first (the user's own choice, never dropped), then the
    /// extracted ones until `max` labels, deduplicated case-insensitively (`trim().lowercased()`).
    static func mergeTagLabels(explicit: [String], extracted: [String], max: Int) -> [String] {
        var merged: [String] = []
        var seen = Set<String>()
        for label in explicit where seen.insert(canonicalLabel(label)).inserted {
            merged.append(label)
        }
        for label in extracted {
            if merged.count >= max { break }
            if seen.insert(canonicalLabel(label)).inserted { merged.append(label) }
        }
        return merged
    }

    /// Web `canonicalizeTagLabel` (v1 frozen-trim + ASCII lowercase via `pubky-social-specs`).
    static func canonicalLabel(_ label: String) -> String {
        v1SanitizeTagLabel(label: label)
    }

    // MARK: Internals

    /// A positive limit from `pubky-social-specs` `v1ValidationLimitsJson` (falling back to 0.x `validationLimitsJson`),
    /// nil when absent. Also read by `ProfileFormRules` and `CollectionRules`.
    static func specsLimit(_ key: String) -> Int? {
        for raw in [v1ValidationLimitsJson(), validationLimitsJson()] {
            if let data = raw.data(using: .utf8),
               let limits = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
               let value = limits[key] as? Int, value > 0 {
                return value
            }
        }
        return nil
    }

    private static func regex(_ pattern: String, caseInsensitive: Bool = false) -> NSRegularExpression {
        // Literal patterns below; a typo fails the first test run.
        try! NSRegularExpression(pattern: pattern, options: caseInsensitive ? [.caseInsensitive] : [])
    }

    private static let linkDetector = try! NSDataDetector(types: NSTextCheckingResult.CheckingType.link.rawValue)
    /// Web `stripMarkdownLinks`.
    private static let markdownLinkPattern = regex("\\[([^\\]]*)\\]\\(([^()]*(?:\\([^()]*\\)[^()]*)*)\\)")

    /// scheme (optional), host, path of a URL. Hosts are matched here rather than through `URL`, which is
    /// stricter than the WHATWG parser the web uses.
    private static let urlPartsPattern = regex("^(?:([a-z][a-z0-9+.-]*)://)?(?:[^/?#@]*@)?([^/?#:]*)(?::\\d*)?([^?#]*)", caseInsensitive: true)

    /// Web `YOUTUBE_DOMAINS` and `VIMEO_DOMAINS`.
    private static let youtubeDomains: Set<String> = ["youtube.com", "www.youtube.com", "youtu.be", "m.youtube.com", "music.youtube.com", "www.youtube-nocookie.com", "youtube-nocookie.com"]
    private static let vimeoDomains: Set<String> = ["vimeo.com", "www.vimeo.com", "player.vimeo.com"]
    private static let videoExtensions = [".mp4", ".webm", ".mov", ".m4v", ".ogv"]

    /// Web `extractYouTubeVideoId`: an id is exactly 11 characters of `[a-zA-Z0-9_-]`. The web lower-cases
    /// the URL for the domain part; matching case-insensitively is the same, the id class already has both cases.
    private static let youtubePatterns: [NSRegularExpression] = [
        "youtube\\.com/watch\\?v=([a-zA-Z0-9_-]{11})(?:[&#\\s]|$)",
        "youtu\\.be/([a-zA-Z0-9_-]{11})(?:[?&#\\s]|$)",
        "youtube(?:-nocookie)?\\.com/embed/([a-zA-Z0-9_-]{11})(?:[?&#\\s]|$)",
        "youtube\\.com/shorts/([a-zA-Z0-9_-]{11})(?:[?&#\\s]|$)",
        "youtube\\.com/live/([a-zA-Z0-9_-]{11})(?:[?&#\\s]|$)",
        "music\\.youtube\\.com/watch\\?v=([a-zA-Z0-9_-]{11})(?:[&#\\s]|$)",
        "youtube\\.com/v/([a-zA-Z0-9_-]{11})(?:[?&#\\s]|$)",
    ].map { regex($0, caseInsensitive: true) }

    /// Web `extractVimeoVideoId`: numeric ids only; the first three forms are case-sensitive on the host, like the web.
    private static let vimeoPatterns: [NSRegularExpression] = [
        regex("vimeo\\.com/([0-9]+)(?:[?#\\s]|$)"),
        regex("player\\.vimeo\\.com/video/([0-9]+)(?:[?#\\s]|$)"),
        regex("vimeo\\.com/channels/([a-z0-9_-]{1,100})/([0-9]+)(?:[?#\\s]|$)", caseInsensitive: true),
        regex("vimeo\\.com/groups/([a-z0-9_-]{1,100})/videos/([0-9]+)(?:[?#\\s]|$)", caseInsensitive: true),
        regex("vimeo\\.com/album/([0-9]+)/video/([0-9]+)(?:[?#\\s]|$)"),
    ]
}
