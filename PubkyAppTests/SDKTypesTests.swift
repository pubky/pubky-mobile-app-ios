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
        await #expect(throws: PublicReadError.notFound) { try await sdk.getPublic(url: "pubky://\(SDKFixtures.pubky)/pub/missing") }
        await #expect(throws: PublicReadError.notFound) { try await sdk.listPublic(url: "pubky://\(SDKFixtures.pubky)/pub/missing/") }
    }
}
