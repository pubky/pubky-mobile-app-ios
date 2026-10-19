import Foundation
import Testing
@testable import PubkyApp

/// The sign-up link is the pinned SDK's sign-in link with the host `signup` and `hs`, `st` after its parameters.
struct SignupLinkTests {
    static let secret = "kqnceEMgrNQM_xi06oQXjA3cJHX_RQmw1BY6JE1bse8"
    static let homeserver = AppConfiguration.production.homeserver
    static let code = "TEST-0000-0000"
    /// What `start_cookie_auth_flow` returns: form-encoded, caps then relay then secret.
    static let sdkSigninLink = "pubkyauth://signin?caps=%2Fpub%2Fpubky.app%2F%3Arw&relay=https%3A%2F%2Fhttprelay.pubky.app%2Finbox&secret=\(secret)"

    private func invite() throws -> SignupInvite {
        try #require(SignupInvite(homeserver: Self.homeserver, code: Self.code))
    }

    /// `SignupLink.rewriting` of the link written as `text`.
    private func rewritten(_ text: String) throws -> URL? {
        let link = try #require(URL(string: text))
        let signup = try invite()
        return SignupLink.rewriting(link, for: signup)
    }

    @Test func aSignInLinkBecomesASignUpLinkWithHsAndStAfterItsParameters() throws {
        let result = try rewritten(Self.sdkSigninLink)
        let link = try #require(result)
        #expect(link.absoluteString == "pubkyauth://signup?caps=%2Fpub%2Fpubky.app%2F%3Arw&relay=https%3A%2F%2Fhttprelay.pubky.app%2Finbox&secret=\(Self.secret)&hs=\(Self.homeserver)&st=\(Self.code)")
    }

    @Test func theFixturesUnencodedLinkIsRewrittenToo() throws {
        let result = try rewritten(SDKFixtures.authorizationURL)
        let link = try #require(result)
        let query = SDKFixtures.authorizationURL.dropFirst(SignupLink.signinPrefix.count)
        #expect(link.absoluteString == "pubkyauth://signup?\(query)&hs=\(Self.homeserver)&st=\(Self.code)", "the same three keys, in the fixture's order")
    }

    @Test func capsRelayAndSecretAreKeptByteForByte() throws {
        // Lower-case escapes and a different order: nothing is decoded, normalised or reordered.
        let query = "secret=\(Self.secret)&caps=%2fpub%2fpubky.app%2f%3arw&relay=https%3a%2f%2fhttprelay.pubky.app%2finbox"
        let result = try rewritten(SignupLink.signinPrefix + query)
        let link = try #require(result)
        #expect(link.absoluteString == SignupLink.signupPrefix + query + "&hs=\(Self.homeserver)&st=\(Self.code)")
    }

    @Test func callbacksGoAfterHsAndSt() throws {
        let result = try rewritten(Self.sdkSigninLink)
        let link = try #require(result)
        let callbacks = XCallbackURLBuilder.callbacks(policy: .production, attempt: UUID())
        let text = XCallbackURLBuilder.appendingCallbacks(callbacks, to: link).absoluteString
        let query = try #require(text.split(separator: "?", maxSplits: 1).last)
        let keys = query.split(separator: "&").compactMap { pair in
            pair.split(separator: "=", maxSplits: 1).first.map { String($0) }
        }
        #expect(keys == ["caps", "relay", "secret", "hs", "st", "x-source", "x-success", "x-error", "x-cancel"])
    }

    @Test(arguments: [
        "pubkyauth://signup?caps=a&relay=b&secret=c&hs=\(SignupLinkTests.homeserver)",
        "pubkyauth://signup?caps=a&relay=b&secret=c",
        "pubkyauth://signin_grant?caps=a&relay=b&secret=c&cid=d&cpk=e",
        "pubkyring://signin?caps=a&relay=b&secret=c",
        "pubkyauth://signin?caps=a&relay=b",
        "pubkyauth://signin?caps=a&relay=b&secret=c&cid=d",
        "pubkyauth://signin?caps=a&caps=b&relay=c&secret=d",
        "pubkyauth://signin?caps=a&caps=b&relay=c",
        "pubkyauth://signin?caps=a&relay=b&secret=c&hs=\(SignupLinkTests.homeserver)",
        "pubkyauth://signin?caps=a&relay=&secret=c",
        "pubkyauth://signin?caps=a&relay=b&secret=c#fragment",
        "pubkyauth://signin",
    ])
    func anythingButAPubky010SignInLinkIsRefused(text: String) throws {
        let result = try rewritten(text)
        #expect(result == nil)
    }

    @Test func anInviteNeedsARawZ32Homeserver() {
        let key = Self.homeserver
        #expect(SignupInvite(homeserver: key, code: Self.code) != nil)
        #expect(SignupInvite(homeserver: "pubky" + key, code: Self.code) == nil)
        #expect(SignupInvite(homeserver: "pk:" + key, code: Self.code) == nil)
        #expect(SignupInvite(homeserver: String(key.dropLast()), code: Self.code) == nil)
        #expect(SignupInvite(homeserver: key.uppercased(), code: Self.code) == nil)
    }

    @Test func anInviteCodeIsLettersDigitsAndHyphens() {
        #expect(SignupInvite(homeserver: Self.homeserver, code: Self.code) != nil)
        #expect(SignupInvite(homeserver: Self.homeserver, code: String(repeating: "A", count: 64)) != nil)
        for code in ["", "TEST 0000", "TEST%20", "T&st=x", "T#x", "TÉST", String(repeating: "A", count: 65)] {
            #expect(SignupInvite(homeserver: Self.homeserver, code: code) == nil, "\(code.count) characters")
        }
    }
}
