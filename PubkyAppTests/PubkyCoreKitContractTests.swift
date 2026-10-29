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
        return try jsonObject(response[1])
    }

    private func jsonObject(_ payload: String) throws -> [String: Any] {
        let data = try #require(payload.data(using: .utf8))
        let object = try JSONSerialization.jsonObject(with: data)
        return try #require(object as? [String: Any])
    }

    /// A fresh throwaway keypair from the SDK, as its JSON object (`secret_key`, `public_key`, `uri`). No network.
    /// Tests never put the secret in an expectation's expression or message, where a failure would print it.
    private func throwawayKeypair() throws -> (secret: String, payload: [String: Any]) {
        let generated = generateSecretKey()
        try #require(generated.count == 2 && generated[0] == "false")
        let payload = try jsonObject(generated[1])
        return (try #require(payload["secret_key"] as? String), payload)
    }

    @Test func aSecretKeyDerivesTheBareKeyItWasGeneratedWith() throws {
        let keypair = try throwawayKeypair()
        let isLowercaseHex = keypair.secret.count == 64 && keypair.secret.allSatisfy { "0123456789abcdef".contains($0) }
        #expect(isLowercaseHex, "64 lowercase hex characters")

        let derived = getPublicKeyFromSecretKey(secretKey: keypair.secret)
        try #require(derived.count == 2)
        #expect(derived[0] == "false")
        let publicKey = try #require(try jsonObject(derived[1])["public_key"] as? String, "the key is `public_key`")
        #expect(Z32PublicKey.isValid(publicKey), "bare: 52 z-base32 characters, no `pubky` prefix")
        #expect(publicKey == keypair.payload["public_key"] as? String)
        #expect(SDKResponseDecoder.publicKey(from: derived) == .success(publicKey))
    }

    @Test func aSecretKeyThatIsNotHexDerivesNothing() {
        #expect(getPublicKeyFromSecretKey(secretKey: "not hex") == ["true", "Failed to decode secret key"])
    }

    /// `auth` parses the URL before it signs or sends anything, so a link that is not `pubkyauth://` fails offline.
    @Test func approvingAMalformedLinkFailsWithoutSending() throws {
        let secret = try throwawayKeypair().secret
        let response = auth(url: "https://example.invalid/not-a-pubkyauth-link", secretKey: secret)
        #expect(response.count == 2)
        #expect(response.first == "true")
        #expect(response.last?.hasPrefix("Authorization failure: ") == true)
        let echoesSecret = response.contains { $0.contains(secret) }
        #expect(!echoesSecret)
    }

    /// `auth` decodes the secret first. The link's relay is on `.invalid`, which never resolves, so even an SDK that
    /// checked in another order could not reach a live relay.
    @Test func approvingWithASecretThatIsNotHexFailsWithoutSending() {
        let link = "pubkyauth://signin?caps=/pub/pubky.app/:rw&secret=\(Self.secret)&relay=https://relay.example.invalid/inbox"
        #expect(auth(url: link, secretKey: "not hex") == ["true", "Failed to decode secret key"])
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
