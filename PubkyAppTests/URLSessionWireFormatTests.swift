import Foundation
import Network
import os
import Testing
@testable import PubkyApp

private let owner = SDKFixtures.pubky
private let sentinel = "SENTINELCOOKIE123"
private let created = "HTTP/1.1 201 Created\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"

/// The request head as it may be pasted into a PR: the cookie value replaced.
private func redacted(_ head: String) -> String {
    head.replacingOccurrences(of: sentinel, with: "<redacted>")
}

/// What URLSession really puts on the wire for a blob PUT, captured by a loopback listener. The printed, redacted
/// capture shows which headers URLSession adds on its own.
@Suite(.serialized, .timeLimit(.minutes(1)))
struct URLSessionWireFormatTests {
    private func transport(port: Int) -> URLSessionBlobTransport {
        let policy = TransportSecurityPolicy.loopbackForTesting(scheme: .http, port: port)
        return URLSessionBlobTransport(session: .homeserverUploads(policy: policy), builder: StorageRequestBuilder(policy: policy))
    }

    private func put(port: Int, route: StorageRoute, bytes: Data) async throws -> Result<PutOutcome, BlobTransportError> {
        let file = try TestFixtures.temporaryFile(bytes)
        defer { try? FileManager.default.removeItem(at: file) }
        let upload = BlobUpload(owner: owner, blobID: "F9YN1FRPBR0WHXM88VKZAQ49ER", contentHash: "", fileURL: file, byteCount: Int64(bytes.count), contentType: "image/jpeg")
        let storage = ResolvedStorage.testing(endpoint: .testing(scheme: .http, host: "localhost", port: port), route: route)
        let cookie = try SessionCookie(sessionSecret: "\(owner):\(sentinel)", expectedOwner: owner)
        do {
            return .success(try await transport(port: port).put(upload, cookie: cookie, at: storage, progress: nil))
        } catch {
            return .failure(error)
        }
    }

    @Test(arguments: [StorageRoute.pathAddressed, .legacy])
    func theHeaderSetIsExactlyOurs(route: StorageRoute) async throws {
        let listener = try RawHTTPListener { _ in created }
        let port = try await listener.start()
        defer { listener.stop() }
        let bytes = Data(repeating: 0xAB, count: 100_000)

        #expect(try await put(port: port, route: route, bytes: bytes) == .success(.created))
        let capture = try #require(listener.captures.first)
        let headers = headerLines(of: capture.head)
        func values(_ name: String) -> [String] { headers.filter { $0.name.lowercased() == name }.map(\.value) }

        let requestLine = capture.head.split(separator: "\r\n").first.map(String.init) ?? ""
        let path = route == .pathAddressed ? "/storage/\(owner)/pub/pubky.app/blobs/F9YN1FRPBR0WHXM88VKZAQ49ER" : "/pub/pubky.app/blobs/F9YN1FRPBR0WHXM88VKZAQ49ER"
        #expect(requestLine == "PUT \(path) HTTP/1.1")
        #expect(values("cookie") == ["\(owner)=\(sentinel)"], "exactly one Cookie, ours")
        #expect(capture.head.components(separatedBy: sentinel).count == 2, "the secret appears once, in the Cookie header")
        #expect(values("pubky-host") == (route == .legacy ? [owner] : []))
        #expect(values("if-none-match").isEmpty, "unconditional")
        #expect(values("content-length") == ["\(bytes.count)"])
        #expect(values("transfer-encoding").isEmpty, "never chunked")
        #expect(values("expect").isEmpty, "no 100-continue")
        #expect(values("content-type") == ["image/jpeg"])
        #expect(values("user-agent") == [UserAgent.value])
        #expect(values("host") == ["localhost:\(port)"])
        #expect(fingerprint(capture.body) == fingerprint(bytes))

        let ours: Set<String> = ["cookie", "pubky-host", "content-length", "content-type", "user-agent", "accept", "host"]
        // What URLSession adds on its own; the homeserver reads none of these. No `Upload-*` headers: the PUT is a data
        // task, so never a resumable upload (see `aResumableUploadHandOffIsRefused`).
        let added = headers.map { $0.name.lowercased() }.filter { !ours.contains($0) }
        #expect(Set(added) == ["accept-language", "accept-encoding", "connection"], "\(added)")
        #expect(added.count == Set(added).count, "none twice")

        print("""
        --- Wire capture (\(route)), cookie redacted ---
        \(redacted(capture.head))
        --- Added by URLSession: \(added.sorted())
        """)
    }

    /// A file of many MiB is one mapped `httpBody`: it goes out whole with its length, never chunked or as a resumable
    /// upload.
    @Test func aLargeBodyGoesOutWholeAndUnchunked() async throws {
        let listener = try RawHTTPListener { _ in created }
        let port = try await listener.start()
        defer { listener.stop() }
        let block = Data((0..<4096).map { UInt8(truncatingIfNeeded: $0 &* 31) })
        var bytes = Data()
        for _ in 0..<(12 << 20) / block.count { bytes.append(block) }

        #expect(try await put(port: port, route: .pathAddressed, bytes: bytes) == .success(.created))
        let capture = try #require(listener.captures.first)
        let headers = headerLines(of: capture.head)
        func values(_ name: String) -> [String] { headers.filter { $0.name.lowercased() == name }.map(\.value) }
        #expect(values("content-length") == ["\(bytes.count)"])
        #expect(values("transfer-encoding").isEmpty, "never chunked")
        #expect(fingerprint(capture.body) == fingerprint(bytes))
    }

    /// An upload task would be a resumable upload: a `104 Upload Resumption Supported` with a `Location`, then a dropped
    /// connection, would make URLSession send a HEAD to that Location with the hand-set Cookie, before any delegate could
    /// stop it. The PUT is a data task, which URLSession never resumes elsewhere; the 1xx still ends it, reported as a
    /// refused redirect, and nothing reaches the Location.
    @Test func aResumableUploadHandOffIsRefused() async throws {
        let second = try RawHTTPListener { _ in created }
        let secondPort = try await second.start()
        defer { second.stop() }
        let first = try RawHTTPListener(resetsAfterResponse: true) { _ in
            "HTTP/1.1 104 Upload Resumption Supported\r\nUpload-Draft-Interop-Version: 6\r\nLocation: http://localhost:\(secondPort)/uploads/1\r\n\r\n"
        }
        let firstPort = try await first.start()
        defer { first.stop() }

        #expect(try await put(port: firstPort, route: .pathAddressed, bytes: Data(repeating: 2, count: 1000)) == .failure(.redirect(status: 104)))
        try await Task.sleep(for: .milliseconds(500))
        #expect(second.connections == 0, "no HEAD, and so no cookie, went to the Location")
    }

    /// A data task with the body in memory still reports upload progress, up to the full size.
    @Test func progressReachesTheFullSize() async throws {
        let listener = try RawHTTPListener { _ in created }
        let port = try await listener.start()
        defer { listener.stop() }
        let bytes = Data(repeating: 0x5A, count: 300_000)
        let file = try TestFixtures.temporaryFile(bytes)
        defer { try? FileManager.default.removeItem(at: file) }
        let upload = BlobUpload(owner: owner, blobID: "F9YN1FRPBR0WHXM88VKZAQ49ER", contentHash: "", fileURL: file, byteCount: Int64(bytes.count), contentType: "image/jpeg")
        let storage = ResolvedStorage.testing(endpoint: .testing(scheme: .http, host: "localhost", port: port))
        let cookie = try SessionCookie(sessionSecret: "\(owner):\(sentinel)", expectedOwner: owner)
        let reports = OSAllocatedUnfairLock<[(sent: Int64, expected: Int64)]>(initialState: [])

        let outcome = try await transport(port: port).put(upload, cookie: cookie, at: storage) { sent, expected in
            reports.withLock { $0.append((sent, expected)) }
        }
        #expect(outcome == .created)
        let last = try #require(reports.withLock { $0.last })
        #expect(last.sent == Int64(bytes.count))
        #expect(last.expected == Int64(bytes.count))
        #expect(listener.captures.first?.body == bytes)
    }

    @Test func aRedirectIsRefusedAndTheSecondHostSeesNothing() async throws {
        let second = try RawHTTPListener { _ in created }
        let secondPort = try await second.start()
        defer { second.stop() }
        let first = try RawHTTPListener { _ in
            "HTTP/1.1 307 Temporary Redirect\r\nLocation: http://localhost:\(secondPort)/pub/pubky.app/blobs/F9YN1FRPBR0WHXM88VKZAQ49ER\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
        }
        let firstPort = try await first.start()
        defer { first.stop() }

        #expect(try await put(port: firstPort, route: .pathAddressed, bytes: Data(repeating: 1, count: 1000)) == .failure(.redirect(status: 307)))
        try await Task.sleep(for: .milliseconds(300))
        #expect(first.captures.count == 1)
        #expect(second.connections == 0, "the cookie and the body never reached the Location")
    }
}
