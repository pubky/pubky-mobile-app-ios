import PubkyCoreKit
import XCTest

/// Compatibility gate for the vendored pubky-core-ffi artifacts.
///
/// The first call into the generated bindings runs `uniffiEnsureInitialized()`, which compares the
/// bindings' contract version and per-function checksums against the static library and
/// `fatalError`s on any mismatch. Calling a cheap, pure SDK function is therefore the real check
/// that `pubkycore.swift` and `PubkyCore.xcframework` were built from the same revision.
final class UniFFIContractSmokeTests: XCTestCase {
    private static let signinDeepLink =
        "pubkyauth://signin?caps=/pub/pubky.app/:rw&secret=kqnceEMgrNQM_xi06oQXjA3cJHX_RQmw1BY6JE1bse8&relay=https://httprelay.pubky.app/inbox"

    func testParseDeepLinkRoundTripsThroughTheStaticLibrary() throws {
        let response = parseDeepLink(url: Self.signinDeepLink)

        XCTAssertEqual(response.count, 2, "FFI responses are [errorFlag, payload]")
        XCTAssertEqual(response[0], "false", "\"true\" at index 0 means error; payload: \(response[1])")

        let payload = try XCTUnwrap(response[1].data(using: .utf8))
        let json = try XCTUnwrap(JSONSerialization.jsonObject(with: payload) as? [String: Any])
        XCTAssertEqual(json["kind"] as? String, "signin")
        XCTAssertEqual(json["scheme"] as? String, "pubkyauth")
        XCTAssertEqual(json["relay"] as? String, "https://httprelay.pubky.app/inbox")
    }

    func testParseDeepLinkReportsErrorsWithTheTrueFlag() {
        let response = parseDeepLink(url: "not a url")

        XCTAssertEqual(response.count, 2)
        XCTAssertEqual(response[0], "true")
        XCTAssertFalse(response[1].isEmpty)
    }
}
