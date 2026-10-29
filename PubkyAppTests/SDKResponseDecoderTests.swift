import Foundation
import Testing
@testable import PubkyApp

struct SDKResponseDecoderTests {
    @Test func trueFlagMeansError() {
        #expect(SDKResponseDecoder.payload(from: ["true", "boom"]) == .failure(.sdk(message: "boom")))
        #expect(SDKResponseDecoder.payload(from: ["false", "ok"]) == .success("ok"))
    }

    @Test func rejectsMalformedArrays() {
        #expect(SDKResponseDecoder.payload(from: []) == .failure(.malformedResponse))
        #expect(SDKResponseDecoder.payload(from: ["false"]) == .failure(.malformedResponse))
        #expect(SDKResponseDecoder.payload(from: ["yes", "x"]) == .failure(.malformedResponse))
        #expect(SDKResponseDecoder.payload(from: ["false", "x", "y"]) == .failure(.malformedResponse))
    }

    @Test func decodesSnakeCaseSession() throws {
        let raw = SDKFixtures.sessionResponse(pubky: "abc", sessionSecret: "s3cret")
        let session = try SDKResponseDecoder.session(from: raw).get()
        #expect(session == Session(pubky: "abc", capabilities: ["/pub/pubky.app/:rw"], sessionSecret: "s3cret"))
    }

    @Test func sessionRejectsCamelCaseAndMissingFields() {
        let camel = ["false", "{\"pubky\":\"abc\",\"capabilities\":[],\"sessionSecret\":\"x\"}"]
        #expect(SDKResponseDecoder.session(from: camel) == .failure(.malformedPayload("session JSON")))

        let missing = ["false", "{\"pubky\":\"abc\",\"capabilities\":[]}"]
        #expect(SDKResponseDecoder.session(from: missing) == .failure(.malformedPayload("session JSON")))

        let empty = ["false", "{\"pubky\":\"\",\"capabilities\":[],\"session_secret\":\"x\"}"]
        #expect(SDKResponseDecoder.session(from: empty) == .failure(.malformedPayload("session JSON")))

        let notJSON = ["false", "not json"]
        #expect(SDKResponseDecoder.session(from: notJSON) == .failure(.malformedPayload("session JSON")))
    }

    @Test func sessionPropagatesSDKError() {
        #expect(SDKResponseDecoder.session(from: ["true", "Auth approval failed: x"]) == .failure(.sdk(message: "Auth approval failed: x")))
    }

    @Test func authorizationURL() throws {
        let url = try SDKResponseDecoder.authorizationURL(from: SDKFixtures.authorizationURLResponse()).get()
        #expect(url.scheme == "pubkyauth")
        #expect(SDKResponseDecoder.authorizationURL(from: ["false", ""]) == .failure(.malformedPayload("authorization URL")))
    }

    @Test func revalidationClassificationIsPinnedToExactStrings() {
        #expect(RevalidationFailure.classify("Session is no longer valid (expired or invalidated)") == .invalidated)
        #expect(RevalidationFailure.classify("Failed to import session: bad secret") == .transient("Failed to import session: bad secret"))
        #expect(RevalidationFailure.classify("Failed to revalidate session: timeout") == .transient("Failed to revalidate session: timeout"))
        #expect(RevalidationFailure.classify("Session is no longer valid") == .unknown("Session is no longer valid"))
        #expect(RevalidationFailure.classify("") == .unknown(""))

        #expect(RevalidationFailure.invalidated.keepsCredentials == false)
        #expect(RevalidationFailure.transient("x").keepsCredentials)
        #expect(RevalidationFailure.unknown("x").keepsCredentials)
    }
}

/// `getHomeserver` and `resolveHttps` (pubky-core-ffi 74fea50 `get_homeserver`, `resolve_https`).
struct SDKResolutionDecoderTests {
    @Test func homeserverIsABareZ32Key() {
        #expect(SDKResponseDecoder.homeserver(from: SDKFixtures.homeserverResponse()) == .success(SDKFixtures.productionHomeserver))
        #expect(SDKResponseDecoder.homeserver(from: ["false", "pubky" + SDKFixtures.productionHomeserver]) == .failure(.malformedPayload("homeserver key")))
        #expect(SDKResponseDecoder.homeserver(from: ["false", SDKFixtures.productionHomeserver.uppercased()]) == .failure(.malformedPayload("homeserver key")))
        #expect(SDKResponseDecoder.homeserver(from: ["false", String(SDKFixtures.productionHomeserver.dropLast())]) == .failure(.malformedPayload("homeserver key")))
        // `l`, `v` and `2` are not in the z-base32 alphabet.
        #expect(SDKResponseDecoder.homeserver(from: ["false", String(SDKFixtures.productionHomeserver.dropLast()) + "l"]) == .failure(.malformedPayload("homeserver key")))
    }

    @Test func homeserverPassesTheSDKErrorsThrough() {
        for message in [
            "No homeserver found for this public key",
            "Failed to get homeserver: DHT timeout",
            "Invalid public key: Invalid length",
        ] {
            #expect(SDKResponseDecoder.homeserver(from: ["true", message]) == .failure(.sdk(message: message)))
        }
    }

    @Test func productionRecordsDecodeInPacketOrder() throws {
        let records = try SDKResponseDecoder.httpsRecords(from: SDKFixtures.httpsRecordsResponse()).get()
        let key = SDKFixtures.productionHomeserver
        #expect(records == [
            HTTPSRecord(name: key, priority: 1, target: "", port: 6287),
            HTTPSRecord(name: key, priority: 10, target: "homeserver.pubky.app"),
        ])
    }

    @Test func recordsKeepALPNAndTolerateUnknownKeys() throws {
        let json = #"{"public_key":"k","https_records":[{"name":"k.","class":"IN","ttl":300,"priority":0,"target":"hs.example.","port":8443,"alpn":["h2","http/1.1"],"extra":true}],"last_seen":1,"timestamp":2}"#
        let records = try SDKResponseDecoder.httpsRecords(from: ["false", json]).get()
        #expect(records == [HTTPSRecord(name: "k.", priority: 0, target: "hs.example.", port: 8443, alpn: ["h2", "http/1.1"])])
    }

    @Test func recordsRejectMalformedJSON() {
        let malformed = SDKFailure.malformedPayload("HTTPS records JSON")
        #expect(SDKResponseDecoder.httpsRecords(from: ["false", "not json"]) == .failure(malformed))
        #expect(SDKResponseDecoder.httpsRecords(from: ["false", #"{"public_key":"k"}"#]) == .failure(malformed))
        #expect(SDKResponseDecoder.httpsRecords(from: ["false", #"{"https_records":[{"name":"k","priority":"high","target":""}]}"#]) == .failure(malformed))
    }

    @Test func recordsPassTheSDKErrorsThrough() {
        for message in ["No HTTPS records found", "No signed packet found: not found", "Invalid public key: Invalid length"] {
            #expect(SDKResponseDecoder.httpsRecords(from: ["true", message]) == .failure(.sdk(message: message)))
        }
    }

    @Test func z32KeysAreStrict() {
        #expect(Z32PublicKey.isValid(SDKFixtures.pubky))
        #expect(Z32PublicKey.isValid(SDKFixtures.productionHomeserver))
        #expect(!Z32PublicKey.isValid(""))
        #expect(!Z32PublicKey.isValid("pubky" + SDKFixtures.pubky))
        #expect(!Z32PublicKey.isValid(String(repeating: "0", count: 52)), "0 is not in the alphabet")
    }

    @Test func theFakeAnswersLikeTheSDK() async {
        let sdk = FakePubkySDKClient()
        #expect(await sdk.getHomeserver(pubky: SDKFixtures.pubky) == ["true", "No homeserver found for this public key"])
        sdk.setHomeserverResponse(SDKFixtures.homeserverResponse(), for: SDKFixtures.pubky)
        sdk.setHTTPSResponse(SDKFixtures.httpsRecordsResponse(), for: SDKFixtures.productionHomeserver)
        #expect(await sdk.getHomeserver(pubky: SDKFixtures.pubky) == SDKFixtures.homeserverResponse())
        #expect(await sdk.resolveHttps(publicKey: SDKFixtures.productionHomeserver) == SDKFixtures.httpsRecordsResponse())
        #expect(sdk.homeserverCalls == [SDKFixtures.pubky, SDKFixtures.pubky])
        #expect(sdk.httpsCalls == [SDKFixtures.productionHomeserver])
    }
}

/// `getPublicKeyFromSecretKey` and `auth` (pubky-core-ffi 74fea50 `get_public_key_from_secret_key`, `auth`).
struct SDKKeyDecoderTests {
    /// Stand-in secrets: well-formed hex, never a real key.
    static let secret = String(repeating: "ab", count: 32)
    static let otherSecret = String(repeating: "cd", count: 32)

    @Test func publicKeyIsTheBareZ32KeyOfThePayload() {
        #expect(SDKResponseDecoder.publicKey(from: SDKFixtures.publicKeyResponse()) == .success(SDKFixtures.pubky))
        let extraKeys = #"{"uri":"pubky://\#(SDKFixtures.pubky)","public_key":"\#(SDKFixtures.pubky)","more":1}"#
        #expect(SDKResponseDecoder.publicKey(from: ["false", extraKeys]) == .success(SDKFixtures.pubky))
    }

    @Test func publicKeyDropsAPubkyPrefixOnlyFromAPrefixedKey() {
        #expect(SDKResponseDecoder.publicKey(from: SDKFixtures.publicKeyResponse("pubky" + SDKFixtures.pubky)) == .success(SDKFixtures.pubky))
        // `p`, `u`, `b`, `k` and `y` are z-base32 letters: a bare key may start with them and keeps them.
        let startsWithPubky = "pubky" + String(SDKFixtures.pubky.dropFirst(5))
        #expect(Z32PublicKey.isValid(startsWithPubky))
        #expect(SDKResponseDecoder.publicKey(from: SDKFixtures.publicKeyResponse(startsWithPubky)) == .success(startsWithPubky))
    }

    @Test func publicKeyRejectsAnythingButOneValidKey() {
        let malformed = SDKFailure.malformedPayload("public key JSON")
        for json in [
            "not json",
            #"{"uri":"pubky://\#(SDKFixtures.pubky)"}"#,
            #"{"publicKey":"\#(SDKFixtures.pubky)"}"#,
            #"{"public_key":7}"#,
            #"{"public_key":""}"#,
            #"{"public_key":"pubky"}"#,
            #"{"public_key":"pubkypubky\#(SDKFixtures.pubky)"}"#,
            #"{"public_key":"\#(SDKFixtures.pubky.uppercased())"}"#,
            #"{"public_key":"\#(SDKFixtures.pubky.dropLast())"}"#,
            #"{"public_key":"pubky://\#(SDKFixtures.pubky)"}"#,
        ] {
            #expect(SDKResponseDecoder.publicKey(from: ["false", json]) == .failure(malformed), "\(json)")
        }
        #expect(SDKResponseDecoder.publicKey(from: ["false"]) == .failure(.malformedResponse))
    }

    @Test func publicKeyPassesTheSDKErrorsThrough() {
        for message in ["Failed to decode secret key", "Failed to convert secret key to 32-byte array"] {
            #expect(SDKResponseDecoder.publicKey(from: ["true", message]) == .failure(.sdk(message: message)))
        }
    }

    @Test func theFakeDerivesOnlyScriptedSecrets() async {
        let sdk = FakePubkySDKClient()
        #expect(await sdk.publicKey(secretKey: Self.secret) == ["true", "Failed to decode secret key"])
        sdk.setPublicKey(SDKFixtures.pubky, forSecretKey: Self.secret)
        #expect(SDKResponseDecoder.publicKey(from: await sdk.publicKey(secretKey: Self.secret)) == .success(SDKFixtures.pubky))
        #expect(sdk.publicKeyCalls == [Self.secret, Self.secret])
    }

    @Test func theFakeRecordsApprovalsAndAnswersAsScripted() async {
        let sdk = FakePubkySDKClient()
        #expect(await sdk.approveAuthorization(url: SDKFixtures.authorizationURL, secretKey: Self.secret) == ["false", "Authorization success"])
        let failure = SDKFixtures.errorResponse("Authorization failure: relay down")
        sdk.setApproveResponse(failure)
        #expect(await sdk.approveAuthorization(url: "pubkyauth://signin?other", secretKey: Self.otherSecret) == failure)
        #expect(sdk.approveCalls.map(\.url) == [SDKFixtures.authorizationURL, "pubkyauth://signin?other"])
        #expect(sdk.approveCalls.map(\.secretKey) == [Self.secret, Self.otherSecret])
    }

    @Test func theFakeDeliversASessionForTheLastApprovedKey() async throws {
        let sdk = FakePubkySDKClient(awaitBehavior: .sessionForApprovedKey)
        let other = NexusFixtures.author
        sdk.setPublicKey(SDKFixtures.pubky, forSecretKey: Self.secret)
        sdk.setPublicKey(other, forSecretKey: Self.otherSecret)

        _ = await sdk.approveAuthorization(url: SDKFixtures.authorizationURL, secretKey: Self.secret)
        _ = await sdk.approveAuthorization(url: SDKFixtures.authorizationURL, secretKey: Self.otherSecret)
        let session = try SDKResponseDecoder.session(from: await sdk.awaitCookieAuthApproval()).get()
        #expect(session.pubky == other)
        #expect(session.sessionSecret == SDKFixtures.wellFormedSecret(for: other))

        // A failed approval delivers nothing, so the last successful one still answers.
        sdk.setApproveResponse(SDKFixtures.errorResponse("Authorization failure: relay down"))
        _ = await sdk.approveAuthorization(url: SDKFixtures.authorizationURL, secretKey: Self.secret)
        #expect(try SDKResponseDecoder.session(from: await sdk.awaitCookieAuthApproval()).get().pubky == other)
    }
}
