import Foundation
import Testing
@testable import PubkyApp

private let owner = SDKFixtures.pubky
private let blobID = "F9YN1FRPBR0WHXM88VKZAQ49ER"
private let contentHash = "en1QvxZeAcj2iEbn9VyJdl+DBW6rpwZ7xctPG3hDwqA="
private let jpegHeader = Data([0xFF, 0xD8, 0xFF, 0xE0, 0x00, 0x10, 0x4A, 0x46, 0x49, 0x46, 0x00, 0x01])

/// One stubbed homeserver host with the real upload session and transport in front of it.
private struct Rig {
    let host = TestFixtures.stubHost()
    let transport: URLSessionBlobTransport
    let storage: ResolvedStorage

    init(route: StorageRoute = .pathAddressed, _ handler: @escaping StubURLProtocol.Handler) throws {
        StubURLProtocol.register(host: host, handler)
        let session = URLSession.homeserverUploads(policy: .production, configuration: StubURLProtocol.configuration())
        transport = URLSessionBlobTransport(session: session, builder: StorageRequestBuilder(policy: .production))
        storage = .testing(endpoint: .testing(host: host), route: route)
    }

    var requests: [StubURLProtocol.Recorded] { StubURLProtocol.requests(for: host) }

    func upload(_ bytes: Data = jpegHeader) throws -> BlobUpload {
        let file = try TestFixtures.temporaryFile(bytes)
        return BlobUpload(owner: owner, blobID: blobID, contentHash: contentHash, fileURL: file, byteCount: Int64(bytes.count), contentType: "image/jpeg")
    }
}

/// The URLSession transport against a URLProtocol stub: what it sends and how it reads each answer.
struct URLSessionBlobTransportTests {
    /// A file of up to 100 MiB is mapped, never read: a mapping of a file's holes has no pages in memory, a read wrote
    /// every page. It looks at the pages of `data`'s own buffer only, so the suites Swift Testing runs in parallel
    /// cannot move it (a process-wide footprint could, either way).
    @Test(.timeLimit(.minutes(1)))
    func aBlobFileIsMappedNotCopied() throws {
        let size = 64 << 20
        let page = Int(getpagesize())
        let url = try MediaFixtures.sparse(in: FileManager.default.temporaryDirectory, pathExtension: "bin", bytes: size)
        defer { try? FileManager.default.removeItem(at: url) }

        let data = try BlobFile.contents(of: url)
        #expect(data.count == size)
        let pages = try data.withUnsafeBytes { buffer -> (resident: Int, total: Int) in
            // The whole pages inside the buffer: `mincore` needs a page-aligned start and fails on pages that are not mapped.
            let base = Int(bitPattern: buffer.baseAddress)
            let start = (base + page - 1) / page * page
            let end = (base + buffer.count) / page * page
            var vector = [CChar](repeating: 0, count: (end - start) / page)
            try #require(mincore(UnsafeMutableRawPointer(bitPattern: start), end - start, &vector) == 0)
            return (vector.filter { Int32($0) & MINCORE_INCORE != 0 }.count, vector.count)
        }
        #expect(pages.total >= size / page - 1)
        #expect(pages.resident * 16 < pages.total, "\(pages.resident) of \(pages.total) pages are in memory")
    }

    // MARK: /info

    @Test func infoReadsTheFeatureList() async throws {
        let rig = try Rig { _ in
            .response(status: 200, headers: ["Content-Type": "application/json"], body: Data(#"{"features":["path-addressed-storage","conditional-writes"]}"#.utf8))
        }
        #expect(await rig.transport.info(at: rig.storage.endpoint).features == ["path-addressed-storage", "conditional-writes"])
        let request = try #require(rig.requests.first)
        #expect(request.url?.path() == "/info")
        #expect(request.method == "GET")
        #expect(request.headers["Cookie"] == nil)
        #expect(request.headers["pubky-host"] == nil)
    }

    @Test func anyInfoFailureIsAnEmptySet() async throws {
        let oversized = Data(("{\"features\":[\"" + String(repeating: "x", count: 17 * 1024) + "\"]}").utf8)
        let replies: [StubURLProtocol.Reply] = [
            .response(status: 200, body: oversized),
            .response(status: 200, body: Data("not json".utf8)),
            .response(status: 404, body: Data("Not found".utf8)),
            .failure(.timedOut),
        ]
        for reply in replies {
            let rig = try Rig { _ in reply }
            #expect((await rig.transport.info(at: rig.storage.endpoint).features ?? []).isEmpty, "\(reply)")
        }
    }

    @Test func probesReportTheRealStatusOrError() async throws {
        let notFound = try Rig { _ in .response(status: 404, body: Data("Not found".utf8)) }
        let info = await notFound.transport.info(at: notFound.storage.endpoint)
        #expect(info.status == 404)
        #expect(info.features == nil)
        #expect(info.errorCode == nil)

        let offline = try Rig { _ in .failure(.timedOut) }
        let upload = try offline.upload()
        defer { try? FileManager.default.removeItem(at: upload.fileURL) }
        let head = await offline.transport.head(upload, at: offline.storage)
        #expect(head.errorCode == .timedOut)
        #expect(head.status == nil)

        let found = try Rig { _ in .response(status: 200, headers: ["ETag": "\"\(contentHash)\""]) }
        let present = await found.transport.head(try found.upload(), at: found.storage)
        #expect(present.status == 200)
        #expect(present.etag == "\"\(contentHash)\"")
    }

    @Test func aRefusedProbeSendsNothing() async throws {
        let rig = try Rig { _ in .response(status: 200) }
        let local = HomeserverEndpoint.testing(host: "localhost")
        #expect(await rig.transport.info(at: local).refused == .schemeNotAllowed)
        #expect(rig.requests.isEmpty)
    }

    // MARK: HEAD

    @Test func presenceClassifiesEveryAnswer() async throws {
        let cases: [(StubURLProtocol.Reply, BlobPresence)] = [
            (.response(status: 200, headers: ["ETag": "\"\(contentHash)\""]), .matching),
            (.response(status: 404), .absent),
            (.response(status: 200, headers: ["ETag": "\"somethingelse\""]), .differs),
            (.response(status: 200, headers: ["ETag": "W/\"\(contentHash)\""]), .differs),
            (.response(status: 200), .differs),
            (.response(status: 500), .unknown),
            (.response(status: 401), .unknown),
            (.failure(.timedOut), .unknown),
        ]
        for (reply, expected) in cases {
            let rig = try Rig { _ in reply }
            let upload = try rig.upload()
            #expect(await rig.transport.presence(of: upload, at: rig.storage) == expected, "\(reply)")
            try? FileManager.default.removeItem(at: upload.fileURL)
            #expect(rig.requests.map(\.method) == ["HEAD"])
            #expect(rig.requests.first?.headers["Cookie"] == nil)
        }
    }

    // MARK: Session

    @Test func theSessionKeepsNoCookiesCachesOrCredentials() {
        let configuration = URLSession.homeserverUploads().configuration
        #expect(configuration.httpCookieStorage == nil)
        #expect(configuration.httpShouldSetCookies == false)
        #expect(configuration.httpCookieAcceptPolicy == .never)
        #expect(configuration.urlCredentialStorage == nil)
        #expect(configuration.urlCache == nil)
        #expect(configuration.requestCachePolicy == .reloadIgnoringLocalCacheData)
        #expect(configuration.httpAdditionalHeaders?["User-Agent"] as? String == UserAgent.value)
        #expect(configuration.httpAdditionalHeaders?["Cookie"] == nil)
        #expect(configuration.timeoutIntervalForRequest == 60)
        #expect(configuration.timeoutIntervalForResource == 3600)
        #expect(configuration.waitsForConnectivity == false)
        #expect(configuration.tlsMinimumSupportedProtocolVersion == .TLSv12)
        #expect(configuration.httpMaximumConnectionsPerHost == 2)
        #expect(configuration.identifier == nil, "not a background session")
    }

    @Test func bothDelegatesRefuseRedirects() async throws {
        let session = URLSession(configuration: .ephemeral)
        let url = try #require(URL(string: "https://homeserver.pubky.app/x"))
        let task = session.dataTask(with: url)
        let response = try #require(HTTPURLResponse(url: url, statusCode: 307, httpVersion: "HTTP/1.1", headerFields: ["Location": "https://elsewhere.example.org/x"]))
        let next = URLRequest(url: try #require(URL(string: "https://elsewhere.example.org/x")))
        let trust = HomeserverTrust(policy: .production)
        #expect(await UploadTaskDelegate(trust: trust, limits: .head).urlSession(session, task: task, willPerformHTTPRedirection: response, newRequest: next) == nil)
        #expect(await HomeserverSessionDelegate(trust: trust).urlSession(session, task: task, willPerformHTTPRedirection: response, newRequest: next) == nil)
        session.invalidateAndCancel()
    }
}
