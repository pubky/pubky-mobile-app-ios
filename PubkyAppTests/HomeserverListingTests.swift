import Foundation
import Testing
@testable import PubkyApp

private let owner = SDKFixtures.pubky
private let directory = "pubky://\(owner)/pub/pubky.app/"

/// One stubbed homeserver host with the real upload session and transport in front of it.
private struct Rig {
    let host = TestFixtures.stubHost()
    let transport: URLSessionBlobTransport
    let storage: ResolvedStorage

    init(route: StorageRoute = .pathAddressed, scheme: HomeserverEndpoint.Scheme = .https, _ handler: @escaping StubURLProtocol.Handler) {
        StubURLProtocol.register(host: host, handler)
        let session = URLSession.homeserverUploads(policy: .production, configuration: StubURLProtocol.configuration())
        transport = URLSessionBlobTransport(session: session, builder: StorageRequestBuilder(policy: .production))
        storage = .testing(endpoint: .testing(scheme: scheme, host: host), route: route)
    }

    var requests: [StubURLProtocol.Recorded] { StubURLProtocol.requests(for: host) }

    func page(owner: String = owner, cursor: String? = nil, limit: Int = 500) async -> Result<[String], BlobTransportError> {
        do {
            return .success(try await transport.listPage(owner: owner, cursor: cursor, limit: limit, at: storage))
        } catch {
            return .failure(error)
        }
    }
}

private func text(_ body: String) -> StubURLProtocol.Reply {
    .response(status: 200, headers: ["Content-Type": "text/plain; charset=utf-8"], body: Data(body.utf8))
}

/// The paged listing of the app directory over the upload session (architecture.md, Binary uploads; pubky 0.10
/// `ListBuilder`).
struct HomeserverListingTests {
    @Test func theListRequestIsAnUnauthenticatedGET() async throws {
        for route in [StorageRoute.pathAddressed, .legacy] {
            let rig = Rig(route: route) { _ in text("") }
            _ = await rig.page()

            let request = try #require(rig.requests.first, "\(route)")
            #expect(rig.requests.count == 1)
            #expect(request.method == "GET")
            let url = try #require(request.url)
            #expect(url.path(percentEncoded: true) == StorageRequestBuilder.appDirectoryPath(owner: owner, route: route), "\(route)")
            #expect(url.query(percentEncoded: true) == "limit=500")
            #expect(request.headers["Cookie"] == nil, "a listing is public: never a cookie")
            #expect(request.headers["pubky-host"] == (route == .legacy ? owner : nil), "\(route)")
            #expect(request.headers["Accept"] == "text/plain")
            #expect(request.headers["User-Agent"] == UserAgent.value)
        }
        #expect(StorageRequestBuilder.appDirectoryPath(owner: owner, route: .pathAddressed) == "/storage/\(owner)/pub/pubky.app/")
        #expect(StorageRequestBuilder.appDirectoryPath(owner: owner, route: .legacy) == "/pub/pubky.app/")
    }

    @Test func theCursorIsFormEncoded() async throws {
        let cursor = "\(directory)posts/0034A0X7NJ52G"
        let rig = Rig { _ in text("") }
        _ = await rig.page(cursor: cursor, limit: 100)

        let url = try #require(rig.requests.first?.url)
        #expect(url.query(percentEncoded: true) == "limit=100&cursor=pubky%3A%2F%2F\(owner)%2Fpub%2Fpubky.app%2Fposts%2F0034A0X7NJ52G")
        let items = try #require(URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems)
        #expect(items.first { $0.name == "cursor" }?.value == cursor, "it decodes back to the cursor")
        #expect(items.first { $0.name == "limit" }?.value == "100")
    }

    @Test func aCursorWithMarksOfItsOwnIsEncodedWhole() async throws {
        let cursor = "\(directory)files/a b&c=d?e#é"
        let rig = Rig { _ in text("") }
        _ = await rig.page(cursor: cursor)

        let url = try #require(rig.requests.first?.url)
        let items = try #require(URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems)
        #expect(items.map(\.name) == ["limit", "cursor"], "nothing in the cursor became a parameter of its own")
        #expect(items.last?.value == cursor)
        #expect(url.fragment == nil)
    }

    @Test func aCursorOutsideTheAppDirectoryIsRefused() async {
        let other = NexusFixtures.author
        let refused: [String] = [
            "pubky://\(other)/pub/pubky.app/posts/0034A0X7NJ52G",
            "pubky://\(owner)/pub/other.app/posts/0034A0X7NJ52G",
            "pubky://\(owner)/pub/pubky.app",
            "https://homeserver.pubky.app/storage/\(owner)/pub/pubky.app/posts/0034A0X7NJ52G",
            "posts/0034A0X7NJ52G",
            "",
        ]
        let rig = Rig { _ in text("") }
        for cursor in refused {
            #expect(await rig.page(cursor: cursor) == .failure(.invalidRequest(.pathMismatch)), "\(cursor)")
        }
        #expect(await rig.page(owner: "not-a-key") == .failure(.invalidRequest(.ownerMismatch)))
        #expect(await rig.page(owner: other.uppercased()) == .failure(.invalidRequest(.ownerMismatch)))

        let insecure = Rig(scheme: .http) { _ in text("") }
        #expect(await insecure.page() == .failure(.invalidRequest(.schemeNotAllowed)), "http is not allowed under the production policy")
        #expect(rig.requests.isEmpty && insecure.requests.isEmpty, "nothing was sent")
    }

    @Test func theBuilderChecksTheSameThingsBeforeARequestExists() throws {
        let builder = StorageRequestBuilder(policy: .production)
        let storage = ResolvedStorage.testing(endpoint: .testing(host: TestFixtures.stubHost()))
        #expect(throws: BlobTransportError.invalidRequest(.pathMismatch)) {
            try builder.list(owner: owner, cursor: "pubky://elsewhere/pub/pubky.app/x", limit: 500, at: storage)
        }
        #expect(throws: BlobTransportError.invalidRequest(.ownerMismatch)) {
            try builder.list(owner: "short", cursor: nil, limit: 500, at: storage)
        }
        let request = try builder.list(owner: owner, cursor: nil, limit: 7, at: storage)
        #expect(request.url?.query == "limit=7")
        #expect(request.httpShouldHandleCookies == false)
        #expect(request.timeoutInterval == StorageRequestBuilder.listTimeout)
    }

    @Test func aPageIsItsTrimmedNonEmptyLines() async {
        let rig = Rig { _ in text("a\r\nb\n\n") }
        #expect(await rig.page() == .success(["a", "b"]))
        let padded = Rig { _ in text("  \(directory)posts/0034A0X7NJ52G \n\n\t\n\(directory)profile.json\n") }
        #expect(await padded.page() == .success(["\(directory)posts/0034A0X7NJ52G", "\(directory)profile.json"]))
        let empty = Rig { _ in text("") }
        #expect(await empty.page() == .success([]))
        #expect(URLSessionBlobTransport.lines(of: Data([0x61, 0xFF, 0x0A, 0x62])) == ["a\u{FFFD}", "b"], "lossy UTF-8")
    }

    @Test func aRedirectIsRefused() async {
        for status in [301, 302, 307, 308] {
            let rig = Rig { _ in .response(status: status, headers: ["Location": "https://elsewhere.stub-host.org/x"]) }
            #expect(await rig.page() == .failure(.redirect(status: status)), "\(status)")
            #expect(rig.requests.count == 1)
        }
    }

    @Test func anyOtherStatusIsAnHTTPError() async {
        let missing = Rig { _ in .response(status: 404, headers: ["Content-Type": "text/plain"], body: Data("Directory Not Found".utf8)) }
        #expect(await missing.page() == .failure(.http(status: 404, contentType: "text/plain", bodyPrefix: "Directory Not Found")))

        let broken = Rig { _ in .response(status: 500, headers: ["Content-Type": "text/plain"], body: Data("Internal server error".utf8)) }
        #expect(await broken.page() == .failure(.http(status: 500, contentType: "text/plain", bodyPrefix: "Internal server error")))

        let throttled = Rig { _ in .response(status: 429, body: Data("a\nb".utf8)) }
        #expect(await throttled.page() == .failure(.http(status: 429, contentType: nil, bodyPrefix: "a\nb")), "a body is not a page unless it is a 200")
    }

    @Test func urlErrorsMapToTransportErrors() async {
        for code in [URLError.Code.notConnectedToInternet, .timedOut, .networkConnectionLost] {
            let rig = Rig { _ in .failure(code) }
            #expect(await rig.page() == .failure(.transport(code)), "\(code)")
        }
    }

    @Test(.timeLimit(.minutes(1))) func anOversizedListingFails() async {
        // Streamed without a length: more than 1 MiB arrives, and the task is cancelled. A page cut there would leave
        // files out of a deletion, so it is an error and not a short listing.
        let chunk = Data(repeating: 0x41, count: 64 * 1024)
        let streamed = Rig { _ in .streaming(status: 200, headers: ["Content-Type": "text/plain"], chunk: chunk, count: 200) }
        #expect(await streamed.page() == .failure(.transport(.dataLengthExceedsMaximum)))
        #expect(StubURLProtocol.streamedBytes(for: streamed.host) < 8 * 1024 * 1024, "the load stopped soon after the cap")

        // Declared too long: refused at the response.
        let declared = Rig { _ in .streaming(status: 200, headers: ["Content-Length": "\(50 * 1024 * 1024)"], chunk: chunk, count: 200) }
        #expect(await declared.page() == .failure(.transport(.dataLengthExceedsMaximum)))
    }
}
