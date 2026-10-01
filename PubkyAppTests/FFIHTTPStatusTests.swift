import Testing
@testable import PubkyApp

/// `FFIHTTPStatus` against the exact strings pubky-core-ffi 74fea50 builds from pubky 0.10's
/// `"Server responded with an error: {status} - {message}"` (`errors.rs:129`, `reqwest::StatusCode` display).
struct FFIHTTPStatusTests {
    @Test(arguments: [
        ("Failed to put: Request failed: Server responded with an error: 507 Insufficient Storage - Quota exceeded", 507),
        ("Failed to put: Request failed: Server responded with an error: 401 Unauthorized - No session", 401),
        ("Failed to put: Request failed: Server responded with an error: 400 Bad Request - Invalid post", 400),
        ("Failed to put: Request failed: Server responded with an error: 413 Payload Too Large - Payload Too Large", 413),
        ("Failed to put: Request failed: Server responded with an error: 408 Request Timeout - Request Timeout", 408),
        ("Failed to put: Request failed: Server responded with an error: 502 Bad Gateway - <html>Bad Gateway</html>", 502),
        ("Failed to put: Request failed: Server responded with an error: 504 Gateway Timeout - ", 504),
        ("Failed to delete: Request failed: Server responded with an error: 404 Not Found - Not Found", 404),
        ("Failed to import session: Request failed: Server responded with an error: 401 Unauthorized - Unauthorized", 401),
        ("Failed to put: Request failed: Server responded with an error: 418 <unknown status code> - teapot", 418),
    ] as [(String, Int)])
    func readsTheStatusTheHomeserverAnswered(message: String, status: Int) {
        #expect(FFIHTTPStatus.parse(message) == status)
    }

    @Test(arguments: [
        "Failed to put: Request failed: HTTP transport error: error sending request for url (https://homeserver.pubky.app/pub/pubky.app/posts/0035Q4D3H1SF0)",
        "Failed to import session: Pkarr operation failed: Failed to resolve the DHT record: timeout",
        "Invalid URL: must contain /pub/",
        "Request failed: 503",
        "Server responded with an error: abc - x",
        "Server responded with an error: 4040 Weird - x",
        "Server responded with an error: 99 Low - x",
        "",
    ])
    func noStatusIsNil(message: String) {
        #expect(FFIHTTPStatus.parse(message) == nil)
    }

    @Test func theFirstStatusCountsNotOneInTheBody() {
        let message = "Failed to put: Request failed: Server responded with an error: 500 Internal Server Error - Server responded with an error: 404 Not Found - x"
        #expect(FFIHTTPStatus.parse(message) == 500)
    }

    @Test func socialWriteErrorsCarryTheStatus() {
        #expect(SocialWriteError.homeserver("Failed to put: Request failed: Server responded with an error: 507 Insufficient Storage - x").httpStatus == 507)
        #expect(SocialWriteError.homeserver("Request failed: 503").httpStatus == nil)
        #expect(SocialWriteError.notSignedIn.httpStatus == nil)
        #expect(SocialWriteError.invalid("x").httpStatus == nil)
    }
}
