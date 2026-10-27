import CryptoKit
import Foundation
import Network
import os
import Testing
@testable import PubkyApp

/// A body's byte count and SHA-256, compared in place of the bytes: when two large `Data` differ, `#expect`'s
/// collection diff can run the test host out of memory instead of reporting the failure.
func fingerprint(_ data: Data) -> String {
    "\(data.count) bytes, SHA-256 " + SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
}

/// Fixture files bundled with the test target (`PubkyAppTests/Fixtures`, copied flat into the bundle).
enum TestFixtures {
    private final class BundleToken {}

    static func data(_ name: String, _ ext: String) throws -> Data {
        let url = try #require(Bundle(for: BundleToken.self).url(forResource: name, withExtension: ext), "fixture \(name).\(ext) is in the test bundle")
        return try Data(contentsOf: url)
    }

    /// A temporary file holding `bytes`; the caller removes it.
    static func temporaryFile(_ bytes: Data, ext: String = "jpg") throws -> URL {
        let url = FileManager.default.temporaryDirectory.appending(path: "upload-test-\(UUID().uuidString).\(ext)")
        try bytes.write(to: url)
        return url
    }

    /// A host no test shares, which the production host policy accepts; only `StubURLProtocol` answers it.
    static func stubHost() -> String {
        "\(UUID().uuidString.lowercased()).stub-host.org"
    }
}

/// A URLProtocol answering requests for registered hosts, so each test owns its own host and tests can run in
/// parallel. Records every request with the body read from `httpBodyStream`. The only `@unchecked Sendable` type of
/// these tests: URLProtocol is a Foundation class whose instances the loading system drives.
final class StubURLProtocol: URLProtocol, @unchecked Sendable {
    enum Reply: Sendable {
        case response(status: Int, headers: [String: String] = [:], body: Data = Data())
        /// Headers, then `count` chunks, one per millisecond, until the client stops the load.
        case streaming(status: Int, headers: [String: String] = [:], chunk: Data, count: Int)
        case failure(URLError.Code)
        /// Never answers: the load ends only when it is stopped.
        case hang
    }

    struct Recorded: Sendable {
        let method: String
        let url: URL?
        let headers: [String: String]
        let body: Data
    }

    typealias Handler = @Sendable (Recorded) -> Reply

    private struct Registry {
        var handlers: [String: Handler] = [:]
        var recorded: [String: [Recorded]] = [:]
        /// Bytes each host streamed before its load was stopped.
        var streamed: [String: Int] = [:]
    }

    private static let registry = OSAllocatedUnfairLock(uncheckedState: Registry())

    static func register(host: String, _ handler: @escaping Handler) {
        registry.withLockUnchecked { $0.handlers[host] = handler }
    }

    static func requests(for host: String) -> [Recorded] {
        registry.withLockUnchecked { $0.recorded[host] ?? [] }
    }

    static func streamedBytes(for host: String) -> Int {
        registry.withLockUnchecked { $0.streamed[host] ?? 0 }
    }

    /// A configuration of the upload session with this stub in front.
    static func configuration() -> URLSessionConfiguration {
        let configuration = URLSessionConfiguration.homeserverUploads()
        configuration.protocolClasses = [StubURLProtocol.self]
        return configuration
    }

    private let stopped = OSAllocatedUnfairLock(initialState: false)

    override class func canInit(with request: URLRequest) -> Bool {
        guard let host = request.url?.host() else { return false }
        return registry.withLockUnchecked { $0.handlers[host] != nil }
    }

    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }

    override func startLoading() {
        guard let url = request.url, let host = url.host(),
              let handler = Self.registry.withLockUnchecked({ $0.handlers[host] })
        else {
            client?.urlProtocol(self, didFailWithError: URLError(.unsupportedURL))
            return
        }
        let recorded = Recorded(method: request.httpMethod ?? "GET", url: url, headers: request.allHTTPHeaderFields ?? [:], body: Self.body(of: request))
        Self.registry.withLockUnchecked { $0.recorded[host, default: []].append(recorded) }

        switch handler(recorded) {
        case .failure(let code):
            client?.urlProtocol(self, didFailWithError: URLError(code))
        case .hang:
            break
        case .response(let status, let headers, let body):
            respond(url: url, status: status, headers: headers)
            if !body.isEmpty { client?.urlProtocol(self, didLoad: body) }
            client?.urlProtocolDidFinishLoading(self)
        case .streaming(let status, let headers, let chunk, let count):
            respond(url: url, status: status, headers: headers)
            stream(chunk, remaining: count, host: host)
        }
    }

    override func stopLoading() {
        stopped.withLock { $0 = true }
    }

    private func respond(url: URL, status: Int, headers: [String: String]) {
        let response = HTTPURLResponse(url: url, statusCode: status, httpVersion: "HTTP/1.1", headerFields: headers)!
        client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
    }

    /// One chunk per millisecond, off the loading thread, until stopped: a client that cancels after its cap sees the
    /// stream stop early instead of the whole body being queued at once.
    private func stream(_ chunk: Data, remaining: Int, host: String) {
        DispatchQueue.global().asyncAfter(deadline: .now() + .milliseconds(1)) { [self] in
            guard !stopped.withLock({ $0 }) else { return }
            guard remaining > 0 else {
                client?.urlProtocolDidFinishLoading(self)
                return
            }
            Self.registry.withLockUnchecked { $0.streamed[host, default: 0] += chunk.count }
            client?.urlProtocol(self, didLoad: chunk)
            stream(chunk, remaining: remaining - 1, host: host)
        }
    }

    private static func body(of request: URLRequest) -> Data {
        if let body = request.httpBody { return body }
        guard let stream = request.httpBodyStream else { return Data() }
        stream.open()
        defer { stream.close() }
        var data = Data()
        var buffer = [UInt8](repeating: 0, count: 64 * 1024)
        while stream.hasBytesAvailable {
            let read = stream.read(&buffer, maxLength: buffer.count)
            guard read > 0 else { break }
            data.append(buffer, count: read)
        }
        return data
    }
}

/// A plain TCP listener on the loopback interface that speaks just enough HTTP/1.1 to capture a request head (and
/// read its body) and send one canned response. Used by the wire tests, which need the bytes URLSession really sends.
final class RawHTTPListener: @unchecked Sendable {
    struct Capture: Sendable {
        /// The request line and header lines, exactly as received.
        let head: String
        let body: Data
    }

    private struct State {
        var captures: [Capture] = []
        var connections = 0
        var receivedBytes = 0
    }

    private let listener: NWListener
    private let respond: @Sendable (Capture) -> String
    private let resetsAfterResponse: Bool
    private let queue = DispatchQueue(label: "app.pubky.mobile.tests.listener")
    private let state = OSAllocatedUnfairLock(uncheckedState: State())

    /// `tls` nil: plain HTTP.
    /// `resetsAfterResponse`: drop the connection without a clean close once the response is out (a server that
    /// hands an upload off and goes away).
    init(tls: NWProtocolTLS.Options? = nil, resetsAfterResponse: Bool = false, respond: @escaping @Sendable (Capture) -> String) throws {
        self.resetsAfterResponse = resetsAfterResponse
        let parameters = tls.map { NWParameters(tls: $0, tcp: NWProtocolTCP.Options()) } ?? NWParameters.tcp
        // Loopback only. (`acceptLocalOnly` makes the simulator refuse loopback connections: the listener is ready but
        // never sees one.)
        parameters.requiredInterfaceType = .loopback
        listener = try NWListener(using: parameters, on: .any)
        self.respond = respond
    }

    var captures: [Capture] { state.withLockUnchecked { $0.captures } }
    var connections: Int { state.withLockUnchecked { $0.connections } }
    /// Application bytes received (after TLS, when TLS is on).
    var receivedBytes: Int { state.withLockUnchecked { $0.receivedBytes } }

    /// Starts listening and returns the port.
    func start() async throws -> Int {
        listener.newConnectionHandler = { [self] connection in
            state.withLockUnchecked { $0.connections += 1 }
            connection.start(queue: queue)
            receive(on: connection, buffer: Data())
        }
        return try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Int, any Error>) in
            let resumed = OSAllocatedUnfairLock(initialState: false)
            listener.stateUpdateHandler = { [listener] state in
                let result: Result<Int, any Error>
                switch state {
                case .ready: result = .success(Int(listener.port?.rawValue ?? 0))
                case .failed(let error): result = .failure(error)
                default: return
                }
                // Ready or failed, whichever comes first, resumes; later state changes are ignored.
                let first = resumed.withLock { done -> Bool in
                    defer { done = true }
                    return !done
                }
                if first { continuation.resume(with: result) }
            }
            listener.start(queue: queue)
        }
    }

    func stop() {
        listener.cancel()
    }

    private func receive(on connection: NWConnection, buffer: Data) {
        connection.receive(minimumIncompleteLength: 1, maximumLength: 64 * 1024) { [self] data, _, isComplete, error in
            var buffer = buffer
            if let data {
                buffer.append(data)
                state.withLockUnchecked { $0.receivedBytes += data.count }
            }
            if let capture = Self.complete(buffer) {
                state.withLockUnchecked { $0.captures.append(capture) }
                let reset = resetsAfterResponse
                connection.send(content: Data(respond(capture).utf8), completion: .contentProcessed { _ in
                    if reset { connection.forceCancel() } else { connection.cancel() }
                })
                return
            }
            if isComplete || error != nil {
                connection.cancel()
                return
            }
            receive(on: connection, buffer: buffer)
        }
    }

    /// A request is complete once its head and `Content-Length` bytes of body have arrived.
    private static func complete(_ buffer: Data) -> Capture? {
        guard let end = buffer.range(of: Data("\r\n\r\n".utf8)) else { return nil }
        let head = String(decoding: buffer[..<end.lowerBound], as: UTF8.self)
        let length = head.split(separator: "\r\n").compactMap { line -> Int? in
            let parts = line.split(separator: ":", maxSplits: 1)
            guard parts.count == 2, parts[0].lowercased() == "content-length" else { return nil }
            return Int(parts[1].trimmingCharacters(in: .whitespaces))
        }.first ?? 0
        let body = buffer[end.upperBound...]
        guard body.count >= length else { return nil }
        return Capture(head: head, body: Data(body.prefix(length)))
    }
}

/// Header lines of a captured head (not the request line), as (name, value) in order.
func headerLines(of head: String) -> [(name: String, value: String)] {
    head.split(separator: "\r\n").dropFirst().compactMap { line in
        let parts = line.split(separator: ":", maxSplits: 1)
        guard parts.count == 2 else { return nil }
        return (String(parts[0]), parts[1].trimmingCharacters(in: .whitespaces))
    }
}
