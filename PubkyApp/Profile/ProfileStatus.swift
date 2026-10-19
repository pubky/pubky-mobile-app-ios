import Foundation

/// A profile's status the way the web reads it (`libs/status/status.ts`, `status.constants.ts` and the picker's
/// `StatusPickerContent.constants.ts`). Pure: no IO, no state.
///
/// A status is stored as text in `profile.json`: one of the predefined keys (`away`), or free text that may carry an
/// emoji (`🎉 Launch day`).
enum ProfileStatus {
    /// Web `ParsedStatus`.
    struct Parsed: Equatable, Sendable {
        let emoji: String
        let text: String
        let isCustom: Bool
        /// The predefined key, nil for a custom status.
        let key: String?
    }

    /// One of the statuses the picker offers.
    struct Option: Equatable, Identifiable, Sendable {
        /// What is written to `profile.json`.
        let value: String
        let label: String
        /// Empty for `noStatus`, which the picker draws as an empty circle.
        let emoji: String

        var id: String { value }
    }

    /// Web `DEFAULT_STATUS`.
    static let defaultKey = "noStatus"

    /// Web `STATUS_LABELS`, with `loading`, which is read but not offered.
    static let labels: [String: String] = [
        "available": "Available",
        "away": "Away",
        "vacationing": "Vacationing",
        "working": "Working",
        "traveling": "Traveling",
        "celebrating": "Celebrating",
        "sick": "Sick",
        "noStatus": "No Status",
        "loading": "Loading",
    ]

    /// Web `STATUS_EMOJIS`; `noStatus` has none.
    static let emojis: [String: String] = [
        "available": "\u{1F44B}",
        "away": "\u{1F553}",
        "vacationing": "\u{1F334}",
        // 👨‍💻: man, zero-width joiner, laptop.
        "working": "\u{1F468}\u{200D}\u{1F4BB}",
        // ✈️: airplane with the emoji variation selector.
        "traveling": "\u{2708}\u{FE0F}",
        "celebrating": "\u{1F942}",
        "sick": "\u{1F912}",
        "noStatus": "",
        "loading": "\u{23F3}",
    ]

    /// Web `STATUS_OPTIONS`: what the picker offers, in order.
    static let options: [Option] = ["available", "away", "vacationing", "working", "traveling", "celebrating", "sick", "noStatus"].map {
        Option(value: $0, label: labels[$0] ?? $0, emoji: emojis[$0] ?? "")
    }

    /// `userStatusMaxLength` from `pubky-app-specs` (web `USER_STATUS_MAX_LENGTH`), read once so a specs bump follows.
    static let maxLength: Int = ComposeRules.specsLimit("userStatusMaxLength") ?? 50

    /// Web `EMOJI_REGEX`: a pair of regional indicators (a flag), or a pictograph followed by any number of skin tones,
    /// variation selectors (U+FE0F) and joined pictographs (U+200D).
    private static let emojiPattern = try! NSRegularExpression(
        pattern: #"\p{Regional_Indicator}\p{Regional_Indicator}|\p{Extended_Pictographic}(?:\p{Emoji_Modifier}|\x{FE0F}|\x{200D}\p{Extended_Pictographic})*"#
    )

    /// Web `parseStatus`. nil or "" is the default status.
    static func parse(_ status: String?) -> Parsed {
        guard let status, !status.isEmpty else { return defaultParsed }
        let source = status as NSString
        let whole = NSRange(location: 0, length: source.length)
        if let first = emojiPattern.firstMatch(in: status, range: whole) {
            let rest = emojiPattern.stringByReplacingMatches(in: status, range: whole, withTemplate: "")
            let text = ProfileFormRules.trimmed(rest)
            return Parsed(emoji: source.substring(with: first.range), text: text.isEmpty ? (labels[defaultKey] ?? "") : text, isCustom: true, key: nil)
        }
        if let label = labels[status] {
            return Parsed(emoji: emojis[status] ?? "", text: label, isCustom: false, key: status)
        }
        return Parsed(emoji: "", text: status, isCustom: true, key: nil)
    }

    /// The line under another profile's pills (and the own profile's while `FeatureFlags.profileStatus` is off): the
    /// emoji and the text, or the text alone when there is no emoji. nil for the default status (none, or `noStatus`).
    static func line(_ status: String?) -> String? {
        let parsed = parse(status)
        guard parsed.key != defaultKey else { return nil }
        return parsed.emoji.isEmpty ? parsed.text : "\(parsed.emoji) \(parsed.text)"
    }

    /// Web `!isCustomStatus && currentStatus === option.value`: only a stored predefined key selects its option. No
    /// status at all selects nothing, not even `noStatus`.
    static func isSelected(_ value: String, current: String) -> Bool {
        !parse(current).isCustom && current == value
    }

    private static var defaultParsed: Parsed {
        Parsed(emoji: emojis[defaultKey] ?? "", text: labels[defaultKey] ?? "", isCustom: false, key: defaultKey)
    }
}

/// The picker's custom field (web `StatusPickerContent`'s custom part). Unlike the web, which keeps the emoji in a
/// slot of its own, the field holds the whole status, so the emoji comes from the keyboard.
struct StatusPickerDraft: Equatable, Sendable {
    var text: String

    /// Seeded with the current status when it is a custom one (as stored, trimmed), else empty: the web seeds its field
    /// only for a custom status too.
    init(current: String) {
        text = ProfileStatus.parse(current).isCustom ? ProfileFormRules.trimmed(current) : ""
    }

    /// Web `maxLength` on the field: the text is cut to `ProfileStatus.maxLength` UTF-16 units, like HTML.
    mutating func textChanged() {
        text = ProfileFormRules.capped(text, to: ProfileStatus.maxLength)
    }

    /// Web `handleCustomStatusSave`: the trimmed text, nil when it is blank.
    var submission: String? {
        let value = ProfileFormRules.trimmed(text)
        return value.isEmpty ? nil : value
    }
}
