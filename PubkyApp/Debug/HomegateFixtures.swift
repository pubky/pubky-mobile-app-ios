#if DEBUG
import Foundation

/// The fake Homegate for fixture runs (`-uiFixture`, UI tests): a fixture run never texts a real phone, even with
/// -uiLiveViewer. A Debug run without a fixture is a real session and uses the live Homegate, as `SupportService` does.
enum HomegateFixtures {
    /// The code the fake accepts; any other six digits is a wrong code.
    static let code = "123456"
    /// A made-up invite code in the homeserver's XXXX-XXXX-XXXX shape.
    static let signupCode = "TEST-0000-0000"

    /// `info`: nil (200), "geoblocked" (403), "unavailable" (500). `failSend`: nil, "blocked" (403 "Phone number blocked for
    /// verification"), "rateLimited" (429 "External service rate limit exceeded"). Anything else: 404.
    static func responder(info: String?, failSend: String?) -> @Sendable (URLRequest) -> FakeHTTPClient.Response {
        { request in
            let method = request.httpMethod ?? "GET"
            switch (method, request.url?.path ?? "") {
            case ("GET", "/sms_verification/info"):
                switch info {
                case "geoblocked": return .http(status: 403, body: Data())
                case "unavailable": return .http(status: 500, body: Data())
                default: return .http(status: 200, body: Data())
                }
            case ("POST", "/sms_verification/send_code"):
                switch failSend {
                case "blocked": return .http(status: 403, body: Data("Phone number blocked for verification".utf8))
                case "rateLimited": return .http(status: 429, body: Data("External service rate limit exceeded".utf8))
                default: return .http(status: 200, body: Data())
                }
            case ("POST", "/sms_verification/validate_code"):
                let fields = request.httpBody.flatMap { try? JSONSerialization.jsonObject(with: $0) as? [String: Any] }
                guard fields?["code"] as? String == code else {
                    return .http(status: 200, body: NexusFixtures.data(["valid": "false"]))
                }
                return .http(status: 200, body: NexusFixtures.data([
                    "valid": "true",
                    "signupCode": signupCode,
                    "homeserverPubky": AppConfiguration.production.homeserver,
                ]))
            default:
                return .http(status: 404, body: Data())
            }
        }
    }
}
#endif
