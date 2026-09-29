import Foundation
import Testing
@testable import PubkyApp

/// Ports of the web's `useMentionAutocomplete.utils.test.ts`, on UTF-16 offsets.
struct MentionExtractionTests {
    private func extract(_ text: String, caret: Int? = nil) -> MentionRules.Extraction {
        MentionRules.extract(in: text, caret: caret ?? text.utf16.count)
    }

    private func range(_ start: Int, _ end: Int) -> NSRange {
        NSRange(location: start, length: end - start)
    }

    // MARK: @ pattern

    @Test(arguments: ["Hello world", "Hello @", "Hello @a", "Hello @ John", "", "   \n\t  "])
    func noNameQuery(text: String) {
        #expect(extract(text).name == nil)
    }

    @Test(arguments: [
        ("Hello @ab", "ab"),
        ("Hello @john", "john"),
        ("Hello @alice and @bob", "bob"),
        ("@john", "john"),
        ("Hello @john_doe-123", "john_doe-123"),
        ("contact email@example.com", "example.com"),
        ("Hello @John Carvalho", "John Carvalho"),
        ("Hello @John ", "John"),
        ("Hello @John  Carvalho  ", "John  Carvalho"),
        ("@john is here", "john is here"),
        ("Hello @María José", "María José"),
        ("Hello @O’Brien", "O’Brien"),
    ])
    func nameQuery(text: String, expected: String) {
        #expect(extract(text).name == expected)
    }

    @Test func nameQueryRanges() {
        #expect(extract("Hello @John Carvalho").range == range(6, 20))
        #expect(extract("Hello @John ").range == range(6, 12))
    }

    @Test(arguments: ["🚀Alice", "Rocket🚀", "👩🏽‍💻 Alice", "🇷🇸 Alice", "✌️ Alice", "#️⃣Alice", "*️⃣Alice", "🏴\u{e0067}\u{e0062}\u{e0065}\u{e006e}\u{e0067}\u{e007f} Alice"])
    func emojiSurviveInNames(name: String) {
        let prefix = "Hello @\(name)"
        let content = "\(prefix) remaining text"
        let caret = prefix.utf16.count
        #expect(MentionRules.extract(in: content, caret: caret) == MentionRules.Extraction(name: name, id: nil, range: range(6, caret)))
        let inserted = MentionRules.complete(userID: "selected-user", in: content, caret: caret)
        #expect(inserted.text == "Hello pubkyselected-user  remaining text")
        #expect(inserted.caret == "Hello pubkyselected-user ".utf16.count)
    }

    @Test func aNewlineEndsTheName() {
        #expect(extract("Hello @John\nCarvalho") == MentionRules.Extraction())
        // ICU's `$` would match before this final newline; the web pattern does not.
        #expect(extract("Hello @John\n") == MentionRules.Extraction())
        #expect(extract("Hello pubkyabc\n") == MentionRules.Extraction())
    }

    @Test func sentencePunctuationEndsTheName() {
        #expect(extract("Thanks @John Carvalho, see you") == MentionRules.Extraction())
        #expect(extract("Hello @jo, world", caret: 10) == MentionRules.Extraction())
    }

    // MARK: pk: and pubky ids

    @Test(arguments: ["Hello pk:", "Hello pk:a", "Hello pk:ab", "Hello pubky", "Hello pubkya", "Hello pubkyab", "Hello world", "pk:user123 is here", "pubkyuser123 is here", "Hello pubky:abc123", "Hello pubky:"])
    func noIDQuery(text: String) {
        #expect(extract(text).id == nil)
    }

    @Test(arguments: [
        ("Hello pk:abc", "abc"),
        ("Hello pk:abc123", "abc123"),
        ("Hello pk:user1 and pk:user2", "user2"),
        ("pk:user123", "user123"),
        ("Hello pubkyabc", "abc"),
        ("Hello pubkyabc123", "abc123"),
        ("Hello pubkyuser1 and pubkyuser2", "user2"),
        ("pubkyuser123", "user123"),
    ])
    func idQuery(text: String, expected: String) {
        #expect(extract(text).id == expected)
    }

    @Test func aCompleteIDIsNotAQuery() {
        let complete = "o1gg96ewuojmopcjbz8895478wenhuj8okomrf4w6f97puo18t7o"
        #expect(complete.count == MentionRules.completeIDLength)
        #expect(extract("Hello pk:\(complete)").id == nil)
        #expect(extract("Hello pubky\(complete)").id == nil)
        #expect(extract("Hello pk:\(complete)extra").id == nil)
        #expect(extract("Hello pubky\(complete)extra").id == nil)
        #expect(extract("Hello pk:o1gg96ewuojm").id == "o1gg96ewuojm")
        #expect(extract("Hello pubkyo1gg96ewuojm").id == "o1gg96ewuojm")
        // Uppercase is not a valid key, so the length rule does not apply.
        let mixedCase = "O1gg96ewuojmopcjbz8895478wenhuj8okomrf4w6f97puo18t7o"
        #expect(extract("Hello pk:\(mixedCase)").id == mixedCase)
    }

    @Test func pubkyWithAColonIsNotTheNewFormat() {
        #expect(extract("Hello pubky:abc123") == MentionRules.Extraction())
    }

    // MARK: Mixed

    @Test func mixedNameAndIDPatterns() {
        let idAtEnd = extract("Hello @john pk:user123")
        #expect(idAtEnd.name == nil)
        #expect(idAtEnd.id == "user123")

        // The name run reaches the caret, so it is searched too; the id pattern wins the range.
        let both = extract("Hello @john pubkyuser123")
        #expect(both.name == "john pubkyuser123")
        #expect(both.id == "user123")
        #expect(both.range == range(12, 24))

        #expect(extract("@alice hello pk:user1").name == nil)
        #expect(extract("@alice hello pk:user1").id == "user1")
        #expect(extract("pk:user1 hello @bob") == MentionRules.Extraction(name: "bob", id: nil, range: range(15, 19)))
        #expect(extract("pubkyuser1 hello @bob").name == "bob")
        #expect(extract("pubkyuser1 hello @bob").id == nil)
    }

    // MARK: Caret

    @Test func theQueryEndsAtTheCaretNotAtTheEndOfTheText() {
        #expect(extract("Hello @jo world", caret: 9) == MentionRules.Extraction(name: "jo", id: nil, range: range(6, 9)))
        #expect(extract("Hello @john", caret: 10) == MentionRules.Extraction(name: "joh", id: nil, range: range(6, 10)))
        #expect(extract("Hello pk:abc world", caret: 12) == MentionRules.Extraction(name: nil, id: "abc", range: range(6, 12)))
    }

    @Test func aPatternAfterTheCaretIsIgnored() {
        #expect(extract("Hello @john", caret: 6) == MentionRules.Extraction())
        #expect(extract("Hello pk:abc world", caret: 6) == MentionRules.Extraction())
        #expect(extract("Hello @jo", caret: 0) == MentionRules.Extraction())
    }

    @Test func aSpaceKeepsTheMentionAliveMidText() {
        // 'Hello @jo |world': the space belongs to the name run.
        #expect(extract("Hello @jo world", caret: 10) == MentionRules.Extraction(name: "jo", id: nil, range: range(6, 10)))
        #expect(extract("Hello @John Carvalho world", caret: 16) == MentionRules.Extraction(name: "John Carv", id: nil, range: range(6, 16)))
    }

    @Test func idPatternWinsTheRangeOverAnAt() {
        let result = extract("Hello @pubkyabc", caret: 15)
        #expect(result.name == "pubkyabc")
        #expect(result.id == "abc")
        #expect(result.range == range(7, 15))
    }

    @Test func aTooShortPatternStillHasARange() {
        #expect(extract("Hello @") == MentionRules.Extraction(name: nil, id: nil, range: range(6, 7)))
        #expect(extract("Hello pk:") == MentionRules.Extraction(name: nil, id: nil, range: range(6, 9)))
    }

    @Test func outOfRangeCaretsAreClamped() {
        #expect(extract("Hello @jo", caret: 999) == MentionRules.Extraction(name: "jo", id: nil, range: range(6, 9)))
        #expect(extract("Hello @jo", caret: -5) == MentionRules.Extraction())
    }

    @Test func aCaretInsideASurrogatePairSnapsBeforeIt() {
        // Between the two UTF-16 units of the rocket; never produced by a keyboard, but a stale
        // selection can land anywhere.
        #expect(extract("Hello @🚀x", caret: 8) == MentionRules.Extraction(name: nil, id: nil, range: range(6, 7)))
        let inserted = MentionRules.complete(userID: "abc", in: "a🚀b", caret: 2)
        #expect(inserted.text == "a pubkyabc 🚀b", "the emoji stays whole")
        #expect(inserted.caret == "a pubkyabc ".utf16.count)
    }

    @Test func offsetsAreUTF16() {
        // The name holds a supplementary character (2 units), so the range is 8 units, not 7 characters.
        #expect(extract("Hi @🚀Alice").range == range(3, 11))
    }

    @Test func aLongTextIsCheap() {
        let text = String(repeating: "@ab ", count: 500) + "@jo"
        #expect(extract(text).name == "jo")
    }

    @Test func queryPicksTheSearchesToRun() {
        #expect(MentionRules.query(in: "Hello world", caret: 11) == nil)
        #expect(MentionRules.query(in: "Hello @a", caret: 8) == nil, "too short to search")
        let name = MentionRules.query(in: "Hello @jo", caret: 9)
        #expect(name == MentionQuery(kind: .name("jo"), range: range(6, 9)))
        #expect(name?.nameQuery == "jo")
        #expect(name?.idQuery == nil)
        let id = MentionRules.query(in: "Hello pubkyabc", caret: 14)
        #expect(id == MentionQuery(kind: .id("abc"), range: range(6, 14)))
        #expect(id?.nameQuery == nil)
        let both = MentionRules.query(in: "Hello @john pubkyabc", caret: 20)
        #expect(both == MentionQuery(kind: .id("abc"), range: range(12, 20), alsoName: "john pubkyabc"))
        #expect(both?.nameQuery == "john pubkyabc")
        #expect(both?.idQuery == "abc")
    }
}

struct MentionInsertionTests {
    private let userID = "abc123xyz"

    private func complete(_ text: String, caret: Int? = nil) -> (text: String, caret: Int) {
        MentionRules.complete(userID: userID, in: text, caret: caret ?? text.utf16.count)
    }

    @Test(arguments: [
        ("Hello @john", "Hello pubkyabc123xyz "),
        ("Hello @jo", "Hello pubkyabc123xyz "),
        ("Hello @", "Hello pubkyabc123xyz "),
        ("@alice mentioned @bob", "@alice mentioned pubkyabc123xyz "),
        ("Hello @John Carvalho", "Hello pubkyabc123xyz "),
        ("Hello @John ", "Hello pubkyabc123xyz "),
        ("Hello pk:abc", "Hello pubkyabc123xyz "),
        ("Hello pk:", "Hello pubkyabc123xyz "),
        ("pk:user1 mentioned pk:user", "pk:user1 mentioned pubkyabc123xyz "),
        ("Hello pubkyabc", "Hello pubkyabc123xyz "),
        ("pubkyuser1 mentioned pubkyuser", "pubkyuser1 mentioned pubkyabc123xyz "),
        ("@john pk:abc", "@john pubkyabc123xyz "),
        ("@john pubkyabc", "@john pubkyabc123xyz "),
    ])
    func replacesThePatternAtTheCaret(text: String, expected: String) {
        let result = complete(text)
        #expect(result.text == expected)
        #expect(result.caret == expected.utf16.count)
    }

    @Test func writesAtTheCaretWhenThereIsNothingToComplete() {
        #expect(complete("Hello world").text == "Hello world pubkyabc123xyz ")
        #expect(complete("").text == "pubkyabc123xyz ")
        #expect(complete("@john, is cool").text == "@john, is cool pubkyabc123xyz ")
        #expect(complete("Hello pubky:abc").text == "Hello pubky:abc pubkyabc123xyz ")
    }

    @Test func noLeadingSpaceAfterWhitespace() {
        // The web writes "Hello  pubky…" here.
        #expect(complete("Hello ").text == "Hello pubkyabc123xyz ")
        #expect(complete("Hello\n").text == "Hello\npubkyabc123xyz ")
        #expect(complete("Hello @john", caret: 6).text == "Hello pubkyabc123xyz @john")
    }

    @Test func keepsTheTextAfterTheCaret() {
        let mid = complete("Hello @jo world", caret: 9)
        #expect(mid.text == "Hello pubkyabc123xyz  world")
        #expect((mid.text as NSString).substring(to: mid.caret) == "Hello pubkyabc123xyz ")
        #expect((mid.text as NSString).substring(from: mid.caret) == " world")

        let name = complete("Hello @John Carvalho, thanks", caret: 20)
        #expect(name.text == "Hello pubkyabc123xyz , thanks")
        #expect((name.text as NSString).substring(from: name.caret) == ", thanks")

        let legacy = complete("Hello pk:abc world", caret: 12)
        #expect(legacy.text == "Hello pubkyabc123xyz  world")
        #expect(legacy.caret == "Hello pubkyabc123xyz ".utf16.count)
    }

    @Test func midWordTextAfterTheCaretIsLeftAlone() {
        let result = complete("Hello @john", caret: 9)
        #expect(result.text == "Hello pubkyabc123xyz hn")
        #expect((result.text as NSString).substring(from: result.caret) == "hn")
    }

    @Test func aPatternAfterTheCaretIsNotTouched() {
        let result = complete("Hello @john", caret: 5)
        #expect(result.text == "Hello pubkyabc123xyz  @john")
        #expect((result.text as NSString).substring(to: result.caret) == "Hello pubkyabc123xyz ")
    }

    @Test func aCaretPastTheEndIsClamped() {
        let result = complete("Hello @jo", caret: 999)
        #expect(result.text == "Hello pubkyabc123xyz ")
        #expect(result.caret == "Hello pubkyabc123xyz ".utf16.count)
    }

    @Test func insertUsesTheGivenRange() {
        let range = NSRange(location: 6, length: 3)
        let result = MentionRules.insert(userID: userID, into: "Hello @jo world", replacing: range, caret: 0)
        #expect(result.text == "Hello pubkyabc123xyz  world")
        #expect(result.caret == 6 + "pubkyabc123xyz ".utf16.count)
    }

    @Test func insertFallsBackWithoutAUsableRange() {
        let text = "Hello world"
        let expected = "Hello world pubkyabc123xyz "
        #expect(MentionRules.insert(userID: userID, into: text, replacing: nil, caret: 11).text == expected)
        // A stale range from a longer text must not crash or corrupt.
        #expect(MentionRules.insert(userID: userID, into: text, replacing: NSRange(location: 8, length: 40), caret: 11).text == expected)
        #expect(MentionRules.insert(userID: userID, into: text, replacing: NSRange(location: NSNotFound, length: 0), caret: 11).text == expected)
    }

    @Test func aMentionAfterAnEmojiPlacesTheCaretInUTF16Units() {
        let result = complete("🚀 @jo")
        #expect(result.text == "🚀 pubkyabc123xyz ")
        #expect(result.caret == result.text.utf16.count)
    }
}

struct MentionEmptyPrefixTests {
    @Test(arguments: [
        ("rocket", "rocket", true),
        ("Rocket", "rocket", true),
        ("rockets", "rocket", true),
        ("rocket ", "rocket", true),
        ("rocket-x", "rocket", true),
        ("rocket🚀", "rocket", false),
        ("rocketé", "rocket", false),
        ("rocke", "rocket", false),
        ("other", "rocket", false),
        ("rocket~", "rocket", false),
        ("jo", "", true),
    ])
    func extendsAnEmptyPrefix(query: String, empty: String, expected: Bool) {
        #expect(MentionRules.isNameQueryWithinEmptyPrefix(query, emptyQuery: empty) == expected)
    }

    @Test func aDecomposedAccentIsNotTheSameAsItsBase() {
        // Swift's `hasPrefix` would say "e" is not a prefix of "e\u{301}"; the web's startsWith says it is.
        #expect(MentionRules.isNameQueryWithinEmptyPrefix("Jose\u{301}", emptyQuery: "Jose") == false, "a combining mark is above `~`")
    }

    @Test func continuingTheSameAttempt() {
        func continues(_ previous: (String, Int), _ current: (String, Int)) -> Bool {
            MentionRules.continuesAttempt(from: (previous.0, previous.1), to: (current.0, current.1))
        }
        #expect(continues(("@zz", 3), ("@zzz", 4)), "typing on at the caret")
        #expect(continues(("Hi @zz tail", 6), ("Hi @zzz tail", 7)), "typing mid-text")
        #expect(!continues(("@zzz", 4), ("@zz", 3)), "backspace")
        #expect(!continues(("@zzz", 4), ("@zzz", 4)), "no movement")
        #expect(!continues(("@zz", 3), ("@yzz", 4)), "text before the caret changed")
        #expect(!continues(("@zz tail", 3), ("@zzz tails", 4)), "text after the caret changed")
        #expect(!continues(("@zz", 3), ("@zz @z", 6)), "another mention started")
        #expect(!continues(("hello", 5), ("hello @", 7)), "the @ arrived with the text")
    }
}
