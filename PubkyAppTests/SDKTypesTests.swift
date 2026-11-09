import Foundation
import Testing
@testable import PubkyApp

struct SDKTypesTests {
    @Test func z32KeysAreStrict() {
        #expect(Z32PublicKey.isValid(SDKFixtures.pubky))
        #expect(Z32PublicKey.isValid(SDKFixtures.productionHomeserver))
        #expect(!Z32PublicKey.isValid(""))
        #expect(!Z32PublicKey.isValid("pubky" + SDKFixtures.pubky))
        #expect(!Z32PublicKey.isValid(String(repeating: "0", count: 52)), "0 is not in the alphabet")
    }

    @Test func theFakeAnswersLikeTheCrate() async throws {
        let sdk = FakePubkySDKClient()
        #expect(try await sdk.getHomeserver(pubky: SDKFixtures.pubky) == nil, "no homeserver is an answer, not a failure")
        #expect(try await sdk.resolveHttps(publicKey: SDKFixtures.productionHomeserver).isEmpty, "and so are no records")
        await #expect(throws: PublicReadError.notFound) { try await sdk.getPublic(url: "pubky://\(SDKFixtures.pubky)/pub/missing") }
        await #expect(throws: PublicReadError.notFound) { try await sdk.listPublic(url: "pubky://\(SDKFixtures.pubky)/pub/missing/") }

        sdk.setHomeserverResponse(SDKFixtures.homeserverResponse(), for: SDKFixtures.pubky)
        sdk.setHTTPSResponse(SDKFixtures.httpsRecordsResponse(), for: SDKFixtures.productionHomeserver)
        #expect(try await sdk.getHomeserver(pubky: SDKFixtures.pubky) == SDKFixtures.productionHomeserver)
        #expect(try await sdk.resolveHttps(publicKey: SDKFixtures.productionHomeserver) == SDKFixtures.productionHTTPSRecords)
        #expect(sdk.homeserverCalls == [SDKFixtures.pubky, SDKFixtures.pubky])
        #expect(sdk.httpsCalls == [SDKFixtures.productionHomeserver, SDKFixtures.productionHomeserver])
    }
}
