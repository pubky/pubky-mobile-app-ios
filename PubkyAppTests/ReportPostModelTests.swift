import Foundation
import os
import Testing
@testable import PubkyApp

/// The report flow's rules (web `useReportPost`): an issue, a reason, one POST, and what the sheet shows when it fails.
@MainActor
struct ReportPostModelTests {
    static let web = URL(string: "https://pubky.app")!
    static let postURL = "https://pubky.app/post/authorpubky/0035QM0D00001"

    private func accepting() -> FakeHTTPClient {
        FakeHTTPClient(status: 200, body: Data(#"{"message":"Success"}"#.utf8))
    }

    private func makeModel(_ http: FakeHTTPClient, name: String? = "Satoshi", loadName: @escaping @Sendable () async -> String? = { nil }) -> ReportPostModel {
        let viewer = SupportViewer(pubky: "viewerpubky", knownName: name, avatarURL: nil, loadName: loadName)
        return ReportPostModel(postURL: Self.postURL, viewer: viewer, service: SupportService(http: http, webURL: Self.web))
    }

    /// A model on its reason step with `reason` typed.
    private func typing(_ reason: String, _ http: FakeHTTPClient, name: String? = "Satoshi", loadName: @escaping @Sendable () async -> String? = { nil }) -> ReportPostModel {
        let model = makeModel(http, name: name, loadName: loadName)
        model.selectedIssue = .harassment
        model.continueFromIssue()
        model.updateReason(reason)
        return model
    }

    private func sentFields(_ http: FakeHTTPClient) throws -> [String: String] {
        let body = try #require(http.requests.last?.httpBody)
        return try #require(JSONSerialization.jsonObject(with: body) as? [String: String])
    }

    @Test func continueNeedsAnIssue() {
        let model = makeModel(accepting())
        #expect(!model.canContinue)
        model.continueFromIssue()
        #expect(model.step == .issue, "nothing picked, nowhere to go")
        model.selectedIssue = .violence
        #expect(model.canContinue)
    }

    @Test func continuingWithAnIssueAsksForTheReason() {
        let model = makeModel(accepting())
        model.selectedIssue = .personalInfo
        model.continueFromIssue()
        #expect(model.step == .reason)
        #expect(model.redirect == nil)
    }

    @Test func copyrightOpensTheWebFormAndSendsNothing() {
        let http = accepting()
        let model = makeModel(http)
        model.selectedIssue = .copyright
        model.continueFromIssue()
        #expect(model.redirect == URL(string: "https://pubky.app/copyright"))
        #expect(model.step == .issue)
        #expect(http.requests.isEmpty)
    }

    @Test func aBlankReasonSendsNothing() async {
        let http = accepting()
        let model = typing("  \n ", http)
        #expect(!model.hasContent)
        #expect(!model.canSubmit)
        await model.submit()
        #expect(http.requests.isEmpty)
        #expect(model.step == .reason)
    }

    @Test func theReportCarriesTheTrimmedReasonTheIssueThePostAndTheName() async throws {
        let http = accepting()
        let model = typing("  Spam and threats \n", http)
        await model.submit()
        #expect(http.requests.count == 1)
        #expect(try sentFields(http) == [
            "pubky": "viewerpubky",
            "postUrl": Self.postURL,
            "issueType": "harassment",
            "reason": "Spam and threats",
            "name": "Satoshi",
        ])
        #expect(model.step == .sent)
        #expect(model.errorMessage == nil)
        #expect(!model.isSubmitting)
    }

    @Test func withoutANameItSaysCouldNotLoadProfileAndSendsNothing() async {
        let http = accepting()
        let unknown = typing("Spam", http, name: nil)
        await unknown.submit()
        #expect(unknown.errorMessage == "Could not load profile")
        #expect(unknown.step == .reason)

        let blank = typing("Spam", http, name: "  ", loadName: { "" })
        await blank.submit()
        #expect(blank.errorMessage == "Could not load profile")
        #expect(http.requests.isEmpty)
    }

    @Test func anUnknownNameIsAskedForOnce() async throws {
        let http = accepting()
        let asked = OSAllocatedUnfairLock(initialState: 0)
        let model = typing("Spam", http, name: nil, loadName: {
            asked.withLock { $0 += 1 }
            return "Satoshi"
        })
        await model.loadViewerName()
        #expect(model.viewerName == "Satoshi", "the sheet shows it")
        await model.submit()
        #expect(asked.withLock { $0 } == 1)
        #expect(try sentFields(http)["name"] == "Satoshi")
    }

    @Test func aRefusalKeepsTheReasonAndASecondTrySends() async {
        let attempts = OSAllocatedUnfairLock(initialState: 0)
        let http = FakeHTTPClient { _ in
            let attempt = attempts.withLock { count -> Int in
                count += 1
                return count
            }
            return attempt == 1 ? .http(status: 500, body: Data(#"{"error":"Could not submit report. Try again."}"#.utf8)) : .http(status: 200, body: Data(#"{"message":"Success"}"#.utf8))
        }
        let model = typing("Spam and threats", http)
        await model.submit()
        #expect(model.errorMessage == "Could not submit report. Try again.")
        #expect(model.reason == "Spam and threats")
        #expect(model.step == .reason)
        #expect(!model.isSubmitting)

        await model.submit()
        #expect(model.step == .sent)
        #expect(model.errorMessage == nil)
        #expect(http.requests.count == 2)
    }

    @Test(.timeLimit(.minutes(1))) func aSecondTapWhileSendingSendsNothing() async {
        let http = accepting()
        http.hold { $0.url?.path == "/api/report" }
        let model = typing("Spam", http)
        let first = Task { await model.submit() }
        await http.waitUntilHeld(1)
        #expect(model.isSubmitting)
        #expect(!model.canSubmit)

        await model.submit()
        #expect(http.requests.count == 1)

        http.releaseHeld()
        await first.value
        #expect(model.step == .sent)
        #expect(http.requests.count == 1)
    }

    @Test func theReasonIsClampedAsTyped() {
        let model = typing("", accepting())
        model.updateReason(String(repeating: "a", count: 1200))
        #expect(model.reason.utf16.count == 1000)
        #expect(model.characterCount == 1000)
        model.updateReason("b" + model.reason)
        #expect(model.reason == String(repeating: "a", count: 1000), "a keystroke with no room left is refused")
    }
}
