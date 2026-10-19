import Foundation
import Testing
@testable import PubkyApp

/// The web's rules and copy for the report and feedback forms.
struct SupportRulesTests {
    @Test func theNineIssuesAreTheWebsInItsOrder() {
        #expect(ReportIssue.allCases.map(\.rawValue) == [
            "personal-info", "hate-speech", "harassment", "child-abuse", "terrorism",
            "violence", "illegal-sales", "sexual-content", "copyright",
        ])
        #expect(ReportIssue.allCases.map(\.label) == [
            "Personal Info Leak",
            "Hate or Threatening Speech",
            "Harassment or Targeted",
            "Child Sexual Abuse or Exploitation",
            "Promotion of Terrorism",
            "Graphic or Criminal Violence",
            "Illegal Sales or Criminal",
            "Non-consensual or Criminal Sexual Content",
            "Copyright Infringement",
        ])
    }

    @Test func textStopsAtAThousandUTF16UnitsWithoutSplittingACharacter() {
        let long = String(repeating: "a", count: 1001)
        #expect(SupportRules.clamped(long, editing: "") == String(repeating: "a", count: 1000))
        let thumbs = String(repeating: "a", count: 999) + "👍"
        #expect(SupportRules.clamped(thumbs, editing: "") == String(repeating: "a", count: 999), "the emoji is 2 units and would be the 1001st")
        let exact = String(repeating: "a", count: 998) + "👍"
        #expect(SupportRules.clamped(exact, editing: "") == exact, "exactly 1000 units is unchanged")
        #expect(SupportRules.clamped("short", editing: "") == "short")
    }

    @Test func aKeystrokeInTheMiddleOfAFullFieldIsRefused() {
        let full = String(repeating: "a", count: 1000)
        var typed = full
        typed.insert("b", at: typed.index(typed.startIndex, offsetBy: 10))
        #expect(SupportRules.clamped(typed, editing: full) == full, "the end of the text is not dropped")
    }

    @Test func aMarkThatJoinsTheLastCharacterOfAFullFieldIsRefused() {
        let full = String(repeating: "a", count: 999) + "\u{0915}"
        #expect(SupportRules.clamped(full + "\u{093F}", editing: full) == full, "the character it would join stays")
        let flag = String(repeating: "a", count: 998) + "\u{1F1F5}"
        #expect(SupportRules.clamped(flag + "\u{1F1F9}", editing: flag) == flag, "a second regional indicator too")
    }

    @Test func aPasteInTheMiddleIsCutToFitAndKeepsTheEnd() {
        let old = "start" + String(repeating: ".", count: 990) + "end"
        let pasted = "start" + "XYZ👍" + String(repeating: ".", count: 990) + "end"
        #expect(SupportRules.clamped(pasted, editing: old) == "start" + "XY" + String(repeating: ".", count: 990) + "end")
    }

    @Test func theCounterCountsCodePoints() {
        #expect(SupportRules.characterCount("👍🏽") == 2)
        #expect(SupportRules.characterCount("é") == 1)
        #expect(SupportRules.characterCount("e\u{301}") == 2)
        #expect(SupportRules.characterCount("") == 0)
    }

    @Test func copyrightGoesToTheWebForm() {
        #expect(SupportRules.copyrightURL(webURL: URL(string: "https://pubky.app")!).absoluteString == "https://pubky.app/copyright")
    }
}
