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
