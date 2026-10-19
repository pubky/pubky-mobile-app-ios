import Foundation

/// `kind: long` posts store `{"title": …, "body": …}` in `content` (web `parseArticleContent`).
/// The body is markdown; inline images reference attachment slots as `![alt](attachment:n)`.
struct ArticleContent: Equatable, Sendable {
    let title: String
    let body: String
    /// Slot-0 cover rule (web `articleHasInlineSlotZero`): `attachments[0]` is the cover unless the
    /// body uses it as an inline image, in which case the article has no cover.
    let referencesSlotZero: Bool
    /// First paragraph, images stripped, for the feed card (web `remarkExtractFirstParagraph`).
    let excerpt: String

    /// What the card reads is worked out here, once per parse, not by the view on every pass.
    init(title: String, body: String) {
        self.title = title
        self.body = body
        referencesSlotZero = Self.attachmentReferences(in: body).contains(0)
        excerpt = Self.firstParagraph(of: body)
    }

    static func parse(_ raw: String) -> ArticleContent? {
        guard let data = raw.data(using: .utf8),
              let object = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let title = object["title"] as? String,
              let body = object["body"] as? String
        else { return nil }
        return ArticleContent(title: title, body: body)
    }

    /// The destination of every image in `body`, in order, as the markdown parser the reader renders with sees them:
    /// an image in a code span or fence is not one, entities in a destination are decoded, and a reference-style
    /// image arrives with its definition's URL.
    static func imageDestinations(in body: String) -> [URL] {
        // An image without alt text has no characters to carry its URL attribute, so give each an alt first.
        guard let parsed = parsedMarkdown(body.replacingOccurrences(of: "![]", with: "![i]")) else { return [] }
        return parsed.runs.compactMap { $0.imageURL }
    }

    /// `body` as full markdown, keeping what parsed if the syntax breaks off, or nil.
    static func parsedMarkdown(_ body: String) -> AttributedString? {
        let options = AttributedString.MarkdownParsingOptions(interpretedSyntax: .full, failurePolicy: .returnPartiallyParsedIfPossible)
        return try? AttributedString(markdown: body, options: options)
    }

    /// `n` of an `attachment:n` destination in its canonical form (no sign, no leading zero), else nil.
    static func attachmentSlot(of destination: URL) -> Int? {
        let text = destination.absoluteString
        guard text.hasPrefix("attachment:") else { return nil }
        let digits = text.dropFirst("attachment:".count)
        guard !digits.isEmpty, digits.allSatisfy({ $0.isASCII && $0.isNumber }), digits == "0" || !digits.hasPrefix("0") else { return nil }
        return Int(digits)
    }

    /// Attachment slots referenced by image destinations or reference-style definitions.
    static func attachmentReferences(in body: String) -> Set<Int> {
        guard body.contains("attachment:") else { return [] }
        var indexes = Set<Int>()
        let range = NSRange(body.startIndex..., in: body)
        for pattern in [inlineImagePattern, referenceDefinitionPattern] {
            for match in pattern.matches(in: body, range: range) {
                if let r = Range(match.range(at: 1), in: body), let index = Int(body[r]) { indexes.insert(index) }
            }
        }
        return indexes
    }

    private static func firstParagraph(of body: String) -> String {
        let blocks = body.components(separatedBy: "\n\n")
        for block in blocks {
            var text = block.trimmingCharacters(in: .whitespacesAndNewlines)
            text = Self.imagePattern.stringByReplacingMatches(in: text, range: NSRange(text.startIndex..., in: text), withTemplate: "")
            text = text.trimmingCharacters(in: .whitespacesAndNewlines)
            if text.isEmpty || text.hasPrefix("#") || text.hasPrefix("---") { continue }
            return text.replacingOccurrences(of: "\n", with: " ")
        }
        return ""
    }

    private static let inlineImagePattern = try! NSRegularExpression(pattern: "\\]\\(\\s*attachment:(0|[1-9][0-9]*)\\s*\\)", options: [])
    private static let referenceDefinitionPattern = try! NSRegularExpression(pattern: "^\\s*\\[[^\\]]+\\]:\\s*attachment:(0|[1-9][0-9]*)\\b", options: [.anchorsMatchLines])
    private static let imagePattern = try! NSRegularExpression(pattern: "!\\[[^\\]]*\\]\\([^)]*\\)", options: [])
}
