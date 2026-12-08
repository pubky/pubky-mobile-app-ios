import Foundation
import PubkyAppSpecsKit

/// The rules of writing an article, ported from the web app (`config/posts.ts`, `usePost.tsx`,
/// `articleInlineMedia.ts`, `hashtags.ts`): its limits, when it can be published, what stops a publish and which
/// hashtags of the body become tags. Pure: no IO, no state.
enum ArticleRules {
    // MARK: Limits

    /// Web `ARTICLE_TITLE_MAX_CHARACTER_LENGTH` (`articleTitleMaxLength`: 100 in `pubky-social-specs`).
    static let titleMaxLength: Int = ComposeRules.specsLimit("articleTitleMaxLength") ?? 100

    /// Web `ARTICLE_MAX_CHARACTER_LENGTH` (`articleBodyMaxLength`: 50 000 in `pubky-social-specs`).
    static let bodyMaxLength: Int = ComposeRules.specsLimit("articleBodyMaxLength") ?? 50_000

    /// The web's `value.length`.
    static func length(_ text: String) -> Int { text.utf16.count }

    /// Web `canSubmitPost` for an article: a title and a body that are not blank once JavaScript has trimmed them,
    /// both within their limits.
    static func canPublish(title: String, body: String) -> Bool {
        !isBlank(title) && !isBlank(body) && length(title) <= titleMaxLength && length(body) <= bodyMaxLength
    }

    /// What `String.prototype.trim` would leave empty: JavaScript trims U+FEFF and keeps U+0085, the reverse of
    /// Unicode `White_Space` for those two. It is what `articleContent` trims with, so the envelope never holds an
    /// empty title or body that this let through.
    private static func isBlank(_ text: String) -> Bool {
        text.unicodeScalars.allSatisfy { $0.value == 0xFEFF || ($0.properties.isWhitespace && $0.value != 0x85) }
    }

    // MARK: Length warning

    /// The notice under the body when it nears or passes its limit (web `updateMaxLengthWarning`).
    enum LengthWarning: Equatable, Sendable {
        case approaching, reached

        var message: String {
            switch self {
            case .approaching: return "You're approaching the maximum character limit."
            case .reached: return "You've reached the maximum character limit."
            }
        }
    }

    /// `remaining = bodyMaxLength - length(body)`: `<= 0` is `.reached`, `< 100` is `.approaching`, else nil.
    static func lengthWarning(body: String) -> LengthWarning? {
        let remaining = bodyMaxLength - length(body)
        if remaining <= 0 { return .reached }
        return remaining < 100 ? .approaching : nil
    }

    // MARK: Publish blockers

    /// Why the web refuses to publish a body (`serializeArticleBody`, then `rejectForeignInlineUris`), with its own
    /// words.
    enum Blocker: Equatable, Sendable {
        case handTypedAttachmentReference, blobURL, foreignFile

        var message: String {
            switch self {
            case .handTypedAttachmentReference:
                return "Articles cannot link files as attachment references directly. Remove them or insert the file again."
            case .blobURL:
                return "Articles cannot reference blob URLs. Insert the file through the editor instead."
            case .foreignFile:
                return "Some attachments reference files from outside this article. Remove them, or insert the files again so they upload fresh."
            }
        }
    }

    private static let blobsPath = "/pub/pubky.app/blobs/"
    private static let filesPath = "/pub/pubky.app/files/"

    /// The first reason the web would refuse to publish `body`, in the order it finds them, or nil. Only image
    /// destinations count, read from the parsed markdown (`ArticleContent.imageDestinations`): an example in a code
    /// block or an inline code span is not an image. `author` is the publisher's pubky. `keptSlots` is the edited
    /// post's attachment count: an edit may keep `attachment:n` for `n < keptSlots`, written canonically.
    static func blocker(inBody body: String, author: String, keptSlots: Int = 0) -> Blocker? {
        var referencesOwnFile = false
        for destination in ArticleContent.imageDestinations(in: body) {
            switch destination.scheme?.lowercased() {
            case "attachment":
                // `attachmentSlot` reads only the strict form (`attachment:` in lower case, no leading zero).
                if let slot = ArticleContent.attachmentSlot(of: destination), slot < keptSlots { continue }
                return .handTypedAttachmentReference
            case "blob":
                return .blobURL
            case "pubky":
                if destination.path.hasPrefix(blobsPath) { return .blobURL }
                if isFileURI(destination), destination.host?.lowercased() == author.lowercased() {
                    referencesOwnFile = true
                }
            default:
                continue
            }
        }
        // A hand-typed or blob error above wins: the web reports its serialization errors before it checks files.
        return referencesOwnFile ? .foreignFile : nil
    }

    /// A strict homeserver file URI: v1 public media (`pubky://{owner}/pub/social/v1/files/{hash}.{ext}`, validated by
    /// `pubky-social-specs`) or 0.x (`pubky://{owner}/pub/pubky.app/files/{id}`, non-empty id with no further path),
    /// matching web `parseFileUriOwner`.
    private static func isFileURI(_ url: URL) -> Bool {
        if v1MediaFilename(uri: url.absoluteString) != nil { return true }
        guard url.path.hasPrefix(filesPath) else { return false }
        let id = url.path.dropFirst(filesPath.count)
        return !id.isEmpty && !id.contains("/")
    }

    // MARK: Tags

    /// Web `extractHashtagLabelsFromMarkdown(body, isArticle: true)`: the canonical labels of the hashtags in the
    /// body's paragraph text, in order and without repeats. Headings, code (spans and fences), emphasis, link labels
    /// and image alt text never count. The title never counts: the caller passes the body only.
    static func hashtagLabels(inBody body: String) -> [String] {
        guard body.contains("#"), let parsed = ArticleContent.parsedMarkdown(body) else { return [] }
        var labels: [String] = []
        var seen = Set<String>()
        for run in parsed.runs where run.imageURL == nil && run.link == nil && run.inlinePresentationIntent == nil {
            if isHeadingOrCode(run.presentationIntent) { continue }
            for label in ComposeRules.hashtagLabels(in: String(parsed[run.range].characters)) {
                if seen.insert(ComposeRules.canonicalLabel(label)).inserted { labels.append(label) }
            }
        }
        return labels
    }

    private static func isHeadingOrCode(_ intent: PresentationIntent?) -> Bool {
        guard let intent else { return false }
        return intent.components.contains { component in
            switch component.kind {
            case .header, .codeBlock: return true
            default: return false
            }
        }
    }
}
