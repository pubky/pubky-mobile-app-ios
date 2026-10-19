import Foundation

/// Web `REPORT_ISSUE_TYPES` and `REPORT_ISSUE_LABELS` (`pipes/report/report.constants.ts`), in the web's order. The raw
/// value is what the report route validates and files.
enum ReportIssue: String, CaseIterable, Identifiable, Codable, Sendable {
    case personalInfo = "personal-info"
    case hateSpeech = "hate-speech"
    case harassment
    case childAbuse = "child-abuse"
    case terrorism
    case violence
    case illegalSales = "illegal-sales"
    case sexualContent = "sexual-content"
    case copyright

    var id: String { rawValue }

    var label: String {
        switch self {
        case .personalInfo: return "Personal Info Leak"
        case .hateSpeech: return "Hate or Threatening Speech"
        case .harassment: return "Harassment or Targeted"
        case .childAbuse: return "Child Sexual Abuse or Exploitation"
        case .terrorism: return "Promotion of Terrorism"
        case .violence: return "Graphic or Criminal Violence"
        case .illegalSales: return "Illegal Sales or Criminal"
        case .sexualContent: return "Non-consensual or Criminal Sexual Content"
        case .copyright: return "Copyright Infringement"
        }
    }
}

/// The web's rules and copy for the two support forms (report a post, send feedback).
enum SupportRules {
    /// Web `REPORT_REASON_MAX_LENGTH` and `FEEDBACK_MAX_CHARACTER_LENGTH`: the textarea's `maxLength`, in UTF-16 units.
    static let maxLength = 1000

    /// `text`, the field after an edit of `old`, kept to `maxLength` UTF-16 units as the textarea's `maxLength` stops
    /// input: only what the edit inserted (between the start and the end the two share, compared by Unicode scalar, so a
    /// mark that joins the character before it counts as inserted) is cut, by whole `Character`s from its end, so a paste
    /// is cut to fit and a keystroke with no room left is refused. Unchanged when it fits.
    static func clamped(_ text: String, editing old: String) -> String {
        guard text.utf16.count > maxLength else { return text }
        let before = Array(old.unicodeScalars)
        let after = Array(text.unicodeScalars)
        let prefix = zip(before, after).prefix { $0 == $1 }.count
        let suffix = zip(before[prefix...].reversed(), after[prefix...].reversed()).prefix { $0 == $1 }.count
        let tail = String(String.UnicodeScalarView(after[(after.count - suffix)...]))
        var kept = String(String.UnicodeScalarView(after[..<prefix]))
        var units = kept.utf16.count + tail.utf16.count
        for character in String(String.UnicodeScalarView(after[prefix..<(after.count - suffix)])) {
            units += String(character).utf16.count
            if units > maxLength { break }
            kept.append(character)
        }
        return kept + tail
    }

    /// Web `getCharacterCount`: code points (`Array.from(text).length`).
    static func characterCount(_ text: String) -> Int {
        text.unicodeScalars.count
    }

    /// Where "Copyright Infringement" goes (web `router.push('/copyright')`).
    static func copyrightURL(webURL: URL) -> URL {
        webURL.appending(path: "copyright")
    }

    /// The web's toast when the viewer's key or profile name is not known.
    static let profileMissing = "Could not load profile"
    static let reportFallback = "Could not submit report. Try again."
    static let feedbackFallback = "Could not submit feedback. Try again."

    /// Web `getErrorMessage`'s fallback, for a refusal whose body says nothing.
    static func statusMessage(_ status: Int) -> String {
        "Request failed with status \(status)"
    }
}
