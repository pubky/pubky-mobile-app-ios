import Foundation
import PubkyAppSpecsKit
import Testing
@testable import PubkyApp

/// The emoji sequences the web's `status.test.ts` reads, spelled in scalars so none is lost to an editor.
private enum Emoji {
    /// 👨‍💻
    static let technologist = "\u{1F468}\u{200D}\u{1F4BB}"
    /// 👋🏿
    static let wavingDark = "\u{1F44B}\u{1F3FF}"
    /// 🇺🇸
    static let flag = "\u{1F1FA}\u{1F1F8}"
    /// 👨🏻‍💻
    static let technologistLight = "\u{1F468}\u{1F3FB}\u{200D}\u{1F4BB}"
    /// ☹️
    static let frowning = "\u{2639}\u{FE0F}"
    /// 👨‍👩‍👧‍👦
    static let family = "\u{1F468}\u{200D}\u{1F469}\u{200D}\u{1F467}\u{200D}\u{1F466}"
    /// ✈️
    static let airplane = "\u{2708}\u{FE0F}"
}

/// Reading and choosing a status (web `libs/status/status.ts`, `StatusPickerContent`).
struct ProfileStatusTests {
    private func parsed(_ emoji: String, _ text: String, custom: Bool, key: String?) -> ProfileStatus.Parsed {
        ProfileStatus.Parsed(emoji: emoji, text: text, isCustom: custom, key: key)
    }

    @Test func predefinedKeysReadAsTheirEmojiAndLabel() {
        let expected: [(key: String, emoji: String, label: String)] = [
            ("available", "👋", "Available"),
            ("away", "🕓", "Away"),
            ("vacationing", "🌴", "Vacationing"),
            ("working", Emoji.technologist, "Working"),
            ("traveling", Emoji.airplane, "Traveling"),
            ("celebrating", "🥂", "Celebrating"),
            ("sick", "🤒", "Sick"),
            ("noStatus", "", "No Status"),
            ("loading", "⏳", "Loading"),
        ]
        for status in expected {
            #expect(ProfileStatus.parse(status.key) == parsed(status.emoji, status.label, custom: false, key: status.key), "\(status.key)")
        }
    }

    @Test func noStatusIsTheDefault() {
        let none = parsed("", "No Status", custom: false, key: "noStatus")
        #expect(ProfileStatus.parse(nil) == none)
        #expect(ProfileStatus.parse("") == none)
        #expect(ProfileStatus.parse("noStatus") == none)
    }

    @Test func unknownTextIsATextOnlyCustomStatus() {
        #expect(ProfileStatus.parse("unknownStatus") == parsed("", "unknownStatus", custom: true, key: nil))
        #expect(ProfileStatus.parse("Working hard") == parsed("", "Working hard", custom: true, key: nil))
    }

    @Test func theFirstEmojiIsTheStatusEmoji() {
        let expected: [(status: String, emoji: String, text: String)] = [
            ("😊Working hard", "😊", "Working hard"),
            ("🚀  Traveling to space  ", "🚀", "Traveling to space"),
            ("😊🎉🎈 Multiple emojis", "😊", "Multiple emojis"),
            ("\(Emoji.technologist) Working", Emoji.technologist, "Working"),
            ("\(Emoji.wavingDark) Waving", Emoji.wavingDark, "Waving"),
            ("\(Emoji.flag) In USA", Emoji.flag, "In USA"),
            ("\(Emoji.technologistLight) Coding", Emoji.technologistLight, "Coding"),
            ("\(Emoji.frowning) Sad", Emoji.frowning, "Sad"),
            ("\(Emoji.family) Family time", Emoji.family, "Family time"),
            ("😊available", "😊", "available"),
            ("😊\nWorking\n\tHard", "😊", "Working\n\tHard"),
            ("Launch 🎉 day", "🎉", "Launch  day"),
        ]
        for status in expected {
            #expect(ProfileStatus.parse(status.status) == parsed(status.emoji, status.text, custom: true, key: nil), "\(status.status)")
        }
    }

    @Test func anEmojiOnlyStatusReadsNoStatus() {
        #expect(ProfileStatus.parse("🎉") == parsed("🎉", "No Status", custom: true, key: nil))
        #expect(ProfileStatus.parse("😊   ") == parsed("😊", "No Status", custom: true, key: nil))
    }

    @Test func theOptionsAreTheWebsInOrder() {
        #expect(ProfileStatus.options.map(\.value) == ["available", "away", "vacationing", "working", "traveling", "celebrating", "sick", "noStatus"])
        #expect(ProfileStatus.options.map(\.label) == ["Available", "Away", "Vacationing", "Working", "Traveling", "Celebrating", "Sick", "No Status"])
        #expect(ProfileStatus.options.map(\.emoji) == ["👋", "🕓", "🌴", Emoji.technologist, Emoji.airplane, "🥂", "🤒", ""])
        #expect(ProfileStatus.options.contains { $0.value == "loading" } == false, "read, but not offered")
    }

    @Test func theLimitIsTheSpecs() throws {
        let limits = try #require(JSONSerialization.jsonObject(with: Data(validationLimitsJson().utf8)) as? [String: Any])
        #expect(limits["userStatusMaxLength"] as? Int == 50, "the pinned specs carry the key, so the fallback is not what is read")
        #expect(ProfileStatus.maxLength == 50)
    }

    @Test func theLineHidesTheDefault() {
        #expect(ProfileStatus.line("away") == "🕓 Away")
        #expect(ProfileStatus.line("Working hard") == "Working hard")
        #expect(ProfileStatus.line("🎉 Launch day") == "🎉 Launch day")
        #expect(ProfileStatus.line(nil) == nil)
        #expect(ProfileStatus.line("") == nil)
        #expect(ProfileStatus.line("noStatus") == nil)
    }

    @Test func onlyAPredefinedStatusIsSelected() {
        #expect(ProfileStatus.isSelected("away", current: "away"))
        #expect(!ProfileStatus.isSelected("sick", current: "away"))
        #expect(!ProfileStatus.isSelected("away", current: "🕓 Away"), "a custom status selects no option")
        #expect(!ProfileStatus.isSelected("noStatus", current: ""), "no status at all selects nothing, not even No Status")
        #expect(ProfileStatus.isSelected("noStatus", current: "noStatus"))
    }

    // MARK: The custom field

    @Test func theCustomFieldStartsWithACustomStatusOnly() {
        #expect(StatusPickerDraft(current: "away").text.isEmpty, "a predefined status leaves the field empty")
        #expect(StatusPickerDraft(current: "").text.isEmpty)
        #expect(StatusPickerDraft(current: "noStatus").text.isEmpty)
        #expect(StatusPickerDraft(current: "🌴 Vacationing").text == "🌴 Vacationing", "the whole status, emoji included")
        #expect(StatusPickerDraft(current: "Working hard").text == "Working hard")
        #expect(StatusPickerDraft(current: "  🎉 Launch day \n").text == "🎉 Launch day", "as stored, trimmed")
    }

    @Test func theCustomFieldIsCappedAtFiftyUTF16Units() {
        var draft = StatusPickerDraft(current: "")
        draft.text = String(repeating: "a", count: 49) + "😀"
        draft.textChanged()
        #expect(draft.text == String(repeating: "a", count: 49), "the emoji is two units and does not fit; it is not split")

        draft.text = String(repeating: "b", count: 80)
        draft.textChanged()
        #expect(draft.text.utf16.count == 50)

        draft.text = String(repeating: "c", count: 48) + "😀"
        draft.textChanged()
        #expect(draft.text.utf16.count == 50, "an emoji that fits stays")
    }

    @Test func aBlankSubmissionIsNothing() {
        var draft = StatusPickerDraft(current: "")
        #expect(draft.submission == nil)
        draft.text = "  \n\t "
        #expect(draft.submission == nil)
        draft.text = "  🎉 Launch day  "
        #expect(draft.submission == "🎉 Launch day", "trimmed")
    }
}
