import Foundation
import os
import Testing
@testable import PubkyApp

/// The feedback form's rules (web `useFeedback`): some text, one POST, and what the sheet shows when it fails.
@MainActor
struct FeedbackModelTests {
    static let web = URL(string: "https://pubky.app")!

    private func accepting() -> FakeHTTPClient {
        FakeHTTPClient(status: 200, body: Data(#"{"message":"Success"}"#.utf8))
    }

    private func makeModel(_ http: FakeHTTPClient, name: String? = "Satoshi", loadName: @escaping @Sendable () async -> String? = { nil }) -> FeedbackModel {
        let viewer = SupportViewer(pubky: "viewerpubky", knownName: name, avatarURL: nil, loadName: loadName)
        return FeedbackModel(viewer: viewer, service: SupportService(http: http, webURL: Self.web))
    }

    private func sentFields(_ http: FakeHTTPClient) throws -> [String: String] {
        let body = try #require(http.requests.last?.httpBody)
        return try #require(JSONSerialization.jsonObject(with: body) as? [String: String])
    }

    @Test func theMessageCarriesTheTrimmedTextAndTheName() async throws {
        let http = accepting()
        let model = makeModel(http)
        model.updateText("  Love the app \n")
        await model.submit()
        #expect(http.requests.count == 1)
        #expect(http.requests.first?.url?.absoluteString == "https://pubky.app/api/feedback")
        #expect(try sentFields(http) == ["pubky": "viewerpubky", "comment": "Love the app", "name": "Satoshi"])
        #expect(model.isSent)
        #expect(model.errorMessage == nil)
    }

    @Test func blankTextSendsNothing() async {
        let http = accepting()
        let model = makeModel(http)
        model.updateText("  \n ")
        #expect(!model.hasContent)
        #expect(!model.canSubmit)
        await model.submit()
        #expect(http.requests.isEmpty)
        #expect(!model.isSent)
    }

    @Test func withoutANameItSaysCouldNotLoadProfileAndSendsNothing() async {
        let http = accepting()
        let unknown = makeModel(http, name: nil)
        unknown.updateText("Hello")
        await unknown.submit()
        #expect(unknown.errorMessage == "Could not load profile")

        let blank = makeModel(http, name: " ", loadName: { "  " })
        blank.updateText("Hello")
        await blank.submit()
        #expect(blank.errorMessage == "Could not load profile")
        #expect(http.requests.isEmpty)
        #expect(!blank.isSent)
    }

    @Test func anUnknownNameIsAskedForOnce() async throws {
        let http = accepting()
        let asked = OSAllocatedUnfairLock(initialState: 0)
        let model = makeModel(http, name: nil, loadName: {
            asked.withLock { $0 += 1 }
            return "Satoshi"
        })
        model.updateText("Hello")
        await model.loadViewerName()
        await model.submit()
        #expect(asked.withLock { $0 } == 1)
        #expect(try sentFields(http)["name"] == "Satoshi")
    }

    @Test func aRefusalKeepsTheTextAndASecondTrySends() async {
        let attempts = OSAllocatedUnfairLock(initialState: 0)
        let http = FakeHTTPClient { _ in
            let attempt = attempts.withLock { count -> Int in
                count += 1
                return count
            }
            return attempt == 1 ? .http(status: 500, body: Data(#"{"error":"Could not submit feedback. Try again."}"#.utf8)) : .http(status: 200, body: Data(#"{"message":"Success"}"#.utf8))
        }
        let model = makeModel(http)
        model.updateText("Hello")
        await model.submit()
        #expect(model.errorMessage == "Could not submit feedback. Try again.")
        #expect(model.text == "Hello")
        #expect(!model.isSent)
        #expect(!model.isSubmitting)

        await model.submit()
        #expect(model.isSent)
        #expect(model.errorMessage == nil)
        #expect(http.requests.count == 2)
    }

    @Test func noResponseShowsTheFeedbackFallback() async {
        let model = makeModel(FakeHTTPClient { _ in .failure })
        model.updateText("Hello")
        await model.submit()
        #expect(model.errorMessage == "Could not submit feedback. Try again.")
        #expect(model.text == "Hello")
    }

    @Test(.timeLimit(.minutes(1))) func aSecondTapWhileSendingSendsNothing() async {
        let http = accepting()
        http.hold { $0.url?.path == "/api/feedback" }
        let model = makeModel(http)
        model.updateText("Hello")
        let first = Task { await model.submit() }
        await http.waitUntilHeld(1)
        #expect(model.isSubmitting)
        #expect(!model.canSubmit)

        await model.submit()
        #expect(http.requests.count == 1)

        http.releaseHeld()
        await first.value
        #expect(model.isSent)
        #expect(http.requests.count == 1)
    }

    @Test func theCounterAppearsOnceSomethingIsTyped() {
        let model = makeModel(accepting())
        #expect(model.characterCount == nil)
        model.updateText("a")
        #expect(model.characterCount == 1)
        model.updateText(" ")
        #expect(model.characterCount == 1, "the web shows it for any text, spaces too")
    }

    @Test func closingAsksOnlyWhileUnsentTextIsThere() async {
        let model = makeModel(accepting())
        #expect(!model.asksBeforeClosing)
        model.updateText("  ")
        #expect(!model.asksBeforeClosing, "spaces alone are nothing to lose")
        model.updateText("Hello")
        #expect(model.asksBeforeClosing)
        await model.submit()
        #expect(!model.asksBeforeClosing, "once sent there is nothing to lose")
    }

    @Test func theTextIsClampedAsTyped() {
        let model = makeModel(accepting())
        model.updateText(String(repeating: "a", count: 1200))
        #expect(model.text.utf16.count == 1000)
        model.updateText("b" + model.text)
        #expect(model.text == String(repeating: "a", count: 1000), "a keystroke with no room left is refused")
    }
}
