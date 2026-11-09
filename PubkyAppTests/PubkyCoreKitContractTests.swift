import Foundation
import PubkyCoreKit
import Testing
@testable import PubkyApp

/// Mirror of the PubkyCoreKit contract smoke test, so the app scheme fails fast when the vendored
/// bindings and static library disagree (`uniffiEnsureInitialized` fatalErrors on mismatch).
struct PubkyCoreKitContractTests {
    @Test func parseDeepLinkReachesTheStaticLibrary() {
        let response = parseDeepLink(url: "pubkyauth://signin?caps=/pub/pubky.app/:rw&secret=kqnceEMgrNQM_xi06oQXjA3cJHX_RQmw1BY6JE1bse8&relay=https://httprelay.pubky.app/inbox")
        #expect(response.count == 2)
        #expect(response[0] == "false")
        #expect(response[1].contains("\"kind\":\"signin\""))
    }
}
