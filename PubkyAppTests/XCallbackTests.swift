import Foundation
import Testing
@testable import PubkyApp

struct XCallbackURLBuilderTests {
    let policy = AuthPolicy.production
    let attempt = UUID(uuidString: "0F9B2B3C-9C0E-4B1B-9A8A-5D0F0E2B7A11")!

    @Test func encodesLikeEncodeURIComponent() {
        #expect(XCallbackURLBuilder.encode("Pubky App") == "Pubky%20App")
        #expect(XCallbackURLBuilder.encode("pubkyapp://auth/success?attempt=abc") == "pubkyapp%3A%2F%2Fauth%2Fsuccess%3Fattempt%3Dabc")
        #expect(XCallbackURLBuilder.encode("a+b&c=d") == "a%2Bb%26c%3Dd")
        #expect(XCallbackURLBuilder.encode("-_.!~*'()") == "-_.!~*'()")
        #expect(XCallbackURLBuilder.encode("é") == "%C3%A9")
    }

    @Test func callbackURLsCarryExactlyOneQueryParameter() throws {
        let success = XCallbackURLBuilder.callbackURL(policy: policy, kind: .success, attempt: attempt)
        #expect(success.absoluteString == "pubkyapp://auth/success?attempt=0f9b2b3c-9c0e-4b1b-9a8a-5d0f0e2b7a11")
        let components = try #require(URLComponents(url: success, resolvingAgainstBaseURL: false))
        #expect(components.queryItems?.count == 1)
        #expect(!success.absoluteString.contains("&"))
    }

    @Test func appendsCanonicalOrderAndPreservesExistingQuery() throws {
        let base = try #require(URL(string: SDKFixtures.authorizationURL))
        let url = XCallbackURLBuilder.appendingCallbacks(XCallbackURLBuilder.callbacks(policy: policy, attempt: attempt), to: base)
        let text = url.absoluteString

        #expect(text.hasPrefix(SDKFixtures.authorizationURL + "&x-source=Pubky%20App&x-success=pubkyapp%3A%2F%2Fauth%2Fsuccess%3Fattempt%3D"))
        let keys = text.split(separator: "&").compactMap { $0.split(separator: "=").first.map(String.init) }
        #expect(keys.suffix(4) == ["x-source", "x-success", "x-error", "x-cancel"])
        #expect(!text.contains("+"))
    }

    @Test func appendsWithQuestionMarkWhenNoQuery() throws {
        let base = try #require(URL(string: "pubkyauth://signin"))
        let url = XCallbackURLBuilder.appendingCallbacks(XCallbackURLBuilder.callbacks(policy: policy, attempt: attempt), to: base)
        #expect(url.absoluteString.hasPrefix("pubkyauth://signin?x-source="))
    }

    @Test func ringStyleSingleDecodeRoundTrips() throws {
        // Ring extracts the raw value between '=' and the next '&' and decodeURIComponent()s once.
        let base = try #require(URL(string: SDKFixtures.authorizationURL))
        let callbacks = XCallbackURLBuilder.callbacks(policy: policy, attempt: attempt)
        let url = XCallbackURLBuilder.appendingCallbacks(callbacks, to: base)
        let rawSuccess = try #require(url.absoluteString.split(separator: "&").first { $0.hasPrefix("x-success=") })
        let decoded = String(rawSuccess.dropFirst("x-success=".count)).removingPercentEncoding
        #expect(decoded == callbacks.success.absoluteString)
    }
}

struct AuthCallbackTests {
    let policy = AuthPolicy.production
    let attempt = UUID()

    private func url(_ text: String) throws -> URL { try #require(URL(string: text)) }

    @Test func parsesSuccessCancelAndError() throws {
        let id = attempt.uuidString.lowercased()
        #expect(AuthCallback(url: try url("pubkyapp://auth/success?attempt=\(id)"), policy: policy) == .success(attempt: attempt))
        #expect(AuthCallback(url: try url("pubkyapp://auth/cancel?attempt=\(id)"), policy: policy) == .cancel(attempt: attempt))
        #expect(AuthCallback(url: try url("pubkyapp://auth/error?attempt=\(id)&errorCode=AUTH_FAILED&errorMessage=Some+text"), policy: policy)
            == .error(attempt: attempt, code: .authFailed))
        #expect(AuthCallback(url: try url("pubkyapp://auth/error?attempt=\(id)&errorCode=AUTH_ERROR"), policy: policy)
            == .error(attempt: attempt, code: .authError))
        #expect(AuthCallback(url: try url("pubkyapp://auth/error?attempt=\(id)&errorCode=WHATEVER"), policy: policy)
            == .error(attempt: attempt, code: .unknown("WHATEVER")))
        #expect(AuthCallback(url: try url("pubkyapp://auth/error?attempt=\(id)"), policy: policy)
            == .error(attempt: attempt, code: .unknown("")))
    }

    @Test func rejectsWrongSchemeHostPathOrAttempt() throws {
        let id = attempt.uuidString
        #expect(AuthCallback(url: try url("pubkyring://auth/success?attempt=\(id)"), policy: policy) == nil)
        #expect(AuthCallback(url: try url("pubkyapp://other/success?attempt=\(id)"), policy: policy) == nil)
        #expect(AuthCallback(url: try url("pubkyapp://auth/approved?attempt=\(id)"), policy: policy) == nil)
        #expect(AuthCallback(url: try url("pubkyapp://auth/success"), policy: policy) == nil)
        #expect(AuthCallback(url: try url("pubkyapp://auth/success?attempt=not-a-uuid"), policy: policy) == nil)
    }

    @Test func toleratesCaseAndTrailingSlash() throws {
        let id = attempt.uuidString
        #expect(AuthCallback(url: try url("PUBKYAPP://Auth/success/?attempt=\(id)"), policy: policy) == .success(attempt: attempt))
    }
}
