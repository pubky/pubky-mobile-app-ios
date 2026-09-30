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
