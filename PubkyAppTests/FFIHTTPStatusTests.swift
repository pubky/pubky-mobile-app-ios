import Testing
@testable import PubkyApp

/// `FFIHTTPStatus` against what the app writes itself: `SocialWriteError` puts the crate's status after the marker.
struct FFIHTTPStatusTests {
    @Test(arguments: [400, 401, 403, 404, 429, 500, 503, 507])
    func readsTheStatusAfterTheMarker(status: Int) {
        #expect(FFIHTTPStatus.parse("\(FFIHTTPStatus.marker)\(status)") == status)
    }

    @Test(arguments: [
        "Could not reach the homeserver",
        "malformed response",
        "Request failed: 503",
        "Server responded with an error: abc - x",
        "Server responded with an error: 4040 Weird - x",
        "Server responded with an error: 99 Low - x",
        "",
    ])
    func noStatusIsNil(message: String) {
        #expect(FFIHTTPStatus.parse(message) == nil)
    }

    @Test func socialWriteErrorsCarryTheStatus() {
        #expect(SocialWriteError.homeserver("Failed to put: Request failed: Server responded with an error: 507 Insufficient Storage - x").httpStatus == 507)
        #expect(SocialWriteError.homeserver("Request failed: 503").httpStatus == nil)
        #expect(SocialWriteError.notSignedIn.httpStatus == nil)
        #expect(SocialWriteError.invalid("x").httpStatus == nil)
    }

    /// Not `init(sessionFailure:)`: a 401 keeps its status, and nothing here reads as a rejected tag.
    @Test func publicReadFailuresKeepTheirStatus() {
        #expect(SocialWriteError(publicRead: .notFound).httpStatus == 404)
        #expect(SocialWriteError(publicRead: .status(401)).httpStatus == 401)
        #expect(SocialWriteError(publicRead: .status(503)).httpStatus == 503)
        #expect(SocialWriteError(publicRead: .unreachable) == .homeserver("Could not reach the homeserver"))
        #expect(SocialWriteError(publicRead: .invalid) == .homeserver("malformed response"))
    }
}
