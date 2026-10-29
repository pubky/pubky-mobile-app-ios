import Foundation
import SwiftUI

/// In-app destinations produced by post text, carried as URLs so `Text` can make them tappable.
enum PostLink: Equatable, Sendable {
    case profile(pubky: String)
    case tag(label: String)
    case post(author: String, id: String)
    case external(URL)

    static let scheme = "pubkyapp"

    var url: URL {
        switch self {
        case .profile(let pubky):
            return URL(string: "\(Self.scheme)://profile/\(pubky)")!
        case .tag(let label):
            var components = URLComponents()
            components.scheme = Self.scheme
            components.host = "tag"
            components.queryItems = [URLQueryItem(name: "label", value: label)]
            return components.url!
        case .post(let author, let id):
            return URL(string: "\(Self.scheme)://post/\(author)/\(id)")!
        case .external(let url):
            return url
        }
    }

    /// `nil` for anything the app does not follow: only `pubkyapp:` routes and web URLs are links.
    init?(url: URL) {
        guard url.scheme?.lowercased() == Self.scheme else {
            guard url.isWebURL else { return nil }
            self = .external(url)
            return
        }
        let components = URLComponents(url: url, resolvingAgainstBaseURL: false)
        switch url.host {
        case "profile":
            let pubky = url.path.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
            guard !pubky.isEmpty else { return nil }
            self = .profile(pubky: pubky)
        case "tag":
            guard let label = components?.queryItems?.first(where: { $0.name == "label" })?.value, !label.isEmpty else { return nil }
            self = .tag(label: label)
        case "post":
            let parts = url.path.split(separator: "/").map(String.init)
            guard parts.count == 2 else { return nil }
            self = .post(author: parts[0], id: parts[1])
        default:
            return nil
        }
    }
}

/// Marks the run of a `pk:`/`pubky` mention with the mentioned pubky, so its text can become the user's name once that
/// is known (`MentionNames`). An in-app profile URL is shown with the same text and link, so only this tells them apart.
enum MentionAttribute: AttributedStringKey {
    typealias Value = String
    static let name = "PubkyApp.mention"
}

/// Turns post content into an `AttributedString` the way the web app's `PostText` does:
/// inline markdown (bold, italic, code, strikethrough), hashtags → tag feeds, `pk:`/`pubky`
/// mentions → profiles, bare URLs → external links shown as their host ("compact URLs").
/// Markdown links (`[text](url)`) are not honoured, matching `remarkDisallowMarkdownLinks`; the
/// URL is kept visible so it still gets linkified.
enum PostContentParser {
    /// `#tag` preceded by start or whitespace; the label stops at the tag-invalid characters
    /// (`,`, `:`, whitespace), per pubky-app-specs `tagInvalidChars`.
    static let hashtagPattern = try! NSRegularExpression(pattern: "(^|\\s)(#[a-zA-Z0-9][^,:\\s]*)", options: [])
    /// `pk:` or `pubky` followed by exactly 52 z-base32 characters (web `PUBKY_IDENTIFIER_WITH_PREFIX_SOURCE`).
    static let mentionPattern = try! NSRegularExpression(pattern: "(^|\\s)((?:pk:|pubky)[a-z0-9]{52})", options: [])
    private static let markdownLinkPattern = try! NSRegularExpression(pattern: "\\[([^\\]]*)\\]\\(([^()\\s]*(?:\\([^()]*\\)[^()\\s]*)*)\\)", options: [])
    /// `example.com`, `https://example.com/a`, `www.example.com:8080`: one token, no spaces, ending in a
    /// letters-only TLD (so `v2.0` and `e.g.` are not addresses). Group 1 is the host.
    private static let addressPattern = try! NSRegularExpression(pattern: "^(?:[a-z][a-z0-9+.-]*://)?(?:[^/?#@\\s]*@)?((?:[\\p{L}\\p{N}-]+\\.)+\\p{L}{2,})(?::\\d+)?(?:[/?#]\\S*)?$", options: [.caseInsensitive])
    private static let detector = try! NSDataDetector(types: NSTextCheckingResult.CheckingType.link.rawValue)

    static func attributedString(for content: String, resolver: InAppLinkResolver = .production) -> AttributedString {
        enrich(parseInline(content), resolver: resolver, allowMarkdownLinks: false)
    }

    /// Labels (as typed, without `#`) of the hashtags `attributedString(for:)` turns into tag links, in
    /// order of appearance and with repeats. The composer derives a post's tags from this so every tag
    /// written has a visible hashtag behind it: same markdown pass, same runs, same tokenizer, and inline
    /// code, autolinked URLs and in-app links (`pubky.app/search?tags=`) never count.
    static func hashtagLabels(in content: String, resolver: InAppLinkResolver = .production) -> [String] {
        let base = parseInline(content)
        var labels: [String] = []
        for run in base.runs where run.link == nil && !isCode(run) {
            let text = String(base[run.range].characters)
            for token in tokens(in: text, resolver: resolver, hashtags: true) where token.isHashtag {
                labels.append(String(text[token.range].dropFirst()))
            }
        }
        return labels
    }

    /// Adds links, hashtags, mentions and in-app routing to already-parsed markdown text.
    /// With `allowMarkdownLinks` (articles) `[text](url)` runs keep their text and are routed in-app
    /// when the URL is a Pubky one; otherwise they are expected to have been neutralised upstream.
    /// Only web and Pubky URLs stay links. A run linking anything else (`pubkyauth:`, `tel:`, a
    /// schemeless target) is plain text, and in articles its destination is spelled out after it.
    static func enrich(_ base: AttributedString, resolver: InAppLinkResolver, allowMarkdownLinks: Bool) -> AttributedString {
        var result = AttributedString()
        for run in base.runs {
            let slice = AttributedString(base[run.range])
            if let link = run.link {
                let text = String(slice.characters)
                let target = Self.target(for: link, resolver: resolver)
                if Self.isBareURLText(text, for: link) {
                    guard let target else {
                        result.append(Self.unlinked(slice))
                        continue
                    }
                    // The markdown parser autolinks bare URLs; show those compacted like our own matches.
                    var compact = AttributedString(resolver.label(for: target, original: link))
                    compact.link = target.url
                    result.append(compact)
                } else if allowMarkdownLinks {
                    guard let target else {
                        // Nothing hidden: the text as written, then where it pointed.
                        result.append(Self.unlinked(slice))
                        result.append(Self.annotation(link.absoluteString))
                        continue
                    }
                    var routed = slice
                    routed.link = target.url
                    result.append(routed)
                    if case .external = target, let host = Self.disguisedHost(text: text, destination: link) {
                        result.append(Self.annotation(host))
                    }
                } else {
                    result.append(target == nil ? Self.unlinked(slice) : slice)
                }
                continue
            }
            // Code is literal: `#tag` inside backticks is not a hashtag (web `remarkHashtags` only visits text).
            result.append(linkify(slice, resolver: resolver, hashtags: !isCode(run)))
        }
        return result
    }

    /// The first external URL in the content, for the link preview card. In-app links are skipped:
    /// they navigate instead (the web renders a post preview card for those; a follow-up here).
    static func firstExternalURL(in content: String, resolver: InAppLinkResolver = .production) -> URL? {
        let text = neutralizeMarkdownLinks(content)
        let matches = detector.matches(in: text, range: NSRange(text.startIndex..., in: text))
        for match in matches {
            guard let url = match.url, url.isWebURL else { continue }
            if resolver.resolve(url) != nil { continue }
            return url
        }
        return nil
    }

    /// Host shown in place of a raw URL, e.g. `github.com` for `https://www.github.com/pubky`.
    static func compactLabel(for url: URL) -> String {
        guard var host = url.host?.lowercased(), !host.isEmpty else { return url.absoluteString }
        if host.hasPrefix("www.") { host.removeFirst(4) }
        return host
    }

    /// Whether a linked run is the URL itself (autolinked bare URL, possibly without its scheme) as
    /// opposed to `[text](url)` with its own label.
    private static func isBareURLText(_ text: String, for link: URL) -> Bool {
        let url = link.absoluteString
        return text == url || url == "http://" + text || url == "https://" + text || url == text + "/"
    }

    /// The real host to spell out after link text that reads like a different address, so a familiar
    /// label cannot hide where the link goes: `[paypal.com](https://evil.example)` shows `evil.example`.
    /// `nil` when the text is not an address (`docs`, `read more`) or names the destination's own host.
    static func disguisedHost(text: String, destination: URL) -> String? {
        guard let destinationHost = destination.host, !destinationHost.isEmpty,
              let shownHost = addressHost(in: text),
              canonicalHost(shownHost) != canonicalHost(destinationHost)
        else { return nil }
        return compactLabel(for: destination)
    }

    /// The host of link text that is itself a URL or a bare domain (`example.com`, `https://example.com/a`).
    private static func addressHost(in text: String) -> String? {
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, trimmed.utf16.count <= 300,
              let match = addressPattern.firstMatch(in: trimmed, range: NSRange(trimmed.startIndex..., in: trimmed)),
              let range = Range(match.range(at: 1), in: trimmed)
        else { return nil }
        return String(trimmed[range]).lowercased()
    }

    private static func canonicalHost(_ host: String) -> String {
        var host = host.lowercased()
        if host.hasSuffix(".") { host.removeLast() }
        if host.hasPrefix("www.") { host.removeFirst(4) }
        return host
    }

    /// Text shown after a link (or in place of one) that says where it really points: muted, never tappable.
    private static func annotation(_ text: String) -> AttributedString {
        var note = AttributedString(" (\(text))")
        note.foregroundColor = Color.baseMutedForeground
        return note
    }

    /// Where a link found in author-written text may lead: a Pubky screen, the web, or nowhere.
    private static func target(for url: URL, resolver: InAppLinkResolver) -> PostLink? {
        if let inApp = resolver.resolve(url) { return inApp }
        return url.isWebURL ? .external(url) : nil
    }

    private static func unlinked(_ slice: AttributedString) -> AttributedString {
        var plain = slice
        plain.link = nil
        return plain
    }

    /// The pubkys the mentions in `text` name, in order of appearance, each once.
    static func mentionedPubkys(in text: AttributedString) -> [String] {
        var seen: Set<String> = []
        var pubkys: [String] = []
        for run in text.runs {
            guard let pubky = run[MentionAttribute.self], seen.insert(pubky).inserted else { continue }
            pubkys.append(pubky)
        }
        return pubkys
    }

    /// `text` with each mention whose pubky has a name in `names` shown as `@name` (web `PostMentions`), its link and
    /// styling kept. The others keep the short pubky, as the web does while a profile loads or when it has no name.
    static func applyingMentionNames(_ text: AttributedString, _ names: [String: String]) -> AttributedString {
        var result = AttributedString()
        for run in text.runs {
            if let pubky = run[MentionAttribute.self], let name = names[pubky] {
                result.append(AttributedString("@" + name, attributes: run.attributes))
            } else {
                result.append(AttributedString(text[run.range]))
            }
        }
        return result
    }

    /// `pubky://3jubj…4rjo/pub/loopky/decks/…` for URIs that point at other Pubky apps.
    static func compactPubkyURI(_ url: URL) -> String {
        guard let host = url.host else { return url.absoluteString }
        return "pubky://" + host.shortPubky + url.path
    }

    // MARK: Internals

    private static func neutralizeMarkdownLinks(_ content: String) -> String {
        markdownLinkPattern.stringByReplacingMatches(in: content, range: NSRange(content.startIndex..., in: content), withTemplate: "$1 ($2)")
    }

    /// Inline markdown with links neutralised, before any linkifying.
    private static func parseInline(_ content: String) -> AttributedString {
        let prepared = neutralizeMarkdownLinks(content)
        if let parsed = try? AttributedString(markdown: prepared, options: .init(interpretedSyntax: .inlineOnlyPreservingWhitespace, failurePolicy: .returnPartiallyParsedIfPossible)) {
            return parsed
        }
        return AttributedString(prepared)
    }

    private static func isCode(_ run: AttributedString.Runs.Run) -> Bool {
        run.inlinePresentationIntent?.contains(.code) == true
    }

    private struct Token {
        let range: Range<String.Index>
        let display: String
        /// `nil` for display-only rewrites (a raw `pubky://` URI to another app, shown compact).
        let link: PostLink?
        var isHashtag = false
        /// The pubky a mention names; `nil` for every other token.
        var mention: String?
    }

    private static func linkify(_ slice: AttributedString, resolver: InAppLinkResolver, hashtags: Bool) -> AttributedString {
        let text = String(slice.characters)
        guard !text.isEmpty else { return slice }
        let kept = tokens(in: text, resolver: resolver, hashtags: hashtags)
        guard !kept.isEmpty else { return slice }

        var result = AttributedString()
        var cursor = text.startIndex
        for token in kept {
            if cursor < token.range.lowerBound {
                result.append(attributedSubstring(of: slice, text: text, range: cursor..<token.range.lowerBound))
            }
            var linked = AttributedString(token.display)
            if let link = token.link { linked.link = link.url }
            if let mention = token.mention { linked[MentionAttribute.self] = mention }
            result.append(linked)
            cursor = token.range.upperBound
        }
        if cursor < text.endIndex {
            result.append(attributedSubstring(of: slice, text: text, range: cursor..<text.endIndex))
        }
        return result
    }

    /// The URL, `pubky://`, mention and (when `hashtags`) hashtag tokens of a text run, earliest first
    /// with overlaps dropped: the one place that decides what a run links.
    private static func tokens(in text: String, resolver: InAppLinkResolver, hashtags: Bool) -> [Token] {
        let nsRange = NSRange(text.startIndex..., in: text)
        var tokens: [Token] = []

        for match in detector.matches(in: text, range: nsRange) {
            guard let range = Range(match.range, in: text), let url = match.url, url.isWebURL else { continue }
            let target = resolver.resolve(url) ?? .external(url)
            tokens.append(Token(range: range, display: resolver.label(for: target, original: url), link: target))
        }
        for match in InAppLinkResolver.pubkyURIPattern.matches(in: text, range: nsRange) {
            guard let range = Range(match.range, in: text), let url = URL(string: String(text[range])) else { continue }
            if let target = resolver.resolve(url) {
                tokens.append(Token(range: range, display: resolver.label(for: target, original: url), link: target))
            } else {
                tokens.append(Token(range: range, display: compactPubkyURI(url), link: nil))
            }
        }
        for match in mentionPattern.matches(in: text, range: nsRange) {
            guard let range = Range(match.range(at: 2), in: text) else { continue }
            let mention = String(text[range])
            let pubky = mention.hasPrefix("pk:") ? String(mention.dropFirst(3)) : String(mention.dropFirst(5))
            tokens.append(Token(range: range, display: "@" + pubky.shortPubky, link: .profile(pubky: pubky), mention: pubky))
        }
        if hashtags {
            for match in hashtagPattern.matches(in: text, range: nsRange) {
                guard let range = Range(match.range(at: 2), in: text) else { continue }
                let label = String(text[range].dropFirst())
                tokens.append(Token(range: range, display: String(text[range]), link: .tag(label: label), isHashtag: true))
            }
        }

        // Earliest first; drop overlaps (a URL containing '#' wins over a hashtag inside it).
        tokens.sort { $0.range.lowerBound < $1.range.lowerBound }
        var kept: [Token] = []
        for token in tokens {
            if let last = kept.last, token.range.lowerBound < last.range.upperBound { continue }
            kept.append(token)
        }
        return kept
    }

    /// Slices `slice` (which has uniform attributes) by a `String.Index` range of its characters.
    private static func attributedSubstring(of slice: AttributedString, text: String, range: Range<String.Index>) -> AttributedString {
        let startOffset = text.distance(from: text.startIndex, to: range.lowerBound)
        let length = text.distance(from: range.lowerBound, to: range.upperBound)
        let start = slice.characters.index(slice.startIndex, offsetBy: startOffset)
        let end = slice.characters.index(start, offsetBy: length)
        return AttributedString(slice[start..<end])
    }
}
