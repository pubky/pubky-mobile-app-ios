import Foundation

/// Time rendering for post cards. Formatters are created per call; SwiftUI calls these on the
/// main actor during body evaluation and the cost is negligible at timeline scale.
enum RelativeTime {
    static func date(fromMilliseconds ms: NexusTimestamp) -> Date {
        Date(timeIntervalSince1970: TimeInterval(ms) / 1000)
    }

    /// "5m ago", "2h ago", falling back to an absolute date after a week.
    static func string(fromMilliseconds ms: NexusTimestamp, now: Date = Date()) -> String {
        let date = date(fromMilliseconds: ms)
        if now.timeIntervalSince(date) > 7 * 24 * 3600 {
            return accessibleString(fromMilliseconds: ms)
        }
        let formatter = RelativeDateTimeFormatter()
        formatter.unitsStyle = .abbreviated
        formatter.dateTimeStyle = .numeric
        return formatter.localizedString(for: date, relativeTo: now)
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
}
