import Foundation

/// Time rendering for post cards. Formatters are created per call; SwiftUI calls these on the
/// main actor during body evaluation and the cost is negligible at timeline scale.
enum RelativeTime {
    static func date(fromMilliseconds ms: NexusTimestamp) -> Date {
        Date(timeIntervalSince1970: TimeInterval(ms) / 1000)
    }

    /// Figma "Pubky / Post / Time": "now", "5m", "2h", "3d", then an absolute date after a week, in `dateStyle`
    /// (the device's locale, calendar and time zone unless a test pins them).
    static func string(
        fromMilliseconds ms: NexusTimestamp,
        now: Date = Date(),
        dateStyle: Date.FormatStyle = Date.FormatStyle(date: .abbreviated, time: .omitted)
    ) -> String {
        let seconds = max(0, now.timeIntervalSince(date(fromMilliseconds: ms)))
        switch seconds {
        case ..<60: return "now"
        case ..<3600: return "\(Int(seconds / 60))m"
        case ..<86_400: return "\(Int(seconds / 3600))h"
        case ..<(7 * 86_400): return "\(Int(seconds / 86_400))d"
        default: return date(fromMilliseconds: ms).formatted(dateStyle)
        }
    }

    static func accessibleString(fromMilliseconds ms: NexusTimestamp) -> String {
        date(fromMilliseconds: ms).formatted(date: .abbreviated, time: .shortened)
    }
}

extension String {
    /// `h3trk…g7cy`: the web app's short pubky rendering.
    var shortPubky: String {
        guard count > 12 else { return self }
        return "\(prefix(5))…\(suffix(4))"
    }

    /// `pubkyh3trk…`: the key as the web copies it (`withPubkyPrefix`), so a pasted copy is a mention. A legacy `pk:`
    /// key takes the current prefix; a key that has it already, or an empty one, is left as it is.
    var prefixedPubky: String {
        if isEmpty || hasPrefix("pubky") { return self }
        if hasPrefix("pk:") { return "pubky\(dropFirst(3))" }
        return "pubky\(self)"
    }
}
