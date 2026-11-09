import Foundation

/// Why an SDK response could not be turned into a typed value.
enum SDKFailure: Error, Equatable, Sendable {
    /// The SDK reported an error (`"true"` at index 0). `message` is the SDK's own text.
    case sdk(message: String)
    /// The array was not `[flag, payload]` with `flag` in `{"true", "false"}`.
    case malformedResponse
    /// The payload was not the JSON or URL the caller expected.
    case malformedPayload(String)
}

/// Pure decoding of the `[String]` responses produced by pubky-core-ffi.
///
/// Every generated function returns `[error.to_string(), payload]`: index 0 is the literal
/// `"true"` when the call failed and `"false"` when it succeeded.
enum SDKResponseDecoder {
    /// Splits the response into its payload or the SDK's error message.
    static func payload(from raw: [String]) -> Result<String, SDKFailure> {
        guard raw.count == 2 else { return .failure(.malformedResponse) }
        switch raw[0] {
        case "false": return .success(raw[1])
        case "true": return .failure(.sdk(message: raw[1]))
        default: return .failure(.malformedResponse)
        }
    }

    /// The homeserver key returned by `getHomeserver`: a bare z-base32 public key.
    static func homeserver(from raw: [String]) -> Result<String, SDKFailure> {
        payload(from: raw).flatMap { key in
            Z32PublicKey.isValid(key) ? .success(key) : .failure(.malformedPayload("homeserver key"))
        }
    }

    /// The HTTPS records of the JSON returned by `resolveHttps`, in the order the packet lists them.
    static func httpsRecords(from raw: [String]) -> Result<[HTTPSRecord], SDKFailure> {
        payload(from: raw).flatMap { json in
            guard let data = json.data(using: .utf8),
                  let decoded = try? JSONDecoder().decode(HTTPSResolution.self, from: data)
            else {
                return .failure(.malformedPayload("HTTPS records JSON"))
            }
            return .success(decoded.httpsRecords)
        }
    }

    private struct HTTPSResolution: Decodable {
        let httpsRecords: [HTTPSRecord]

        enum CodingKeys: String, CodingKey {
            case httpsRecords = "https_records"
        }
    }
}

/// One HTTPS (SVCB) record of a signed packet, as pubky-core-ffi `resolve_https` renders it. Only the port (key 3)
/// and ALPN (key 1) parameters are rendered; others, such as the testnet's private HTTP port, are dropped upstream.
struct HTTPSRecord: Decodable, Equatable, Sendable {
    let name: String
    let priority: Int
    let target: String
    let port: Int?
    let alpn: [String]?

    init(name: String, priority: Int, target: String, port: Int? = nil, alpn: [String]? = nil) {
        self.name = name
        self.priority = priority
        self.target = target
        self.port = port
        self.alpn = alpn
    }
}

/// A Pubky public key in its bare form: 52 characters of the z-base32 alphabet, no `pubky` prefix.
enum Z32PublicKey {
    static let alphabet = Set("ybndrfg8ejkmcpqxot1uwisza345h769")

    static func isValid(_ text: String) -> Bool {
        text.count == 52 && text.allSatisfy { alphabet.contains($0) }
    }
}

/// The HTTP status inside an FFI error message, when the homeserver answered with one.
///
/// Pinned to pubky 0.10 `RequestError::Server`, displayed as `"Server responded with an error: {status} - {message}"`
/// (`errors.rs:129`), where `{status}` is `reqwest::StatusCode`'s display (`"404 Not Found"`). The FFI wraps it, e.g.
/// `"Failed to put: Request failed: Server responded with an error: 404 Not Found - Not found"`. No status (a
/// transport error, a PKARR failure, a refused session import without a response) is `nil`. Re-check on every SDK pin
/// bump.
enum FFIHTTPStatus {
    static let marker = "Server responded with an error: "

    static func parse(_ message: String) -> Int? {
        guard let range = message.range(of: marker) else { return nil }
        let digits = message[range.upperBound...].prefix { $0.isASCII && $0.isNumber }
        guard digits.count == 3, let status = Int(digits), (100...599).contains(status) else { return nil }
        return status
    }
}
