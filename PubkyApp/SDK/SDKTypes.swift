import Foundation

/// One HTTPS (SVCB) record of a signed packet, as the crate's `resolve_https_records` returns it. Of the SvcParams only the
/// port (key 3) is kept; others, such as the testnet's private HTTP port, are dropped in the crate.
struct HTTPSRecord: Equatable, Sendable {
    let name: String
    let priority: Int
    let target: String
    let port: Int?

    init(name: String, priority: Int, target: String, port: Int? = nil) {
        self.name = name
        self.priority = priority
        self.target = target
        self.port = port
    }
}

/// A Pubky public key in its bare form: 52 characters of the z-base32 alphabet, no `pubky` prefix.
enum Z32PublicKey {
    static let alphabet = Set("ybndrfg8ejkmcpqxot1uwisza345h769")

    static func isValid(_ text: String) -> Bool {
        text.count == 52 && text.allSatisfy { alphabet.contains($0) }
    }
}

/// The HTTP status in a `SocialWriteError.homeserver` message, when the homeserver answered with one.
///
/// The app writes this itself: `SocialWriteError` puts the crate's status after `marker`, so what reads it can stay on one
/// `httpStatus`. No status (a transport error, a PKARR failure) is `nil`.
enum FFIHTTPStatus {
    static let marker = "Server responded with an error: "

    static func parse(_ message: String) -> Int? {
        guard let range = message.range(of: marker) else { return nil }
        let digits = message[range.upperBound...].prefix { $0.isASCII && $0.isNumber }
        guard digits.count == 3, let status = Int(digits), (100...599).contains(status) else { return nil }
        return status
    }
}
