import Foundation
import PubkyCoreKit
import Testing
@testable import PubkyApp

/// Mirror of the PubkyCoreKit contract smoke test, so the app scheme fails fast when the vendored
/// bindings and static library disagree (`uniffiEnsureInitialized` fatalErrors on mismatch).
struct PubkyCoreKitContractTests {
    static let secret = "kqnceEMgrNQM_xi06oQXjA3cJHX_RQmw1BY6JE1bse8"
    static let attempt = UUID(uuidString: "0F9B2B3C-9C0E-4B1B-9A8A-5D0F0E2B7A11")!
    /// What `start_cookie_auth_flow` returns: form-encoded, caps then relay then secret.
    static let sdkSigninLink = "pubkyauth://signin?caps=%2Fpub%2Fpubky.app%2F%3Arw&relay=https%3A%2F%2Fhttprelay.pubky.app%2Finbox&secret=\(secret)"

    @Test func parseDeepLinkReachesTheStaticLibrary() {
        let response = parseDeepLink(url: "pubkyauth://signin?caps=/pub/pubky.app/:rw&secret=kqnceEMgrNQM_xi06oQXjA3cJHX_RQmw1BY6JE1bse8&relay=https://httprelay.pubky.app/inbox")
        #expect(response.count == 2)
        #expect(response[0] == "false")
        #expect(response[1].contains("\"kind\":\"signin\""))
    }

    /// The real parser's reading of a link, as the FFI's JSON object.
    private func details(_ link: String) throws -> [String: Any] {
        let response = parseDeepLink(url: link)
        try #require(response.count == 2)
        try #require(response[0] == "false", "the parser refused the link: \(response[1])")
        let data = try #require(response[1].data(using: .utf8))
        let object = try JSONSerialization.jsonObject(with: data)
        return try #require(object as? [String: Any])
    }

    /// `value` as JSON with sorted keys, so two parsed values compare by content.
    private func canonical(_ value: Any?) throws -> Data {
        let value = try #require(value)
        return try JSONSerialization.data(withJSONObject: value, options: [.sortedKeys])
    }

    /// The sign-up link for `TEST-0000-0000` on the production homeserver, made from the SDK-shaped sign-in link, with the
    /// callbacks of `attempt` appended as `PubkyAuthService.beginAttempt` does.
    private func signupLinkWithCallbacks() throws -> URL {
        let signin = try #require(URL(string: Self.sdkSigninLink))
        let invite = try #require(SignupInvite(homeserver: AppConfiguration.production.homeserver, code: "TEST-0000-0000"))
        let signup = try #require(SignupLink.rewriting(signin, for: invite))
        return XCallbackURLBuilder.appendingCallbacks(XCallbackURLBuilder.callbacks(policy: .production, attempt: Self.attempt), to: signup)
    }

    /// The A1 gate: Ring runs this parser, and the stored cookie flow's await listens on (secret, relay).
    @Test func theRewrittenSignUpLinkParsesAsASignupOnTheSameChannel() throws {
        let signin = try details(Self.sdkSigninLink)
        let link = try signupLinkWithCallbacks()
        let signup = try details(link.absoluteString)

        #expect(signup["kind"] as? String == "signup")
        #expect(signup["homeserver"] as? String == AppConfiguration.production.homeserver)
        #expect(signup["signup_token"] as? String == "TEST-0000-0000")
        #expect(signup["relay"] as? String == signin["relay"] as? String)
        #expect(signup["secret"] as? String == signin["secret"] as? String)
        #expect(signup["secret"] as? String == Self.secret)
        let signupCapabilities = try canonical(signup["capabilities"])
        let signinCapabilities = try canonical(signin["capabilities"])
        #expect(signupCapabilities == signinCapabilities)
        #expect(signup["x_source"] as? String == "Pubky App")
        #expect(signup["x_success"] as? String == XCallbackURLBuilder.callbackURL(policy: .production, kind: .success, attempt: Self.attempt).absoluteString)
    }

    /// Ring decodes the whole link up to three times before it parses it (`parseInput`), so the link must still be one
    /// signup after that, with the invite code and the callback intact.
    @Test func ringsRepeatedDecodingStillParsesAsTheSameSignup() throws {
        let link = try signupLinkWithCallbacks().absoluteString
        var decoded = link
        for _ in 0..<3 {
            guard let next = decoded.removingPercentEncoding, next != decoded else { break }
            decoded = next
        }
        #expect(decoded != link, "the link is encoded, so there was something to decode")

        let original = try details(link)
        let again = try details(decoded)
        for key in ["kind", "homeserver", "signup_token", "relay", "secret", "x_success"] {
            #expect(again[key] as? String == original[key] as? String, "\(key)")
        }
        #expect(again["kind"] as? String == "signup")
    }
}
