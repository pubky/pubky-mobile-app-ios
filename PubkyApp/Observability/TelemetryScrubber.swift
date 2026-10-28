import Foundation

/// Redacts what identifies a user from text that leaves the device as diagnostics: pubky keys and URIs,
/// homeserver hosts, email addresses and phone numbers. The same patterns and placeholders as the web app's
/// `sentry.constants.ts`, so an issue reads the same from either client.
enum TelemetryScrubber {
    static let pubkyRedacted = "[redacted: pubky identifier]"
    static let emailRedacted = "[redacted: email]"
    static let phoneRedacted = "[redacted: phone]"
    static let sensitiveValueRedacted = "[redacted: sensitive field]"

    private static let z32 = "ybndrfg8ejkmcpqxot1uwisza345h769"

    /// Applied in order: the URI forms first, so a key inside one is redacted with its whole URI.
    // NSRegularExpression is immutable and documented as safe to use from any thread.
    nonisolated(unsafe) private static let patterns: [(regex: NSRegularExpression, replacement: String)] = {
        let sources: [(pattern: String, replacement: String)] = [
            (#"\bpubky://[^\s"'<>]+"#, pubkyRedacted),
            (#"\bhttps?://_pubky\.[^\s"'<>]+"#, pubkyRedacted),
            ("\\bpubky[\(z32)]{52}(?:/[^\\s\"'<>]*)?", pubkyRedacted),
            ("\\b[\(z32)]{52}\\b", pubkyRedacted),
            (#"\b[A-Z0-9._%+-]+@[A-Z0-9.-]+\.[A-Z]{2,}\b"#, emailRedacted),
            (#"\+?\d[\d\s().-]{7,}\d"#, phoneRedacted),
        ]
        // The patterns are literals; a typo is a programming error that TelemetryScrubberTests catches.
        return sources.map { (try! NSRegularExpression(pattern: $0.pattern, options: [.caseInsensitive]), $0.replacement) }
    }()

    /// Keys whose whole value is redacted, compared lowercased with everything but letters and digits removed.
    private static let sensitiveKeys: Set<String> = [
        "avatar", "bio", "displayname", "email", "file", "firstname", "image", "lastname", "name", "phone",
        "phonenumber", "publickey", "pubky", "signature", "user", "userid", "username",
        "author", "authorid", "followee", "follower", "mutee", "muter", "taggerid",
    ]

    static func scrub(_ text: String) -> String {
        patterns.reduce(text) { result, entry in
            entry.regex.stringByReplacingMatches(
                in: result,
                range: NSRange(result.startIndex..., in: result),
                withTemplate: NSRegularExpression.escapedTemplate(for: entry.replacement)
            )
        }
    }

    static func isSensitiveKey(_ key: String) -> Bool {
        sensitiveKeys.contains(String(key.lowercased().unicodeScalars.filter(CharacterSet.alphanumerics.contains)))
    }

    /// Redacts sensitive keys outright and scrubs every string below the others.
    static func scrub(_ dictionary: [String: Any]) -> [String: Any] {
        dictionary.reduce(into: [:]) { result, entry in
            result[entry.key] = isSensitiveKey(entry.key) ? sensitiveValueRedacted : scrub(value: entry.value)
        }
    }

    private static func scrub(value: Any) -> Any {
        switch value {
        case let string as String: scrub(string)
        case let dictionary as [String: Any]: scrub(dictionary)
        case let array as [Any]: array.map(scrub(value:))
        default: value
        }
    }
}
