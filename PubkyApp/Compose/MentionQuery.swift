import Foundation

/// The mention the caret sits in, reduced to what a search needs (web `ExtractedMentionQuery`).
/// Offsets are UTF-16, what `UITextView.selectedRange` uses.
struct MentionQuery: Equatable, Sendable {
    enum Kind: Equatable, Sendable {
        /// `@John Carvalho`: a display-name prefix for `v0/search/users/by_name`.
        case name(String)
        /// `pubkyabc` or `pk:abc`: an id prefix for `v0/search/users/by_id`.
        case id(String)
    }

    /// The pattern `range` covers. An id pattern wins over an `@` run in the same tail, like the web.
    let kind: Kind
    /// What a selection writes over: the `@`, `pk:` or `pubky` prefix through the caret.
    let range: NSRange
    /// A name search that runs alongside an `.id` one. A name run keeps growing over spaces, so
    /// `@john pubkyabc` is both a name prefix and an id prefix, and the web searches both and
    /// merges the ids.
    let alsoName: String?

    init(kind: Kind, range: NSRange, alsoName: String? = nil) {
        self.kind = kind
        self.range = range
        self.alsoName = alsoName
    }

    /// The prefix for the name search, when one applies.
    var nameQuery: String? {
        if case .name(let name) = kind { return name }
        return alsoName
    }

    /// The prefix for the id search, when one applies.
    var idQuery: String? {
        if case .id(let id) = kind { return id }
        return nil
    }
}

/// Mention detection and insertion, a port of the web's `useMentionAutocomplete` utilities
/// (`src/hooks/useMentionAutocomplete/`). Pure: every offset is a UTF-16 offset into `text`.
enum MentionRules {
    /// Web `MENTION_DEBOUNCE_MS`.
    static let debounce: Duration = .milliseconds(250)
    /// Web `MENTION_USER_LIMIT`.
    static let userLimit = 10
    /// Web `MIN_USERNAME_SEARCH_LENGTH`: characters after `@` once trimmed.
    static let minNameLength = 2
    /// Web `MIN_USER_ID_SEARCH_LENGTH`: characters after `pk:` / `pubky`.
    static let minIDLength = 3
    /// Web `COMPLETE_PUBKY_LENGTH`.
    static let completeIDLength = 52

    /// Both queries the text at the caret can hold, plus the pattern a selection writes over.
    /// The range can exist while both queries are nil: a pattern too short to search on still
    /// counts, there is nothing else a selection could complete (web `extractMentionQuery`).
    struct Extraction: Equatable, Sendable {
        var name: String?
        var id: String?
        var range: NSRange?
    }

    /// Web `AT_MENTION_PATTERN`: letters, marks, numbers, symbols, emoji parts, joiners and
    /// `._'’-`, with single spaces allowed between runs so a display name of several words is one
    /// query (#1638). A newline or sentence punctuation ends it, and a bare `@ ` is not one.
    /// `\z`, not `$`: ICU's `$` also matches before a final newline and the web's does not.
    private static let atPattern = try! NSRegularExpression(
        pattern: "@(?:[\\p{L}\\p{M}\\p{N}\\p{S}\\p{Emoji_Component}\\p{Join_Control}._'’-]+(?:[ ][\\p{L}\\p{M}\\p{N}\\p{S}\\p{Emoji_Component}\\p{Join_Control}._'’-]*)*)?\\z"
    )

    /// Web `PUBKY_MENTION_PATTERN`: `pk:` (legacy) or `pubky` not followed by `:`, then the id typed so far.
    private static let idPattern = try! NSRegularExpression(pattern: "(?:pk:|pubky(?!:))[^\\s]*\\z")

    private static let legacyIDPrefix = "pk:"
    private static let idPrefix = "pubky"

    /// Web `extractMentionQuery`. Only the text before the caret can hold the pattern being typed,
    /// so a mention completes wherever the caret is (#1959). A caret outside the text is clamped.
    static func extract(in text: String, caret: Int) -> Extraction {
        let source = text as NSString
        let caretIndex = clampCaret(caret, in: source)
        let beforeCaret = source.substring(to: caretIndex)
        let before = beforeCaret as NSString
        let whole = NSRange(location: 0, length: caretIndex)

        var extraction = Extraction()
        let atMatch = atPattern.firstMatch(in: beforeCaret, range: whole)?.range
        let idMatch = idPattern.firstMatch(in: beforeCaret, range: whole)?.range

        if let atMatch {
            // The pattern keeps the space the caret sits in; only the edges are trimmed so the
            // internal spaces still match names in the Nexus index.
            let typed = before.substring(with: NSRange(location: atMatch.location + 1, length: atMatch.length - 1))
                .trimmingCharacters(in: .whitespacesAndNewlines)
            if typed.utf16.count >= minNameLength { extraction.name = typed }
        }

        if let idMatch {
            let matched = before.substring(with: idMatch)
            let prefixLength = matched.utf16.starts(with: legacyIDPrefix.utf16) ? legacyIDPrefix.utf16.count : idPrefix.utf16.count
            let typed = (matched as NSString).substring(from: prefixLength)
            if !isCompleteID(typed), typed.utf16.count >= minIDLength { extraction.id = typed }
        }

        // An id pattern wins over an `@` in the same tail, even one too short to search on.
        extraction.range = idMatch ?? atMatch
        return extraction
    }

    /// The query to search for, or nil when the caret is not in a searchable mention.
    static func query(in text: String, caret: Int) -> MentionQuery? {
        let extraction = extract(in: text, caret: caret)
        guard let range = extraction.range else { return nil }
        if let id = extraction.id {
            return MentionQuery(kind: .id(id), range: range, alsoName: extraction.name)
        }
        if let name = extraction.name {
            return MentionQuery(kind: .name(name), range: range)
        }
        return nil
    }

    /// Web `getContentWithMention`: `pubky<id> ` written over `range`, keeping the text after it.
    /// Without a usable range (nothing to complete, or a stale one) the mention is written at the
    /// caret. The web always puts a space before it there; this only does when the text before the
    /// caret does not already end in whitespace, so `Hello ` does not become `Hello  pubky…`.
    /// Returns the new text and the caret just after the mention (UTF-16).
    static func insert(userID: String, into text: String, replacing range: NSRange?, caret: Int) -> (text: String, caret: Int) {
        let source = text as NSString
        let mention = "\(idPrefix)\(userID) "

        if let range, range.location != NSNotFound, range.location >= 0, range.length >= 0, NSMaxRange(range) <= source.length {
            return (source.replacingCharacters(in: range, with: mention), range.location + mention.utf16.count)
        }

        let caretIndex = clampCaret(caret, in: source)
        let needsSpace = caretIndex > 0 && !isWhitespace(source.character(at: caretIndex - 1))
        let inserted = needsSpace ? " \(mention)" : mention
        let result = source.replacingCharacters(in: NSRange(location: caretIndex, length: 0), with: inserted)
        return (result, caretIndex + inserted.utf16.count)
    }

    /// Completes the mention the caret sits in with `userID`: `extract`, then `insert` over the
    /// range it found, which is what the web's `getContentWithMention` does in one call. The range
    /// is taken from `text` itself, so it can never be stale.
    static func complete(userID: String, in text: String, caret: Int) -> (text: String, caret: Int) {
        insert(userID: userID, into: text, replacing: extract(in: text, caret: caret).range, caret: caret)
    }

    /// Web `isNameQueryWithinEmptyPrefix`. Nexus searches the lowercased byte interval
    /// `[prefix, prefix + '~')`, so once a name prefix returned nothing, extending it with an ASCII
    /// character below `~` cannot return anything either. A Unicode extension can leave that
    /// interval (`rocket` can be empty while `rocket🚀` matches), so a plain prefix test is not enough.
    static func isNameQueryWithinEmptyPrefix(_ query: String, emptyQuery: String) -> Bool {
        let prefix = Array(query.lowercased().utf16)
        let emptyPrefix = Array(emptyQuery.lowercased().utf16)
        guard prefix.starts(with: emptyPrefix) else { return false }
        return prefix.count == emptyPrefix.count || prefix[emptyPrefix.count] < tilde
    }

    /// Whether `current` is the previous input with more typed at the caret: the same typing
    /// attempt, so an empty name result still holds. Backspacing, replacing text, moving the caret
    /// back or starting another `@` is a new attempt (web hook `isSameAttempt`).
    static func continuesAttempt(from previous: (text: String, caret: Int), to current: (text: String, caret: Int)) -> Bool {
        let before = Array(previous.text.utf16)
        let after = Array(current.text.utf16)
        let previousCaret = clamp(previous.caret, to: before.count)
        let caret = clamp(current.caret, to: after.count)
        guard caret > previousCaret else { return false }
        let beforeCaret = after[..<caret]
        let previousBeforeCaret = before[..<previousCaret]
        return beforeCaret.starts(with: previousBeforeCaret)
            && after[caret...].elementsEqual(before[previousCaret...])
            && beforeCaret.lastIndex(of: at) == previousBeforeCaret.lastIndex(of: at)
    }

    // MARK: Helpers

    private static let tilde: UInt16 = 0x7E
    private static let at: UInt16 = 0x40

    /// Keeps a caret that is out of step with the text (a stale render, a programmatic set) usable.
    private static func clamp(_ offset: Int, to length: Int) -> Int {
        max(0, min(offset, length))
    }

    /// `clamp`, and never inside a surrogate pair: a keyboard cannot put the caret between the two
    /// halves of an emoji, but a stale selection can, and splitting the pair would corrupt the
    /// text or leave the search regex a lone surrogate to choke on.
    private static func clampCaret(_ offset: Int, in source: NSString) -> Int {
        let caret = clamp(offset, to: source.length)
        guard caret > 0, caret < source.length,
              UTF16.isLeadSurrogate(source.character(at: caret - 1)),
              UTF16.isTrailSurrogate(source.character(at: caret))
        else { return caret }
        return caret - 1
    }

    /// Web `/^[a-z0-9]+$/` on a 52+ character id: a complete key is not a query.
    private static func isCompleteID(_ candidate: String) -> Bool {
        candidate.utf16.count >= completeIDLength && candidate.utf16.allSatisfy { ($0 >= 0x61 && $0 <= 0x7A) || ($0 >= 0x30 && $0 <= 0x39) }
    }

    private static func isWhitespace(_ unit: UInt16) -> Bool {
        Unicode.Scalar(unit).map { CharacterSet.whitespacesAndNewlines.contains($0) } ?? false
    }
}
