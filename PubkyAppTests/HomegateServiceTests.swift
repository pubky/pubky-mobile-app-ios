import Foundation
import Testing
@testable import PubkyApp

/// Homegate's SMS verification is plain HTTP, the way the web calls it: one request per call, never retried.
struct HomegateServiceTests {
    static let base = URL(string: "https://homegate.pubky.app")!
    static let number = "+12015550123"
    static let signupCode = "TEST-0000-0000"
    static let homeserver = AppConfiguration.production.homeserver

    static let availabilityCases: [(Int, SmsAvailability)] = [
        (200, .available),
        (204, .available),
        (403, .geoblocked),
        (404, .unavailable),
        (500, .unavailable),
    ]

    static let sendCases: [(Int, SendCodeOutcome)] = [
        (200, .sent),
        (204, .sent),
        (403, .blocked),
        (429, .rateLimited),
        (400, .failed(status: 400)),
        (415, .failed(status: 415)),
        (422, .failed(status: 422)),
        (500, .failed(status: 500)),
    ]

    static let failedValidationCases: [(Int, String)] = [
        (422, "No active verification session for phone number"),
        (429, "Too many incorrect code attempts. Please request a new verification code."),
        (500, "Internal server error"),
        (200, "not json"),
    ]

    private func service(_ http: FakeHTTPClient) -> HomegateService {
        HomegateService(http: http, baseURL: Self.base)
    }

    private func answering(_ status: Int, _ body: String = "") -> FakeHTTPClient {
        FakeHTTPClient(status: status, body: Data(body.utf8))
    }

    private func unreachable() -> FakeHTTPClient {
        FakeHTTPClient { _ in .failure }
    }

    private func fields(of request: URLRequest) throws -> [String: String] {
        let body = try #require(request.httpBody)
        return try #require(JSONSerialization.jsonObject(with: body) as? [String: String])
    }

    private func validAnswer(_ extra: String = "") -> String {
        #"{"valid":"true","signupCode":"\#(Self.signupCode)"\#(extra)}"#
    }

    // MARK: Info

    @Test func smsInfoIsOneGETWithoutCookies() async throws {
        let http = answering(200)
        _ = await service(http).smsAvailability()
        let request = try #require(http.requests.first)
        #expect(http.requests.count == 1)
        #expect(request.url?.absoluteString == "https://homegate.pubky.app/sms_verification/info")
        #expect(request.httpMethod == "GET")
        #expect(request.httpBody == nil)
        #expect(request.value(forHTTPHeaderField: "Content-Type") == nil)
        #expect(!request.httpShouldHandleCookies)
        #expect(request.timeoutInterval == 30)
    }

    @Test(arguments: HomegateServiceTests.availabilityCases)
    func smsInfoIsTheWebsReading(status: Int, expected: SmsAvailability) async {
        #expect(await service(answering(status)).smsAvailability() == expected)
    }

    @Test func anUnreachableSmsInfoIsUnavailable() async {
        #expect(await service(unreachable()).smsAvailability() == .unavailable)
    }

    // MARK: send_code

    @Test func sendCodeIsOnePOSTWithTheNumberOnly() async throws {
        let http = answering(200)
        let outcome = await service(http).sendCode(to: Self.number)
        #expect(outcome == .sent)
        let request = try #require(http.requests.first)
        #expect(http.requests.count == 1)
        #expect(request.url?.absoluteString == "https://homegate.pubky.app/sms_verification/send_code")
        #expect(request.httpMethod == "POST")
        #expect(request.allHTTPHeaderFields == ["Content-Type": "application/json"], "no auth, no cookie: the one header the web sends")
        #expect(!request.httpShouldHandleCookies)
        #expect(request.timeoutInterval == HomegateService.requestTimeout)
        #expect(try fields(of: request) == ["phoneNumber": Self.number], "the number alone: no dispatchId")
    }

    @Test(arguments: HomegateServiceTests.sendCases)
    func sendCodeOutcomes(status: Int, expected: SendCodeOutcome) async {
        #expect(await service(answering(status)).sendCode(to: Self.number) == expected)
    }

    @Test func aWeeklyOrAnnualLimitIsTheSameRateLimit() async {
        let weekly = answering(429, "Phone number has exceeded weekly verification limit")
        let annual = answering(429, "Phone number has exceeded annual verification limit")
        #expect(await service(weekly).sendCode(to: Self.number) == .rateLimited)
        #expect(await service(annual).sendCode(to: Self.number) == .rateLimited)
    }

    @Test func anUnreachableSendIsUnreachable() async {
        #expect(await service(unreachable()).sendCode(to: Self.number) == .unreachable)
    }

    @Test func noCallIsRetried() async {
        let sendRefused = answering(500)
        _ = await service(sendRefused).sendCode(to: Self.number)
        #expect(sendRefused.requests.count == 1)

        let sendUnreachable = unreachable()
        _ = await service(sendUnreachable).sendCode(to: Self.number)
        #expect(sendUnreachable.requests.count == 1)

        let validateRefused = answering(500)
        _ = await service(validateRefused).validateCode("123456", for: Self.number)
        #expect(validateRefused.requests.count == 1)

        let validateUnreachable = unreachable()
        _ = await service(validateUnreachable).validateCode("123456", for: Self.number)
        #expect(validateUnreachable.requests.count == 1)
    }

    // MARK: validate_code

    @Test func validateCodeIsOnePOSTWithNumberAndCode() async throws {
        let http = answering(200, validAnswer())
        _ = await service(http).validateCode("123456", for: Self.number)
        let request = try #require(http.requests.first)
        #expect(http.requests.count == 1)
        #expect(request.url?.absoluteString == "https://homegate.pubky.app/sms_verification/validate_code")
        #expect(request.httpMethod == "POST")
        #expect(request.allHTTPHeaderFields == ["Content-Type": "application/json"])
        #expect(!request.httpShouldHandleCookies)
        #expect(request.timeoutInterval == HomegateService.requestTimeout)
        #expect(try fields(of: request) == ["phoneNumber": Self.number, "code": "123456"])
    }

    @Test func aValidCodeReturnsTheSignupCode() async {
        let http = answering(200, validAnswer(#","homeserverPubky":"\#(Self.homeserver)""#))
        let outcome = await service(http).validateCode("123456", for: Self.number)
        #expect(outcome == .valid(signupCode: Self.signupCode, homeserverPubky: Self.homeserver))
    }

    @Test func aMissingHomeserverPubkyIsNil() async {
        let expected = ValidateCodeOutcome.valid(signupCode: Self.signupCode, homeserverPubky: nil)
        #expect(await service(answering(200, validAnswer())).validateCode("123456", for: Self.number) == expected)
        #expect(await service(answering(200, validAnswer(#","homeserverPubky":5"#))).validateCode("123456", for: Self.number) == expected)
    }

    @Test func aBoolValidIsAcceptedToo() async {
        let http = answering(200, #"{"valid":true,"signupCode":"\#(Self.signupCode)"}"#)
        let outcome = await service(http).validateCode("123456", for: Self.number)
        #expect(outcome == .valid(signupCode: Self.signupCode, homeserverPubky: nil))
    }

    @Test func aWrongCodeIsInvalid() async {
        let outcome = await service(answering(200, #"{"valid":"false"}"#)).validateCode("000000", for: Self.number)
        #expect(outcome == .invalid)
    }

    @Test func validWithoutASignupCodeIsInvalid() async {
        #expect(await service(answering(200, #"{"valid":"true"}"#)).validateCode("123456", for: Self.number) == .invalid)
        #expect(await service(answering(200, #"{"valid":"true","signupCode":""}"#)).validateCode("123456", for: Self.number) == .invalid)
    }

    @Test(arguments: HomegateServiceTests.failedValidationCases)
    func everyOtherAnswerIsFailed(status: Int, body: String) async {
        #expect(await service(answering(status, body)).validateCode("123456", for: Self.number) == .failed)
    }

    @Test func anUnreachableValidateIsFailed() async {
        #expect(await service(unreachable()).validateCode("123456", for: Self.number) == .failed)
    }
}
