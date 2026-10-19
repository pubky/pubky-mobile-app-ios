import Foundation
import os
import Testing
@testable import PubkyApp

private let infoPath = "/sms_verification/info"
private let sendPath = "/sms_verification/send_code"
private let validatePath = "/sms_verification/validate_code"

private func answer(_ status: Int, _ body: String = "") -> FakeHTTPClient.Response {
    .http(status: status, body: Data(body.utf8))
}

/// The fake Homegate: the answers queued for a route come in order, and the last one repeats. Unqueued, a route answers as
/// Homegate does when all is well.
final class HomegateScript: Sendable {
    private struct Queues {
        var info: [FakeHTTPClient.Response] = [answer(200)]
        var send: [FakeHTTPClient.Response] = [answer(200)]
        var validate: [FakeHTTPClient.Response] = [answer(200, Fixture.validAnswer())]
    }

    private let queues = OSAllocatedUnfairLock(initialState: Queues())

    func setInfo(_ responses: FakeHTTPClient.Response...) { queues.withLock { $0.info = responses } }
    func setSend(_ responses: FakeHTTPClient.Response...) { queues.withLock { $0.send = responses } }
    func setValidate(_ responses: FakeHTTPClient.Response...) { queues.withLock { $0.validate = responses } }

    func respond(_ request: URLRequest) -> FakeHTTPClient.Response {
        queues.withLock { queues in
            switch request.url?.path ?? "" {
            case infoPath: return Self.next(&queues.info)
            case sendPath: return Self.next(&queues.send)
            case validatePath: return Self.next(&queues.validate)
            default: return answer(404)
            }
        }
    }

    private static func next(_ queue: inout [FakeHTTPClient.Response]) -> FakeHTTPClient.Response {
        queue.count > 1 ? queue.removeFirst() : queue[0]
    }
}

/// The waits between the info check's retries, recorded and not slept.
final class RecordedWaits: Sendable {
    private let durations = OSAllocatedUnfairLock(initialState: [Duration]())
    var requested: [Duration] { durations.withLock { $0 } }
    var sleep: DebounceSleep { { [self] duration in durations.withLock { $0.append(duration) } } }
}

/// Test data, outside the `@MainActor` suite so `@Test(arguments:)` and the `@Sendable` closures can read it.
private enum Fixture {
    static let homeserver = AppConfiguration.production.homeserver
    /// What Homegate says minted the code: another valid key, so the configured one is proven to win.
    static let servedHomeserver = SDKFixtures.pubky
    static let signupCode = "TEST-0000-0000"
    static let typedNumber = "+1 201 555 0123"
    static let number = "+12015550123"
    static let now = Date(timeIntervalSince1970: 1_790_000_000)

    static func validAnswer(signupCode: String = Fixture.signupCode) -> String {
        #"{"valid":"true","signupCode":"\#(signupCode)","homeserverPubky":"\#(servedHomeserver)"}"#
    }

    /// What Homegate answers to a send, and the web's toast for it.
    static let sendFailures: [(FakeHTTPClient.Response, String)] = [
        (answer(403), "This phone number cannot be used for verification."),
        (answer(429), "Too many verification attempts"),
        (answer(500), "Could not send verification code. Try again later."),
        (.failure, "Phone verification failed. Try again."),
    ]

    static let failedChecks: [FakeHTTPClient.Response] = [answer(422), answer(429), answer(500), .failure]

    static let spentOnlyWithASession: [(String, Bool)] = [
        ("onboarding", true),
        ("authenticated", true),
        ("restoring", false),
        ("signedOut", false),
        ("waiting", false),
        ("finishingPrevious", false),
        ("restoreFailed", false),
        ("unsupportedSession", false),
    ]

    /// Saved invites the model must not offer again: too old, for another homeserver, and one no link can carry.
    static let unusableInvites: [PendingInvite] = [
        PendingInvite(homeserver: homeserver, code: signupCode, savedAt: now.addingTimeInterval(-(PendingInvite.maxAge + 1))),
        PendingInvite(homeserver: SDKFixtures.pubky, code: signupCode, savedAt: now),
        PendingInvite(homeserver: homeserver, code: "AB CD", savedAt: now),
    ]
}

@MainActor
struct FairAccessModelTests {
    @MainActor
    struct Harness {
        let script: HomegateScript
        let http: FakeHTTPClient
        let clock: ManualDeadlineClock
        let invites: InMemoryPendingInviteStore
        let waits: RecordedWaits
        let model: FairAccessModel

        init(saved: PendingInvite? = nil, sleep: DebounceSleep? = nil) {
            let script = HomegateScript()
            let http = FakeHTTPClient { script.respond($0) }
            let clock = ManualDeadlineClock()
            let invites = InMemoryPendingInviteStore(initial: saved)
            let waits = RecordedWaits()
            self.script = script
            self.http = http
            self.clock = clock
            self.invites = invites
            self.waits = waits
            model = FairAccessModel(
                homegate: HomegateService(http: http, baseURL: AppConfiguration.production.homegateURL),
                homeserver: Fixture.homeserver,
                clock: clock,
                invites: invites,
                now: { Fixture.now },
                sleep: sleep ?? waits.sleep
            )
        }

        /// The requests to one route.
        func requests(to path: String) -> [URLRequest] {
            http.requests.filter { $0.url?.path == path }
        }

        /// The phone step, as "Receive Code" opens it.
        func openPhoneStep() async {
            await model.loadAvailability()
            model.receiveCode()
        }

        /// The code step, after a number was typed and sent.
        func openCodeStep() async {
            await openPhoneStep()
            model.updatePhoneInput(Fixture.typedNumber)
            await model.sendCode()
        }

        /// Install, after a valid code.
        func openInstall() async {
            await openCodeStep()
            model.updateCode("123456")
            await model.verifyCode()
        }
    }

    private func body(of request: URLRequest) throws -> [String: String] {
        let data = try #require(request.httpBody)
        return try #require(JSONSerialization.jsonObject(with: data) as? [String: String])
    }

    // MARK: Selection

    @Test(.timeLimit(.minutes(1))) func theSmsCardWaitsForTheAvailability() async {
        let h = Harness()
        h.http.hold(matching: { $0.url?.path == infoPath })
        let task = Task { await h.model.loadAvailability() }
        await h.http.waitUntilHeld(1)
        #expect(h.model.availability == nil, "the skeleton shows while the check runs")

        h.http.releaseHeld()
        await task.value
        #expect(h.model.availability == .available)
        #expect(h.http.requests.count == 1)

        await h.model.loadAvailability()
        #expect(h.http.requests.count == 1, "an answer is kept for the model")
    }

    @Test func aGeoblockedCountryCannotReceiveACode() async {
        let h = Harness()
        h.script.setInfo(answer(403))
        await h.model.loadAvailability()
        #expect(h.model.availability == .geoblocked)

        h.model.receiveCode()
        #expect(h.model.step == .selection)

        await h.model.loadAvailability()
        #expect(h.http.requests.count == 1, "the 403 is kept, as the web caches it")
    }

    @Test func anUnavailableCheckIsRetriedAsTheWebDoes() async {
        let always = Harness()
        always.script.setInfo(answer(500))
        await always.model.loadAvailability()
        #expect(always.http.requests.count == 4)
        #expect(always.waits.requested == [.seconds(1), .seconds(2), .seconds(4)])
        #expect(always.model.availability == .unavailable)

        let recovers = Harness()
        recovers.script.setInfo(answer(500), answer(200))
        await recovers.model.loadAvailability()
        #expect(recovers.http.requests.count == 2)
        #expect(recovers.waits.requested == [.seconds(1)])
        #expect(recovers.model.availability == .available)

        let geoblocked = Harness()
        geoblocked.script.setInfo(answer(403))
        await geoblocked.model.loadAvailability()
        #expect(geoblocked.http.requests.count == 1, "a 403 is an answer, not retried")
        #expect(geoblocked.waits.requested.isEmpty)
    }

    @Test(.timeLimit(.minutes(1))) func anUnavailableCheckIsTriedAgainOnReturn() async {
        let h = Harness()
        h.script.setInfo(answer(500))
        await h.model.loadAvailability()
        #expect(h.model.availability == .unavailable)
        #expect(h.http.requests.count == 4)

        // Selection appears again, and Homegate has recovered.
        h.script.setInfo(answer(200))
        h.http.hold(matching: { $0.url?.path == infoPath })
        let task = Task { await h.model.loadAvailability() }
        await h.http.waitUntilHeld(1)
        #expect(h.model.availability == nil, "the skeleton shows again, as the web's remount after an error")

        h.http.releaseHeld()
        await task.value
        #expect(h.model.availability == .available)
        #expect(h.http.requests.count == 5)
    }

    @Test(.timeLimit(.minutes(1))) func aCancelledCheckIsNotCachedAsUnavailable() async {
        let h = Harness()
        h.http.hold(matching: { $0.url?.path == infoPath })
        let task = Task { await h.model.loadAvailability() }
        await h.http.waitUntilHeld(1)

        // The held request ends with `URLError.cancelled`, which the service reads as `.unavailable`: no answer.
        task.cancel()
        await task.value
        #expect(h.model.availability == nil)

        // A cancel drops the held request but leaves the hold on: without this the second GET would wait for ever.
        h.http.releaseHeld()
        await h.model.loadAvailability()
        #expect(h.http.requests.count == 2)
        #expect(h.model.availability == .available)
    }

    @Test(.timeLimit(.minutes(1))) func aCancelDuringARetryWaitLeavesNoAnswer() async {
        let sleeper = ManualSleeper()
        let h = Harness(sleep: sleeper.sleep)
        h.script.setInfo(answer(500))
        let task = Task { await h.model.loadAvailability() }
        await sleeper.waitUntilRequested(1)

        task.cancel()
        await task.value
        #expect(h.model.availability == nil)
        #expect(h.http.requests.count == 1)
    }

    @Test func receiveCodeOpensThePhoneStep() async {
        let h = Harness()
        h.model.receiveCode()
        #expect(h.model.step == .selection, "not before the check has answered")

        await h.model.loadAvailability()
        h.model.receiveCode()
        #expect(h.model.step == .phoneInput)
        #expect(h.model.phoneInput.isEmpty)
        #expect(h.model.message == nil)
    }

    // MARK: Phone

    @Test func anInvalidNumberShowsTheWebsErrorAndSendsNothing() async {
        let h = Harness()
        await h.openPhoneStep()
        h.model.updatePhoneInput("12015550123")
        #expect(!h.model.showsInvalidPhone, "the check runs on tap")

        await h.model.sendCode()
        #expect(h.model.showsInvalidPhone)
        #expect(h.model.step == .phoneInput)
        #expect(h.requests(to: sendPath).isEmpty)
    }

    @Test func editingTheNumberClearsTheError() async {
        let h = Harness()
        await h.openPhoneStep()
        h.model.updatePhoneInput("12015550123")
        await h.model.sendCode()
        #expect(h.model.showsInvalidPhone)

        h.model.updatePhoneInput("12015550123")
        #expect(h.model.showsInvalidPhone, "the same text is no edit")
        h.model.updatePhoneInput("12015550124")
        #expect(!h.model.showsInvalidPhone)

        h.script.setSend(answer(403))
        h.model.updatePhoneInput(Fixture.typedNumber)
        await h.model.sendCode()
        #expect(h.model.message == FairAccessModel.blockedMessage)

        h.model.updatePhoneInput(Fixture.typedNumber)
        #expect(h.model.message == FairAccessModel.blockedMessage, "the same text is no edit")
        h.model.updatePhoneInput(Fixture.typedNumber + "4")
        #expect(h.model.message == nil)
    }

    @Test func aSentCodeOpensTheCodeStepWithTheE164Number() async throws {
        let h = Harness()
        await h.openPhoneStep()
        h.model.updatePhoneInput(Fixture.typedNumber)
        #expect(h.model.isPhoneValid)
        await h.model.sendCode()

        let sends = h.requests(to: sendPath)
        #expect(sends.count == 1)
        #expect(try body(of: try #require(sends.first)) == ["phoneNumber": Fixture.number])
        #expect(h.model.step == .phoneCode)
        #expect(h.model.phoneNumber == Fixture.number)
        #expect(h.model.code.isEmpty)
        #expect(h.model.message == nil)
    }

    @Test(arguments: Fixture.sendFailures)
    func sendFailuresStayWithTheWebsCopy(response: FakeHTTPClient.Response, expected: String) async {
        let h = Harness()
        await h.openPhoneStep()
        h.script.setSend(response)
        h.model.updatePhoneInput(Fixture.typedNumber)
        await h.model.sendCode()

        #expect(h.model.step == .phoneInput)
        #expect(h.model.message == expected)
        #expect(!h.model.isSending)
    }

    @Test(.timeLimit(.minutes(1))) func backWaitsWhileSending() async {
        let h = Harness()
        await h.openPhoneStep()
        h.model.updatePhoneInput(Fixture.typedNumber)
        h.http.hold(matching: { $0.url?.path == sendPath })
        let task = Task { await h.model.sendCode() }
        await h.http.waitUntilHeld(1)

        #expect(h.model.isSending)
        #expect(!h.model.canGoBack)
        h.model.backToSelection()
        #expect(h.model.step == .phoneInput)

        h.http.releaseHeld()
        await task.value
        #expect(h.model.step == .phoneCode)
    }

    @Test func backReturnsToSelection() async {
        let h = Harness()
        await h.openPhoneStep()
        h.model.updatePhoneInput(Fixture.typedNumber)
        h.script.setSend(answer(403))
        await h.model.sendCode()
        #expect(h.model.message != nil)

        h.model.backToSelection()
        #expect(h.model.step == .selection)
        #expect(h.model.message == nil)
        #expect(h.model.availability == .available)
    }

    @Test(.timeLimit(.minutes(1))) func aSecondSendWhileOneIsOutIsIgnored() async {
        let h = Harness()
        await h.openPhoneStep()
        h.model.updatePhoneInput(Fixture.typedNumber)
        h.http.hold(matching: { $0.url?.path == sendPath })
        let task = Task { await h.model.sendCode() }
        await h.http.waitUntilHeld(1)

        await h.model.sendCode()
        #expect(h.requests(to: sendPath).count == 1)

        h.http.releaseHeld()
        await task.value
        #expect(h.requests(to: sendPath).count == 1)
    }

    // MARK: Code

    @Test func theCodeKeepsSixDigits() async {
        let h = Harness()
        await h.openCodeStep()
        h.model.updateCode("12a3 45-678")
        #expect(h.model.code == "123456")
        #expect(h.model.isCodeComplete)
    }

    @Test func verifyNeedsSixDigits() async {
        let h = Harness()
        await h.openCodeStep()
        h.model.updateCode("12345")
        #expect(!h.model.isCodeComplete)
        await h.model.verifyCode()
        #expect(h.requests(to: validatePath).isEmpty)
        #expect(h.model.step == .phoneCode)
    }

    @Test func aValidCodeHoldsTheInviteForTheConfiguredHomeserver() async {
        let h = Harness()
        await h.openInstall()
        #expect(h.model.step == .install)
        #expect(h.model.invite == SignupInvite(homeserver: Fixture.homeserver, code: Fixture.signupCode))
        #expect(h.model.invite?.homeserver != Fixture.servedHomeserver, "Homegate's own homeserver is not used")
        #expect(!h.model.isVerifying)
    }

    @Test func aValidCodeIsSavedUntilASessionStarts() async {
        let h = Harness()
        #expect(h.invites.read() == nil)
        await h.openInstall()
        #expect(h.invites.read() == PendingInvite(homeserver: Fixture.homeserver, code: Fixture.signupCode, savedAt: Fixture.now))
    }

    @Test func aSavedInviteReopensInstall() {
        let saved = PendingInvite(homeserver: Fixture.homeserver, code: Fixture.signupCode, savedAt: Fixture.now.addingTimeInterval(-60))
        let h = Harness(saved: saved)
        #expect(h.model.step == .install)
        #expect(h.model.invite == SignupInvite(homeserver: Fixture.homeserver, code: Fixture.signupCode))
        #expect(h.http.requests.isEmpty)
        #expect(h.invites.read() == saved, "kept until a session starts")
    }

    @Test(arguments: Fixture.unusableInvites)
    func anOldOrForeignSavedInviteIsDropped(saved: PendingInvite) {
        let h = Harness(saved: saved)
        #expect(h.model.step == .selection)
        #expect(h.model.invite == nil)
        #expect(h.invites.read() == nil)
    }

    @Test func aWrongCodeKeepsTheDigitsWithTheWebsCopy() async {
        let h = Harness()
        await h.openCodeStep()
        h.script.setValidate(answer(200, #"{"valid":"false"}"#))
        h.model.updateCode("000000")
        await h.model.verifyCode()

        #expect(h.model.message == FairAccessModel.invalidCodeMessage)
        #expect(h.model.code == "000000")
        #expect(h.model.step == .phoneCode)
        #expect(h.model.invite == nil)
        #expect(h.invites.read() == nil)
        #expect(!h.model.isVerifying)
    }

    @Test func editingTheCodeClearsTheMessage() async {
        let h = Harness()
        await h.openCodeStep()
        h.script.setValidate(answer(200, #"{"valid":"false"}"#))
        h.model.updateCode("000000")
        await h.model.verifyCode()
        #expect(h.model.message == FairAccessModel.invalidCodeMessage)

        h.model.updateCode("000000")
        #expect(h.model.message == FairAccessModel.invalidCodeMessage, "the same digits are no edit")
        h.model.updateCode("000001")
        #expect(h.model.message == nil)
    }

    @Test(arguments: Fixture.failedChecks)
    func aFailedCheckSaysCouldNotVerify(response: FakeHTTPClient.Response) async {
        let h = Harness()
        await h.openCodeStep()
        h.script.setValidate(response)
        h.model.updateCode("123456")
        await h.model.verifyCode()

        #expect(h.model.message == FairAccessModel.verifyFailedMessage)
        #expect(h.model.step == .phoneCode)
        #expect(h.model.code == "123456")
        #expect(h.model.invite == nil)
    }

    @Test func aSignupCodeThatCannotGoInALinkIsAFailedCheck() async {
        let h = Harness()
        await h.openCodeStep()
        h.script.setValidate(answer(200, Fixture.validAnswer(signupCode: "AB CD")))
        h.model.updateCode("123456")
        await h.model.verifyCode()

        #expect(h.model.message == FairAccessModel.verifyFailedMessage)
        #expect(h.model.invite == nil)
        #expect(h.model.step == .phoneCode)
        #expect(h.invites.read() == nil)
    }

    @Test func resendCountsDownFromSixtySeconds() async {
        let h = Harness()
        await h.openCodeStep()
        #expect(h.model.resendSecondsLeft == 60)
        #expect(!h.model.canResend)

        h.clock.advance(by: .seconds(59))
        #expect(h.model.resendSecondsLeft == 1)
        #expect(!h.model.canResend)

        h.clock.advance(by: .seconds(1))
        #expect(h.model.resendSecondsLeft == 0)
        #expect(h.model.canResend)
    }

    @Test func resendGoesBackToThePhoneStepWithTheNumberAndSendsNothing() async {
        let h = Harness()
        await h.openCodeStep()
        h.model.resend()
        #expect(h.model.step == .phoneCode, "locked for 60 s")

        h.clock.advance(by: .seconds(60))
        h.model.updateCode("123456")
        h.model.resend()
        #expect(h.model.step == .phoneInput)
        #expect(h.model.phoneInput == Fixture.number)
        #expect(h.model.code.isEmpty)
        #expect(h.requests(to: sendPath).count == 1, "Resend sends nothing: the user taps Send Code again")

        await h.model.sendCode()
        #expect(h.requests(to: sendPath).count == 2)
        #expect(h.model.step == .phoneCode)
        #expect(h.model.resendSecondsLeft == 60, "the countdown starts again")
    }

    @Test(.timeLimit(.minutes(1))) func resendWaitsWhileVerifying() async {
        let h = Harness()
        await h.openCodeStep()
        h.clock.advance(by: .seconds(60))
        h.model.updateCode("123456")
        h.http.hold(matching: { $0.url?.path == validatePath })
        let task = Task { await h.model.verifyCode() }
        await h.http.waitUntilHeld(1)

        #expect(h.model.isVerifying)
        #expect(!h.model.canResend)
        h.model.resend()
        #expect(h.model.step == .phoneCode)

        h.http.releaseHeld()
        await task.value
        #expect(h.model.step == .install)
    }

    // MARK: Install

    @Test func startOverForgetsTheInvite() async {
        let h = Harness()
        await h.openInstall()
        #expect(h.model.step == .install)

        h.model.startOver()
        #expect(h.model.step == .selection)
        #expect(h.model.invite == nil)
        #expect(h.model.phoneNumber.isEmpty)
        #expect(h.model.phoneInput.isEmpty)
        #expect(h.model.code.isEmpty)
        #expect(h.model.message == nil)
        #expect(h.invites.read() == nil)
        #expect(h.model.availability == .available, "an answer is kept, as the web's cache is")
    }

    @Test(arguments: Fixture.spentOnlyWithASession)
    func onlyAStateWithASessionSpendsTheInvite(stateKey: String, spent: Bool) {
        #expect(FairAccessModel.sessionStarted(stateKey: stateKey) == spent)
    }
}
