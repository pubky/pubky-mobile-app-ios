import Foundation
import PubkyAppSpecsKit
import Testing
@testable import PubkyApp

private let mention = "pubky" + SDKFixtures.pubky

struct ComposeCountingTests {
    /// Rust `content.trim().chars().count()`: Unicode scalars of the trimmed text. What the write path validates with.
    @Test(arguments: [
        ("hello", 5),
        ("", 0),
        ("  hello \n", 5),
        ("   \n\t  ", 0),
        ("a  b", 4),
        ("\u{00A0}hi\u{3000}", 2),
        ("hi\u{2028}", 2),
        ("👍", 1),
        ("Hello 👍", 7),
        ("🇧🇷", 2),
        ("👨‍👩‍👧", 5),
        ("e\u{301}", 2),
        ("\u{e9}", 1),
    ] as [(String, Int)])
    func countsUnicodeScalarsOfTheTrimmedText(text: String, expected: Int) {
        #expect(ComposeRules.specsCharacterCount(text) == expected)
    }

    @Test func differsFromGraphemeAndUTF16Counts() {
        let family = "👨‍👩‍👧"
        #expect(family.count == 1, "one grapheme cluster")
        #expect(family.utf16.count == 8)
        #expect(ComposeRules.specsCharacterCount(family) == 5, "what specs counts")
    }

    /// Web `getEnforcedCharacterCount`: JavaScript `.length` of the text as typed, so UTF-16 units, untrimmed.
    @Test(arguments: [
        ("hello", 5),
        ("", 0),
        ("  hello \n", 9),
        ("   \n\t  ", 7),
        ("👍", 2),
        ("😀" + String(repeating: "a", count: 1998), 2000),
        ("🇧🇷", 4),
        ("👨‍👩‍👧", 8),
        ("e\u{301}", 2),
        ("\u{e9}", 1),
    ] as [(String, Int)])
    func theComposerCountsUTF16UnitsOfTheUntrimmedText(text: String, expected: Int) {
        #expect(ComposeRules.length(text) == expected)
    }

    /// So a post within the composer's limit is always one specs accepts.
    @Test(arguments: ["hello", "  hello \n", "   ", "👍👍", "🇧🇷 👨‍👩‍👧", "e\u{301}\u{e9}", "\u{00A0}hi\u{3000}"])
    func theComposerCountIsNeverLowerThanTheSpecsCount(text: String) {
        #expect(ComposeRules.length(text) >= ComposeRules.specsCharacterCount(text))
    }

    @Test func limitsComeFromTheSpecs() throws {
        let limits = try #require(JSONSerialization.jsonObject(with: Data(validationLimitsJson().utf8)) as? [String: Any])
        #expect(ComposeRules.postMaxLength == limits["postShortContentMaxLength"] as? Int)
        #expect(ComposeRules.maxTags == limits["feedTagsMaxCount"] as? Int)
        #expect(ComposeRules.maxAttachments == limits["postAttachmentsMaxCount"] as? Int)
        #expect(ComposeRules.postMaxLength == 2000)
        #expect(ComposeRules.maxTags == 5)
        #expect(ComposeRules.maxAttachments == 10)
    }
}

/// What of an insertion lands in a field limited to `ComposeRules.postMaxLength` UTF-16 units, as the web's textarea
/// `maxLength` lets it land: typing stops at the limit, a paste lands the part that fits, a deletion always lands.
struct ComposeFittingTests {
    private let limit = ComposeRules.postMaxLength
    private func a(_ count: Int) -> String { String(repeating: "a", count: count) }
    private func caret(_ text: String) -> NSRange { NSRange(location: text.utf16.count, length: 0) }

    @Test func typingLandsUntilTheLimitAndNotPastIt() {
        let at1999 = a(1999)
        #expect(ComposeRules.fittingReplacement("b", for: caret(at1999), in: at1999, limit: limit) == "b", "1999 + 1 is 2000")
        let at2000 = a(2000)
        #expect(ComposeRules.fittingReplacement("b", for: caret(at2000), in: at2000, limit: limit) == nil, "2001 is refused")
        #expect(ComposeRules.fittingReplacement("b", for: NSRange(location: 0, length: 0), in: at2000, limit: limit) == nil, "anywhere in the text")
    }

    @Test func aPasteThatWouldRunOverLandsThePartThatFits() {
        let text = a(1997)
        #expect(ComposeRules.fittingReplacement("bcdefg", for: caret(text), in: text, limit: limit) == "bcd")
        #expect(ComposeRules.fittingReplacement("bcd", for: caret(text), in: text, limit: limit) == "bcd", "an exact fit lands whole")
        let full = a(2000)
        #expect(ComposeRules.fittingReplacement("xyz", for: NSRange(location: 10, length: 1), in: full, limit: limit) == "x", "over a selection, its room counts")
    }

    @Test func aCharacterIsNeverSplit() {
        let oneLeft = a(1999)
        #expect(ComposeRules.fittingReplacement("😀", for: caret(oneLeft), in: oneLeft, limit: limit) == nil, "an emoji is two units: one left is not enough")
        let twoLeft = a(1998)
        #expect(ComposeRules.fittingReplacement("😀", for: caret(twoLeft), in: twoLeft, limit: limit) == "😀")
        #expect(ComposeRules.fittingReplacement("b😀", for: caret(twoLeft), in: twoLeft, limit: limit) == "b")
        let threeLeft = a(1997)
        #expect(ComposeRules.fittingReplacement("👍🏽", for: caret(threeLeft), in: threeLeft, limit: limit) == nil, "nor a skin tone from its emoji")
        #expect(ComposeRules.fittingReplacement("e\u{301}", for: caret(oneLeft), in: oneLeft, limit: limit) == nil, "nor an accent from its letter")
    }

    @Test func leadingAndTrailingSpacesCount() {
        let text = a(1998)
        #expect(ComposeRules.fittingReplacement("  ", for: caret(text), in: text, limit: limit) == "  ")
        let full = text + "  "
        #expect(ComposeRules.fittingReplacement(" ", for: caret(full), in: full, limit: limit) == nil, "a space past the limit is refused too")
        #expect(ComposeRules.fittingReplacement(" ", for: NSRange(location: 0, length: 0), in: full, limit: limit) == nil)
    }

    @Test func aDeletionAlwaysLands() {
        let full = a(2000)
        #expect(ComposeRules.fittingReplacement("", for: NSRange(location: 1999, length: 1), in: full, limit: limit) == "")
        let over = a(2010)
        #expect(ComposeRules.fittingReplacement("", for: NSRange(location: 2009, length: 1), in: over, limit: limit) == "", "over the limit too")
        #expect(ComposeRules.fittingReplacement("", for: NSRange(location: 0, length: 20), in: over, limit: limit) == "")
    }

    @Test func overTheLimitNothingMoreLands() {
        let over = a(2010)
        #expect(ComposeRules.fittingReplacement("b", for: caret(over), in: over, limit: limit) == nil)
        #expect(ComposeRules.fittingReplacement("b", for: NSRange(location: 0, length: 5), in: over, limit: limit) == nil, "typing over a selection neither lands nor deletes it")
    }
}

struct ComposeKindTests {
    @Test(arguments: [
        "hello world",
        "",
        "loving #pubky and #bitcoin",
        "cc \(mention) and pk:\(SDKFixtures.pubky)",
        "e.g. this, 3.14 and file.txt",
        "me@example.com",
        "mailto:me@example.com",
        "ftp://files.example.com/a.zip",
        "see [my site](https://example.com) here",
        "see [a (b) c](https://example.com/a_(b)) here",
        "loving #pubky.app today",
        "pubky://\(SDKFixtures.pubky)/pub/pubky.app/posts/0035Q4D3H1SF0",
    ])
    func textWithoutALinkIsShort(content: String) {
        #expect(ComposeRules.inferKind(content) == .short)
    }

    @Test(arguments: [
        "read https://example.com/article now",
        "http://example.com",
        "example.com",
        "check example.com now",
        "www.example.com/path?q=1",
        "visit example.com/path#frag.",
        "[docs](https://a.example) and https://b.example",
        "mail me@example.com or see example.com",
        "https://pubky.app/post/\(SDKFixtures.pubky)/0035Q4D3H1SF0",
        "https://www.youtube.com/@channel",
        "https://www.youtube.com/watch?v=short",
        "https://www.youtube.com/playlist?list=PL0123456789",
        "https://notyoutube.com/watch?v=dQw4w9WgXcQ",
        "https://vimeo.com/about",
        "https://example.com/clip.mp4.html",
        "https://example.com then https://youtu.be/dQw4w9WgXcQ",
    ])
    func aFirstLinkMakesALinkPost(content: String) {
        #expect(ComposeRules.inferKind(content) == .link)
    }

    @Test(arguments: [
        "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
        "https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=42s",
        "watch this: https://youtu.be/dQw4w9WgXcQ.",
        "youtu.be/dQw4w9WgXcQ",
        "https://youtu.be/dQw4w9WgXcQ?t=42",
        "https://m.youtube.com/watch?v=dQw4w9WgXcQ",
        "https://www.youtube.com/shorts/dQw4w9WgXcQ",
        "https://www.youtube.com/embed/dQw4w9WgXcQ",
        "https://www.youtube-nocookie.com/embed/dQw4w9WgXcQ",
        "https://www.youtube.com/live/dQw4w9WgXcQ",
        "https://music.youtube.com/watch?v=dQw4w9WgXcQ",
        "https://www.youtube.com/v/dQw4w9WgXcQ",
        "https://vimeo.com/123456789",
        "https://vimeo.com/123456789?share=copy",
        "https://player.vimeo.com/video/123456789",
        "https://vimeo.com/channels/staffpicks/123456789",
        "https://vimeo.com/groups/motion/videos/123456789",
        "https://vimeo.com/album/2222/video/123456789",
        "https://example.com/media/clip.MP4",
        "https://example.com/clip.webm?dl=1",
    ])
    func aVideoURLMakesAVideoPost(content: String) {
        #expect(ComposeRules.inferKind(content) == .video)
    }

    @Test func onlyTheFirstLinkDecides() {
        #expect(ComposeRules.inferKind("https://youtu.be/dQw4w9WgXcQ and https://example.com") == .video)
        #expect(ComposeRules.inferKind("https://example.com and https://youtu.be/dQw4w9WgXcQ") == .link)
    }

    @Test func firstLinkIsReturnedAsTyped() {
        #expect(ComposeRules.firstLink(in: "go to example.com/x now") == "example.com/x")
        #expect(ComposeRules.firstLink(in: "[a](https://a.example) https://b.example") == "https://b.example")
        #expect(ComposeRules.firstLink(in: "#foo.com") == nil, "the renderer shows this as a hashtag")
        #expect(ComposeRules.firstLink(in: "nothing here") == nil)
    }

    @Test func videoIdsAreCaseSensitiveAndExactlyElevenCharacters() {
        #expect(ComposeRules.isVideoURL("https://youtu.be/AbC_-12345x"))
        #expect(!ComposeRules.isVideoURL("https://youtu.be/AbC_-12345"), "ten characters")
        #expect(!ComposeRules.isVideoURL("https://youtu.be/AbC_-12345xy"), "twelve characters")
        #expect(ComposeRules.isVideoURL("HTTPS://WWW.YOUTUBE.COM/watch?v=dQw4w9WgXcQ"), "domain match ignores case")
        #expect(!ComposeRules.isVideoURL("ftp://youtu.be/dQw4w9WgXcQ"))
        #expect(!ComposeRules.isVideoURL(""))
    }
}

struct ComposeHashtagTests {
    @Test func labelsAreCanonicalUniqueAndInOrderOfFirstAppearance() {
        #expect(ComposeRules.hashtagLabels(in: "Loving #Pubky and #bitcoin, #PUBKY again #nostr") == ["pubky", "bitcoin", "nostr"])
        #expect(ComposeRules.hashtagLabels(in: "#first\n#second\n#first") == ["first", "second"])
        #expect(ComposeRules.hashtagLabels(in: "#Café and #Ünï and #École") == ["café"], "the first character must be ASCII alphanumeric, like the web pattern")
        #expect(ComposeRules.hashtagLabels(in: "#aÉCOLE") == ["aÉcole"], "v1 tag fold is ASCII-only lowercase")
        #expect(ComposeRules.hashtagLabels(in: "#123 and #a👀") == ["123", "a👀"])
    }

    @Test func aHashtagNeedsAStartOrWhitespaceBeforeItAndAnAlphanumericFirstCharacter() {
        #expect(ComposeRules.hashtagLabels(in: "not#this and # alone and #-dash and #👀").isEmpty)
        #expect(ComposeRules.hashtagLabels(in: "#tag:rest") == ["tag"], "the label stops at a banned character")
        #expect(ComposeRules.hashtagLabels(in: "#tag,rest") == ["tag"])
        #expect(ComposeRules.hashtagLabels(in: "#pubky.app") == ["pubky.app"], "dots are allowed in a tag")
    }

    @Test func labelsSpecsRejectsStayPlainHashtags() {
        let twenty = String(repeating: "x", count: 20)
        #expect(ComposeRules.hashtagLabels(in: "#\(twenty)") == [twenty])
        #expect(ComposeRules.hashtagLabels(in: "#\(twenty)y").isEmpty, "21 characters")
        #expect(ComposeRules.hashtagLabels(in: "#\(twenty)y #ok") == ["ok"])
        for label in ComposeRules.hashtagLabels(in: "#a #B #c-d #e_f #\(twenty)") {
            #expect(SocialWriteService.sanitizedLabel(label) == label, "every extracted label is exactly what specs would store")
        }
    }

    @Test func codeAndLinksAreNotHashtags() {
        #expect(ComposeRules.hashtagLabels(in: "`#code` and #real") == ["real"])
        #expect(ComposeRules.hashtagLabels(in: "``#double`` and #real") == ["real"])
        #expect(ComposeRules.hashtagLabels(in: "https://example.com/#frag").isEmpty)
        #expect(ComposeRules.hashtagLabels(in: "https://pubky.app/search?tags=foo").isEmpty, "the renderer shows this as #foo but the text has no hashtag")
        #expect(ComposeRules.hashtagLabels(in: "\(mention) #tag") == ["tag"])
    }

    @Test func formattingAroundAHashtagStillCounts() {
        #expect(ComposeRules.hashtagLabels(in: "**#bold** and _#it_ and ~~#gone~~") == ["bold", "it", "gone"])
    }

    /// The renderer keeps the text of `[label](url)` and shows it as plain text, so a hashtag there is
    /// tappable: it is a tag too.
    @Test func markdownLinkTextFollowsTheRenderer() {
        #expect(ComposeRules.hashtagLabels(in: "see [#docs](https://example.com/x) now") == ["docs"])
    }

    /// Every extracted label has a tappable hashtag in the rendered text, and every tappable hashtag
    /// has a label (in-app links that render as `#tag` excepted, they are not typed hashtags).
    @Test(arguments: [
        "Loving #pubky and #bitcoin, but not#this",
        "#start of text\n#second line #dup #dup",
        "`#code` and ``#also code`` but #plain",
        "**#bold** _#it_ [#linked](https://example.com) x #after",
        "https://example.com/#frag #tag pk:\(SDKFixtures.pubky) #x",
        "#tag:rest #a,#b #ok.",
        "```\n#fenced\n```\n#outside",
        "#\(String(repeating: "y", count: 30)) #short",
        "a #b\u{2028}#c #Ünï",
    ])
    func extractionAgreesWithTheRenderedTagLinks(content: String) {
        let rendered = PostContentParser.attributedString(for: content)
        let visible = rendered.runs.compactMap { run -> String? in
            guard let url = run.link, case .tag? = PostLink(url: url) else { return nil }
            return String(rendered[run.range].characters).dropFirst().description
        }
        var seen = Set<String>()
        let expected = visible.compactMap { SocialWriteService.sanitizedLabel($0) }.filter { seen.insert($0).inserted }
        #expect(ComposeRules.hashtagLabels(in: content) == expected)
    }

    @Test func hashtagsInCodeAreNotLinkedByTheRenderer() {
        let rendered = PostContentParser.attributedString(for: "`#code` #real")
        let tags = rendered.runs.compactMap { run -> String? in
            guard let url = run.link, case .tag(let label)? = PostLink(url: url) else { return nil }
            return label
        }
        #expect(tags == ["real"])
        #expect(String(rendered.characters) == "#code #real")
    }
}

struct ComposeMergeTests {
    @Test func explicitLabelsComeFirstThenExtractedUntilTheCap() {
        #expect(ComposeRules.mergeTagLabels(explicit: ["a", "b"], extracted: ["c", "d", "e", "f", "g"], max: 5) == ["a", "b", "c", "d", "e"])
        #expect(ComposeRules.mergeTagLabels(explicit: [], extracted: ["c", "d"], max: 5) == ["c", "d"])
        #expect(ComposeRules.mergeTagLabels(explicit: ["a"], extracted: [], max: 5) == ["a"])
        #expect(ComposeRules.mergeTagLabels(explicit: [], extracted: [], max: 5).isEmpty)
    }

    @Test func explicitLabelsAreNeverDropped() {
        let explicit = ["a", "b", "c", "d", "e", "f"]
        #expect(ComposeRules.mergeTagLabels(explicit: explicit, extracted: ["x"], max: 5) == explicit)
        #expect(ComposeRules.mergeTagLabels(explicit: ["a"], extracted: ["x"], max: 0) == ["a"])
    }

    @Test func duplicatesAreCaseAndWhitespaceInsensitiveAndKeepTheFirstSpelling() {
        #expect(ComposeRules.mergeTagLabels(explicit: ["Bitcoin", " bitcoin ", "BITCOIN"], extracted: ["bitcoin", "nostr", "Nostr"], max: 5) == ["Bitcoin", "nostr"])
    }

    @Test func extractedDuplicatesDoNotCountAgainstTheCap() {
        #expect(ComposeRules.mergeTagLabels(explicit: ["a", "b"], extracted: ["A", "B", "c", "d", "e", "f"], max: 5) == ["a", "b", "c", "d", "e"])
    }
}

/// Web `inferContentKind` with attachments (`post.kind.ts`): a link in the text wins, then the attachments' types.
struct ComposeKindWithAttachmentsTests {
    @Test(arguments: [
        ("", ["image/jpeg"], PostKind.image),
        ("look", ["image/png", "image/gif"], .image),
        ("clip", ["image/jpeg", "video/mp4"], .video),
        ("doc", ["application/pdf"], .file),
        ("doc and photo", ["application/pdf", "image/png"], .image),
        ("https://example.com", ["image/jpeg"], .link),
        ("https://www.youtube.com/watch?v=dQw4w9WgXcQ", ["image/jpeg"], .video),
        ("plain", [], .short),
    ] as [(String, [String], PostKind)])
    func aLinkWinsThenVideoThenImageThenFile(content: String, types: [String], expected: PostKind) {
        #expect(ComposeRules.inferKind(content, attachmentContentTypes: types) == expected)
    }

    @Test func textOnlyInferenceIsUnchanged() {
        #expect(ComposeRules.inferKind("hello") == .short)
        #expect(ComposeRules.inferKind("see https://example.com") == .link)
    }
}

/// One message per failed publish, as web `showCommitErrorToast` picks it.
struct ComposeFailureTests {
    private func ffi(_ status: String) -> ComposeFailure {
        .write(.homeserver("Failed to put: Request failed: Server responded with an error: \(status) - x"))
    }

    @Test func aFullQuotaOnAnyPutIsTheStorageMessage() {
        let expected = "You have reached your storage limit. Contact support to request more space."
        #expect(ffi("507 Insufficient Storage").message(isReply: false) == expected)
        #expect(ComposeFailure.media(.upload(.http(status: 507, contentType: "text/plain", bodyPrefix: "x"))).message(isReply: true) == expected)
    }

    @Test func aLostSessionIsTheSignInMessage() {
        let expected = "Session expired. Please sign in."
        #expect(ComposeFailure.write(.notSignedIn).message(isReply: false) == expected)
        #expect(ffi("401 Unauthorized").message(isReply: false) == expected)
        #expect(ComposeFailure.media(.upload(.http(status: 401, contentType: nil, bodyPrefix: ""))).message(isReply: true) == expected)
    }

    @Test func sizeLimitsKeepTheirOwnMessages() {
        #expect(ComposeFailure.media(.preparation(.tooLarge)).message(isReply: false) == "Image is too large. Maximum size is 20MB.")
        #expect(ComposeFailure.media(.preparation(.gifTooLarge)).message(isReply: false) == "This GIF exceeds the 5MB upload limit and cannot be compressed. Please use a smaller GIF.")
        #expect(ComposeFailure.media(.preparation(.cannotCompress)).message(isReply: false) == "Image could not be compressed below 5MB. Please use a smaller or lower-resolution image.")
        #expect(ComposeFailure.media(.preparation(.unsupportedType)).message(isReply: false) == ComposeFailure.unsupportedTypeMessage(acceptsFiles: FeatureFlags.postFileAttachments))
    }

    @Test func theUnsupportedLineListsWhatTheComposerTakes() {
        #expect(ComposeFailure.unsupportedTypeMessage(acceptsFiles: false) == "Unsupported file type. Supported: gif, jpeg, png, webp.")
        #expect(ComposeFailure.unsupportedTypeMessage(acceptsFiles: true) == "Unsupported file type. Supported: javascript, json, pdf, zip, mpeg, wav, gif, jpeg, png, webp, css, html, plain, xml, mp4, mpeg.")
    }

    @Test func everythingElseIsTheGenericMessage() {
        let failures: [ComposeFailure] = [
            ffi("502 Bad Gateway"),
            ffi("400 Bad Request"),
            .write(.homeserver("Failed to put: Request failed: HTTP transport error: timeout")),
            .write(.invalid("empty content")),
            .media(.upload(.transport(.timedOut))),
            .media(.upload(.transport(.networkConnectionLost))),
            .media(.upload(.invalidRequest)),
            .media(.upload(.redirect(status: 307))),
            .media(.preparation(.unreadable)),
            .cancelled,
        ]
        for failure in failures {
            #expect(failure.message(isReply: false) == "Could not create post. Try again.", "\(failure)")
            #expect(failure.message(isReply: true) == "Could not post reply. Try again.", "\(failure)")
        }
    }
}
