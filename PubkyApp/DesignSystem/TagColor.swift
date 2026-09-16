import SwiftUI

/// Deterministic tag colour, a port of the web app's `generateRandomColor` (`src/libs/utils/utils.ts`)
/// so a tag looks the same on both platforms. Hashing follows JavaScript semantics exactly:
/// `Array.from(str)` iterates code points and `charCodeAt(0)` yields the first UTF-16 unit of each,
/// `hash << 5` runs on the ToInt32 value, the subtraction on the unwrapped double.
enum TagColor {
    private static let special: [String: String] = [
        "bitcoin": "#FF9900",
        "synonym": "#FF6600",
        "bitkit": "#FF4400",
        "pubky": "#C8FF00",
        "blocktank": "#FFAE00",
        "tether": "#26A17B",
    ]

    static func hex(for label: String) -> String {
        if let fixed = special[label.lowercased()] { return fixed }

        var hash: Double = 0
        for scalar in label.unicodeScalars {
            let unit = scalar.utf16.first ?? 0
            let shifted = Double(toInt32(hash) << 5)
            hash = Double(unit) + (shifted - hash)
        }
        let positive = abs(hash)
        let byte = toInt32(positive) & 0xFF
        let hex = String(format: "%02x", byte)
        let patterns = ["FF00\(hex)", "FF\(hex)00", "\(hex)FF00", "\(hex)00FF", "00\(hex)FF", "00FF\(hex)"]
        let index = Int(positive.truncatingRemainder(dividingBy: Double(patterns.count)))
        return "#" + patterns[index]
    }

    static func color(for label: String) -> Color {
        Color(hex: hex(for: label))
    }

    /// JavaScript `ToInt32`: modulo 2^32 into the signed 32-bit range.
    private static func toInt32(_ value: Double) -> Int32 {
        guard value.isFinite else { return 0 }
        let truncated = value.rounded(.towardZero)
        let modulo = truncated.truncatingRemainder(dividingBy: 4_294_967_296)
        let wrapped = modulo < 0 ? modulo + 4_294_967_296 : modulo
        return Int32(truncatingIfNeeded: UInt32(wrapped))
    }
}

extension Color {
    /// `#RRGGBB` or `#RRGGBBAA`.
    init(hex: String) {
        var text = hex.trimmingCharacters(in: .whitespacesAndNewlines)
        if text.hasPrefix("#") { text.removeFirst() }
        var value: UInt64 = 0
        Scanner(string: text).scanHexInt64(&value)
        let r, g, b, a: Double
        if text.count == 8 {
            r = Double((value >> 24) & 0xFF) / 255
            g = Double((value >> 16) & 0xFF) / 255
            b = Double((value >> 8) & 0xFF) / 255
            a = Double(value & 0xFF) / 255
        } else {
            r = Double((value >> 16) & 0xFF) / 255
            g = Double((value >> 8) & 0xFF) / 255
            b = Double(value & 0xFF) / 255
            a = 1
        }
        self.init(.sRGB, red: r, green: g, blue: b, opacity: a)
    }
}
