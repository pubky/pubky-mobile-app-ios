import Foundation

/// Whether the phone path is offered here (web `getSmsVerificationInfo`): nginx refuses it by the device's country.
enum SmsAvailability: Equatable, Sendable {
    case available
    case geoblocked
    case unavailable
}

enum SendCodeOutcome: Equatable, Sendable {
    case sent
    /// 403: the number is blocked (Homegate, Prelude, or nginx's country block).
    case blocked
    /// 429: a weekly, annual or provider limit. No seconds: pubky.app cannot read `Retry-After` either.
    case rateLimited
    /// Any other status (400, 415, 422, 500 …).
    case failed(status: Int)
    /// No answer: offline, a timeout.
    case unreachable
}

enum ValidateCodeOutcome: Equatable, Sendable {
    /// `homeserverPubky`: the homeserver that minted the code, raw z32 (Homegate reads it from the homeserver's admin
    /// `/info`). Nil when absent or not a string. Only a Debug log reads it.
    case valid(signupCode: String, homeserverPubky: String?)
    /// 200 `{"valid":"false"}`, or valid without a code (web: the same warning).
    case invalid
    /// Any other status, no answer, or a body that is not that JSON (web: thrown).
    case failed
}

/// Homegate's SMS verification (web `HomegateService`, `core/services/homegate/homegate.ts`), the phone path of the web's
/// Fair Access. Plain HTTP, no SDK. One request per call, never retried: a second send_code may text the phone again, and
/// every validate_code uses up one of the session's five tries. No Prelude `dispatchId` (optional; the web sends none when
/// its SDK fails). Error bodies are plain text and are never shown.
struct HomegateService: Sendable {
    /// Each call hashes with Argon2id and calls Prelude.
    static let requestTimeout: TimeInterval = 30

    let http: any HTTPClient
    /// `AppConfiguration.homegateURL`.
    let baseURL: URL

    var infoURL: URL { baseURL.appending(path: "sms_verification/info") }
    var sendCodeURL: URL { baseURL.appending(path: "sms_verification/send_code") }
    var validateCodeURL: URL { baseURL.appending(path: "sms_verification/validate_code") }

    /// `GET /sms_verification/info`. A thrown request, a cancelled one included, is `.unavailable`: the model, not the
    /// service, tells a cancel from an answer.
    func smsAvailability() async -> SmsAvailability {
        do {
            let (_, response) = try await http.data(for: Self.request("GET", to: infoURL, body: nil))
            return Self.availability(status: response.statusCode)
        } catch {
            return .unavailable
        }
    }

    /// `POST /sms_verification/send_code` for an E.164 number.
    func sendCode(to phoneNumber: String) async -> SendCodeOutcome {
        let body = Self.encoded(SendCodeBody(phoneNumber: phoneNumber))
        do {
            let (_, response) = try await http.data(for: Self.request("POST", to: sendCodeURL, body: body))
            return Self.sendOutcome(status: response.statusCode)
        } catch {
            return .unreachable
        }
    }

    /// `POST /sms_verification/validate_code`.
    func validateCode(_ code: String, for phoneNumber: String) async -> ValidateCodeOutcome {
        let body = Self.encoded(ValidateCodeBody(phoneNumber: phoneNumber, code: code))
        do {
            let (data, response) = try await http.data(for: Self.request("POST", to: validateCodeURL, body: body))
            return Self.validateOutcome(status: response.statusCode, body: data)
        } catch {
            return .failed
        }
    }

    /// `method`, `requestTimeout`, `httpShouldHandleCookies = false`; with a body, `Content-Type: application/json` and
    /// nothing else (web `JSON_HEADERS`), as `SupportService.request`.
    static func request(_ method: String, to url: URL, body: Data?) -> URLRequest {
        var request = URLRequest(url: url)
        request.httpMethod = method
        request.timeoutInterval = requestTimeout
        request.httpShouldHandleCookies = false
        if let body {
            request.setValue("application/json", forHTTPHeaderField: "Content-Type")
            request.httpBody = body
        }
        return request
    }

    /// 2xx available, 403 geoblocked, else unavailable.
    static func availability(status: Int) -> SmsAvailability {
        if (200..<300).contains(status) { return .available }
        return status == 403 ? .geoblocked : .unavailable
    }

    /// 2xx sent (web `response.ok`), 403 blocked, 429 rateLimited, else failed(status). Bodies and headers are not read.
    static func sendOutcome(status: Int) -> SendCodeOutcome {
        if (200..<300).contains(status) { return .sent }
        switch status {
        case 403: return .blocked
        case 429: return .rateLimited
        default: return .failed(status: status)
        }
    }

    /// Non-2xx or non-JSON: failed. `valid` is `"true"` or `true` (web `homegate.ts`); then a non-empty string `signupCode`
    /// is valid, with `homeserverPubky` when it is a string, else invalid.
    static func validateOutcome(status: Int, body: Data) -> ValidateCodeOutcome {
        guard (200..<300).contains(status), let answer = try? JSONDecoder().decode(ValidateAnswer.self, from: body) else {
            return .failed
        }
        guard answer.valid, let signupCode = answer.signupCode, !signupCode.isEmpty else { return .invalid }
        return .valid(signupCode: signupCode, homeserverPubky: answer.homeserverPubky)
    }

    /// A struct of strings always encodes; the empty body only satisfies the compiler.
    private static func encoded(_ body: some Encodable) -> Data {
        (try? JSONEncoder().encode(body)) ?? Data()
    }

    private struct SendCodeBody: Encodable {
        let phoneNumber: String
    }

    private struct ValidateCodeBody: Encodable {
        let phoneNumber: String
        let code: String
    }

    /// Homegate's answer: `valid` is the string `"true"` or `"false"` (a bool is read too, as the web does), and what is
    /// missing or of another type is nil.
    private struct ValidateAnswer: Decodable {
        let valid: Bool
        let signupCode: String?
        let homeserverPubky: String?

        private enum CodingKeys: String, CodingKey {
            case valid
            case signupCode
            case homeserverPubky
        }

        init(from decoder: any Decoder) throws {
            let container = try decoder.container(keyedBy: CodingKeys.self)
            if let flag = try? container.decode(Bool.self, forKey: .valid) {
                valid = flag
            } else if let text = try? container.decode(String.self, forKey: .valid) {
                valid = text == "true"
            } else {
                valid = false
            }
            signupCode = try? container.decode(String.self, forKey: .signupCode)
            homeserverPubky = try? container.decode(String.self, forKey: .homeserverPubky)
        }
    }
}
