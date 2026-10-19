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
    let cookie: SessionCookie

    init(route: StorageRoute = .pathAddressed, _ handler: @escaping StubURLProtocol.Handler) throws {
        StubURLProtocol.register(host: host, handler)
        let session = URLSession.homeserverUploads(policy: .production, configuration: StubURLProtocol.configuration())
        transport = URLSessionBlobTransport(session: session, builder: StorageRequestBuilder(policy: .production))
        storage = .testing(endpoint: .testing(host: host), route: route)
        cookie = try SessionCookie(sessionSecret: "\(owner):SENTINELCOOKIE123", expectedOwner: owner)
    }

    var requests: [StubURLProtocol.Recorded] { StubURLProtocol.requests(for: host) }

    func upload(_ bytes: Data = jpegHeader) throws -> BlobUpload {
        let file = try TestFixtures.temporaryFile(bytes)
        return BlobUpload(owner: owner, blobID: blobID, contentHash: contentHash, fileURL: file, byteCount: Int64(bytes.count), contentType: "image/jpeg")
    }

    func put() async throws -> Result<PutOutcome, BlobTransportError> {
        let upload = try upload()
        defer { try? FileManager.default.removeItem(at: upload.fileURL) }
        do {
            return .success(try await transport.put(upload, cookie: cookie, at: storage, progress: nil))
        } catch {
            return .failure(error)
        }
    }
}

private func http(_ status: Int, _ contentType: String?, _ body: String) -> Result<PutOutcome, BlobTransportError> {
    .failure(.http(status: status, contentType: contentType, bodyPrefix: body))
}

/// The URLSession transport against a URLProtocol stub: what it sends and how it reads each answer.
struct URLSessionBlobTransportTests {
    @Test func theBodyIsTheFileAndTheHeadersAreOurs() async throws {
        let bytes = Data((0..<200_000).map { UInt8(truncatingIfNeeded: $0 &* 31) })
        let rig = try Rig { _ in .response(status: 201) }
        let upload = try rig.upload(bytes)
        defer { try? FileManager.default.removeItem(at: upload.fileURL) }
        // No progress assertion here: a URLProtocol load has no way to report upload progress.
        let outcome = try await rig.transport.put(upload, cookie: rig.cookie, at: rig.storage, progress: nil)
        #expect(outcome == .created)
        let request = try #require(rig.requests.first)
        #expect(request.method == "PUT")
        #expect(fingerprint(request.body) == fingerprint(bytes), "the stub read exactly the file through httpBodyStream")
        #expect(request.headers["Cookie"] == "\(owner)=SENTINELCOOKIE123")
        #expect(request.headers["Content-Type"] == "image/jpeg")
        if let length = request.headers["Content-Length"] { #expect(length == "\(bytes.count)") }
    }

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

    @Test func aSetCookieNeverComesBack() async throws {
        let rig = try Rig { recorded in
            recorded.method == "PUT" ? .response(status: 201, headers: ["Set-Cookie": "planted=1; Path=/"]) : .response(status: 404)
        }
        _ = try await rig.put()
        let upload = try rig.upload()
        _ = await rig.transport.presence(of: upload, at: rig.storage)
        _ = try await rig.put()
        let requests = rig.requests
        #expect(requests.count == 3)
        #expect(requests[1].headers["Cookie"] == nil, "the HEAD carries no cookie, planted or ours")
        #expect(requests[2].headers["Cookie"] == "\(owner)=SENTINELCOOKIE123", "exactly our header, nothing from a jar")
    }

    @Test func only201IsCreatedOtherSuccessesKeepTheirStatus() async throws {
        let created = try Rig { _ in .response(status: 201) }
        #expect(try await created.put() == .success(.created))
        for status in [200, 204] {
            let rig = try Rig { _ in .response(status: status) }
            #expect(try await rig.put() == .success(.accepted(status: status)), "\(status)")
        }
    }

    @Test func errorStatusesKeepTheirContentTypeAndBodyPrefix() async throws {
        let cases: [(Int, String, String)] = [
            (400, "text/plain; charset=utf-8", "Invalid storage owner public key"),
            (401, "text/plain; charset=utf-8", "Unauthorized"),
            (403, "text/plain; charset=utf-8", "User is disabled"),
            (403, "text/plain; charset=utf-8", "Session does not have write access to path"),
            (403, "text/plain; charset=utf-8", "Session user does not match"),
            (403, "text/plain; charset=utf-8", "Write to this path is not allowed"),
            (403, "text/html", "<html><body>Forbidden</body></html>"),
            (404, "text/html", "<html>nginx 404</html>"),
            (409, "text/plain", "Conflict"),
            (412, "text/plain", "Precondition failed"),
            (413, "text/html", "<html>413 Request Entity Too Large</html>"),
            (423, "text/plain", "Locked"),
            (500, "text/plain", "Internal server error"),
            (502, "text/html", "<html>Bad Gateway</html>"),
            (503, "text/plain", "Unavailable"),
            (504, "text/html", "<html>Gateway Time-out</html>"),
            (507, "text/plain", "Insufficient storage"),
            (507, "text/html", "<html>507</html>"),
            (418, "text/plain", "I'm a teapot"),
            (501, "text/plain", "Not implemented"),
            (520, "text/html", "<html>Cloudflare 520</html>"),
            (530, "text/html", "<html>Cloudflare 530</html>"),
        ]
        for (status, type, body) in cases {
            let rig = try Rig { _ in .response(status: status, headers: ["Content-Type": type], body: Data(body.utf8)) }
            #expect(try await rig.put() == http(status, type, body), "\(status) \(type)")
        }
    }

    /// One unconditional attempt, as the web's `putBlob`: nothing waits on `Retry-After`, nothing reads a 412 as stored.
    @Test func a429OrA412IsAnErrorLikeAnyOther() async throws {
        let throttled = try Rig { _ in .response(status: 429, headers: ["Content-Type": "text/plain", "Retry-After": "7"], body: Data("Rate limit exceeded".utf8)) }
        #expect(try await throttled.put() == http(429, "text/plain", "Rate limit exceeded"))
        #expect(throttled.requests.count == 1)

        let locked = try Rig { _ in .response(status: 412) }
        #expect(try await locked.put() == http(412, nil, ""))
        #expect(locked.requests.first?.headers["If-None-Match"] == nil, "the PUT is unconditional")
    }

    /// Through a URLProtocol a 3xx is just a response (only `wasRedirectedTo` redirects), so this checks the mapping;
    /// the delegates' refusal is `URLSessionWireFormatTests.aRedirectIsRefusedAndTheSecondHostSeesNothing`.
    @Test func redirectsAreNeverFollowed() async throws {
        for status in [301, 302, 307, 308] {
            let rig = try Rig { _ in .response(status: status, headers: ["Location": "https://elsewhere.stub-host.org/x"]) }
            #expect(try await rig.put() == .failure(.redirect(status: status)))
            #expect(rig.requests.count == 1)
        }
    }

    @Test func urlErrorsMapToTransportErrors() async throws {
        for code in [URLError.Code.notConnectedToInternet, .timedOut, .networkConnectionLost, .cannotFindHost, .secureConnectionFailed, .dataNotAllowed] {
            let rig = try Rig { _ in .failure(code) }
            #expect(try await rig.put() == .failure(.transport(code)), "\(code)")
        }
    }

    @Test func aFileThatCannotBeReadSendsNothing() async throws {
        let rig = try Rig { _ in .response(status: 201) }
        let upload = try rig.upload()
        // Gone before the PUT: the scratch directory emptied at sign-out, say.
        try FileManager.default.removeItem(at: upload.fileURL)
        do {
            _ = try await rig.transport.put(upload, cookie: rig.cookie, at: rig.storage, progress: nil)
            Issue.record("the PUT should have failed")
        } catch {
            #expect(error == .transport(.cannotOpenFile))
        }
        #expect(rig.requests.isEmpty, "no request, so no cookie, left")
    }

    @Test(.timeLimit(.minutes(1))) func cancellingTheCallerCancelsTheUpload() async throws {
        let rig = try Rig { _ in .hang }
        let task = Task { try await rig.put() }
        while rig.requests.isEmpty { try await Task.sleep(for: .milliseconds(5)) }
        task.cancel()
        #expect(try await task.value == .failure(.cancelled))
    }

    @Test(.timeLimit(.minutes(1))) func aHugeErrorBodyIsCutOffAfterTheCap() async throws {
        // 50 MiB of 500 body, streamed without Content-Length.
        let chunk = Data(repeating: 0x41, count: 64 * 1024)
        let rig = try Rig { _ in .streaming(status: 500, headers: ["Content-Type": "text/plain"], chunk: chunk, count: 800) }
        let result = try await rig.put()
        guard case .failure(.http(let status, _, let prefix)) = result else {
            Issue.record("expected an HTTP error, got \(result)")
            return
        }
        #expect(status == 500)
        #expect(prefix.utf8.count <= 256)
        #expect(prefix == String(repeating: "A", count: 256))
        let streamed = StubURLProtocol.streamedBytes(for: rig.host)
        #expect(streamed < 8 * 1024 * 1024, "the load stopped soon after the 64 KiB cap, not after 50 MiB: \(streamed) bytes")
    }

    @Test func aDeclaredHugeBodyIsRefusedAtTheResponse() async throws {
        let chunk = Data(repeating: 0x42, count: 64 * 1024)
        let rig = try Rig { _ in .streaming(status: 500, headers: ["Content-Length": "\(50 * 1024 * 1024)"], chunk: chunk, count: 800) }
        guard case .failure(.http(let status, _, let prefix)) = try await rig.put() else {
            Issue.record("expected an HTTP error")
            return
        }
        #expect(status == 500, "the status still counts")
        // Only the declared-length check refuses before any data: the streaming cap would have kept 256 bytes first.
        #expect(prefix.isEmpty, "refused at the response, not after the first chunks")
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
        #expect(await UploadTaskDelegate(trust: trust, limits: .put).urlSession(session, task: task, willPerformHTTPRedirection: response, newRequest: next) == nil)
        #expect(await HomeserverSessionDelegate(trust: trust).urlSession(session, task: task, willPerformHTTPRedirection: response, newRequest: next) == nil)
        session.invalidateAndCancel()
    }
}
