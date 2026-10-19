import Foundation
import Testing
@testable import PubkyApp

/// Reports and feedback are one POST to the web app's own routes, the way the web's `postJson` sends them.
struct SupportServiceTests {
    static let web = URL(string: "https://pubky.app")!
    static let report = PostReport(
        pubky: "viewerpubky",
        postURL: "https://pubky.app/post/authorpubky/0035QM0D00001",
        issue: .harassment,
        reason: "Spam and threats",
        name: "Satoshi"
    )
    static let feedback = FeedbackMessage(pubky: "viewerpubky", comment: "Love it", name: "Satoshi")

    private func service(_ http: FakeHTTPClient) -> SupportService {
        SupportService(http: http, webURL: Self.web)
    }

    private func answering(_ status: Int, _ body: String) -> FakeHTTPClient {
        FakeHTTPClient(status: status, body: Data(body.utf8))
    }

    private func fields(of request: URLRequest) throws -> [String: String] {
        let body = try #require(request.httpBody)
        return try #require(JSONSerialization.jsonObject(with: body) as? [String: String])
    }

    @Test func aReportIsOnePOSTToTheReportRouteWithTheWebsFields() async throws {
        let http = answering(200, #"{"message":"Success"}"#)
        let outcome = await service(http).submit(Self.report)
        #expect(outcome == .sent)
        let request = try #require(http.requests.first)
        #expect(http.requests.count == 1)
        #expect(request.url?.absoluteString == "https://pubky.app/api/report")
        #expect(request.httpMethod == "POST")
        #expect(request.value(forHTTPHeaderField: "Content-Type") == "application/json")
        #expect(request.value(forHTTPHeaderField: "Cookie") == nil)
        #expect(!request.httpShouldHandleCookies, "the system's cookie jar is not attached when the request is sent")
        #expect(request.allHTTPHeaderFields == ["Content-Type": "application/json"], "no auth, no session: the one header the web sends")
        #expect(request.timeoutInterval == SupportService.requestTimeout)
        #expect(try fields(of: request) == [
            "pubky": "viewerpubky",
            "postUrl": "https://pubky.app/post/authorpubky/0035QM0D00001",
            "issueType": "harassment",
            "reason": "Spam and threats",
            "name": "Satoshi",
        ])
    }

    @Test func feedbackIsOnePOSTToTheFeedbackRouteWithTheWebsFields() async throws {
        let http = answering(200, #"{"message":"Success"}"#)
        let outcome = await service(http).submit(Self.feedback)
        #expect(outcome == .sent)
        let request = try #require(http.requests.first)
        #expect(http.requests.count == 1)
        #expect(request.url?.absoluteString == "https://pubky.app/api/feedback")
        #expect(request.httpMethod == "POST")
        #expect(request.allHTTPHeaderFields == ["Content-Type": "application/json"])
        #expect(try fields(of: request) == ["pubky": "viewerpubky", "comment": "Love it", "name": "Satoshi"])
    }

    @Test func any2xxIsSent() async {
        #expect(await service(answering(200, #"{"message":"Success"}"#)).submit(Self.report) == .sent)
        #expect(await service(answering(204, "")).submit(Self.report) == .sent)
        #expect(await service(answering(204, "")).submit(Self.feedback) == .sent)
    }

    @Test func aRefusalSaysWhatTheRouteSaid() async {
        let refusal = #"{"error":"Missing required Chatwoot environment variables"}"#
        #expect(await service(answering(500, refusal)).submit(Self.report) == .failed("Missing required Chatwoot environment variables"))
        #expect(await service(answering(500, refusal)).submit(Self.feedback) == .failed("Missing required Chatwoot environment variables"))
    }

    @Test func aRefusalWithoutAMessageSaysTheStatus() async {
        #expect(await service(answering(502, "<html><body>Bad Gateway</body></html>")).submit(Self.report) == .failed("Request failed with status 502"))
        #expect(await service(answering(500, #"{"error":""}"#)).submit(Self.report) == .failed("Request failed with status 500"))
        #expect(await service(answering(404, "")).submit(Self.feedback) == .failed("Request failed with status 404"))
    }

    @Test func noResponseShowsTheFormsOwnFallback() async {
        let http = FakeHTTPClient { _ in .failure }
        #expect(await service(http).submit(Self.report) == .failed("Could not submit report. Try again."))
        #expect(await service(http).submit(Self.feedback) == .failed("Could not submit feedback. Try again."))
    }
}
