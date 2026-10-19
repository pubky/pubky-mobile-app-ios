import Foundation
import SwiftUI

/// The body of `POST /api/report` (web `useReportPost`), key for key.
struct PostReport: Encodable, Equatable, Sendable {
    let pubky: String
    let postURL: String
    let issue: ReportIssue
    let reason: String
    let name: String

    private enum CodingKeys: String, CodingKey {
        case pubky
        case postURL = "postUrl"
        case issue = "issueType"
        case reason
        case name
    }
}

/// The body of `POST /api/feedback` (web `useFeedback`).
struct FeedbackMessage: Encodable, Equatable, Sendable {
    let pubky: String
    let comment: String
    let name: String
}

enum SupportOutcome: Equatable, Sendable {
    case sent
    /// What the web's error toast says: the route's `error`, else `Request failed with status <n>`, else (no response)
    /// the form's own fallback.
    case failed(String)
}

/// Reports and feedback through the web app's own routes (`<web>/api/report`, `<web>/api/feedback`), which file them in
/// Pubky's support desk with a server-side token: the app holds no support credential. One POST, no retry, no queue, no
/// session or cookie, like the web's `postJson`. No FFI: an `HTTPClient` call, like the og-metadata proxy.
struct SupportService: Sendable {
    static let requestTimeout: TimeInterval = 30

    let http: any HTTPClient
    /// `AppConfiguration.webURL`.
    let webURL: URL

    var reportURL: URL { webURL.appending(path: "api/report") }
    var feedbackURL: URL { webURL.appending(path: "api/feedback") }

    func submit(_ report: PostReport) async -> SupportOutcome {
        await send(Self.request(to: reportURL, body: report), fallback: SupportRules.reportFallback)
    }

    func submit(_ feedback: FeedbackMessage) async -> SupportOutcome {
        await send(Self.request(to: feedbackURL, body: feedback), fallback: SupportRules.feedbackFallback)
    }

    private func send(_ request: URLRequest, fallback: String) async -> SupportOutcome {
        do {
            let (data, response) = try await http.data(for: request)
            return Self.outcome(status: response.statusCode, body: data)
        } catch {
            return .failed(fallback)
        }
    }

    /// POST, `Content-Type: application/json` (web `JSON_HEADERS`, nothing else), `requestTimeout`, JSON body. The
    /// system's cookie jar is not attached: the web's call carries no cookie of its own.
    static func request(to url: URL, body: some Encodable) -> URLRequest {
        var request = URLRequest(url: url)
        request.httpMethod = "POST"
        request.timeoutInterval = requestTimeout
        request.httpShouldHandleCookies = false
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        // A struct of strings always encodes; the empty body only satisfies the compiler.
        request.httpBody = (try? JSONEncoder().encode(body)) ?? Data()
        return request
    }

    /// 2xx is sent (whatever the body, as `response.ok`); otherwise the body's string `error` when non-empty, else
    /// `statusMessage(status)`.
    static func outcome(status: Int, body: Data) -> SupportOutcome {
        if (200..<300).contains(status) { return .sent }
        let object = try? JSONSerialization.jsonObject(with: body) as? [String: Any]
        if let message = object?["error"] as? String, !message.isEmpty {
            return .failed(message)
        }
        return .failed(SupportRules.statusMessage(status))
    }
}

extension EnvironmentValues {
    /// The support service, installed by the app. `nil` (SwiftUI previews) leaves the forms with nothing to send to.
    @Entry var supportService: SupportService? = nil
}
