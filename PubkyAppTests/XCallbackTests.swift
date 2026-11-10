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

/// `handoffURL` is web `toBitkitIosAuthUrl`: the vectors are `deeplink.test.ts`'s, apart from its empty string, which is no `URL`.
struct AuthSignerTests {
    static let grantQuery =
        "caps=%2Fpub%2Fpubky.app%2F%3Arw%2C%2Fpriv%2Fsocial%2F%3Arw&relay=https%3A%2F%2Frelay.example%2Finbox%2F&secret=a%2Bb_c&cid=pubky.app&cpk=key&label=a+b%20c&label=%2f"

    /// Links Bitkit's handoff leaves as they are. The sign-up grant is the app's own shape.
    static let notSignInGrants = [
        "pubkyauth://signin?caps=x&secret=s",
        "pubkyauth://signup?invite=test",
        "pubkyauth://signup_grant?caps=x&secret=s&hs=homeserver&st=TEST-0000-0000",
        "pubkyauth://signin_grant",
        "pubkyauth://signin_grant?",
        "https://pubky.app/?secret=s",
        "bitkit://pubky-auth/signin?caps=x&secret=s",
    ]

    @Test func bitkitOpensTheSameGrantWithoutChangingQueryOrderOrEncoding() throws {
        let url = try #require(URL(string: "pubkyauth://signin_grant?\(Self.grantQuery)"))
        #expect(AuthSigner.bitkit.handoffURL(for: url).absoluteString == "bitkit://pubky-auth/signin?\(Self.grantQuery)")
    }

    @Test func bitkitKeepsTheXCallbacksOnTheAppsOwnLink() throws {
        let base = try #require(URL(string: SDKFixtures.authorizationURL))
        let callbacks = XCallbackURLBuilder.callbacks(policy: .production, attempt: UUID())
        let url = XCallbackURLBuilder.appendingCallbacks(callbacks, to: base)
        let prefix = "pubkyauth://signin_grant?"
        #expect(url.absoluteString.hasPrefix(prefix))
        let query = String(url.absoluteString.dropFirst(prefix.count))
        for key in ["x-source=", "x-success=", "x-error=", "x-cancel="] {
            #expect(query.contains("&\(key)"), "\(key)")
        }

        #expect(AuthSigner.bitkit.handoffURL(for: url).absoluteString == "bitkit://pubky-auth/signin?\(query)")
    }

    @Test(arguments: notSignInGrants)
    func bitkitLeavesAnythingElseUnchanged(_ text: String) throws {
        let url = try #require(URL(string: text))
        #expect(AuthSigner.bitkit.handoffURL(for: url).absoluteString == text)
    }

    @Test(arguments: notSignInGrants + ["pubkyauth://signin_grant?\(grantQuery)"])
    func ringTakesEveryLinkAsItIs(_ text: String) throws {
        let url = try #require(URL(string: text))
        #expect(AuthSigner.ring.handoffURL(for: url) == url)
    }

    @Test func displayNames() {
        #expect(AuthSigner.ring.displayName == "Pubky Ring")
        #expect(AuthSigner.bitkit.displayName == "Bitkit")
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
