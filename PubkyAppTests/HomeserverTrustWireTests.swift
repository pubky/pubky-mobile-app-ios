import Foundation
import Network
import Security
import Testing
@testable import PubkyApp

private let owner = SDKFixtures.pubky
private let created = "HTTP/1.1 201 Created\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"

/// The `localhost` identity of `Fixtures/Trust/localhost-identity.p12` (public test material: a "Pubky Test Root" and a
/// `localhost` leaf valid until 2028-12-28, password `pubky-test`). Regenerate before then with:
///
///     openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -keyout root.key -out root.pem -days 7300 \
///       -subj "/CN=Pubky Test Root" -addext "basicConstraints=critical,CA:TRUE" -addext "keyUsage=critical,keyCertSign,cRLSign"
///     openssl req -new -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -keyout leaf.key -out leaf.csr -subj "/CN=localhost"
///     printf 'basicConstraints=critical,CA:FALSE\nkeyUsage=critical,digitalSignature\nextendedKeyUsage=serverAuth\nsubjectAltName=DNS:localhost\n' > leaf.ext
///     openssl x509 -req -in leaf.csr -CA root.pem -CAkey root.key -CAcreateserial -out leaf.pem -days 820 -sha256 -extfile leaf.ext
///     openssl x509 -in root.pem -outform der -out test-root.der
///     openssl pkcs12 -export -inkey leaf.key -in leaf.pem -certfile root.pem -out localhost-identity.p12 \
///       -passout pass:pubky-test -certpbe PBE-SHA1-3DES -keypbe PBE-SHA1-3DES -macalg sha1
private func testIdentity() throws -> SecIdentity? {
    let data = try TestFixtures.data("localhost-identity", "p12")
    var items: CFArray?
    let status = SecPKCS12Import(data as CFData, [kSecImportExportPassphrase as String: "pubky-test"] as CFDictionary, &items)
    guard status == errSecSuccess, let first = (items as? [[String: Any]])?.first, let identity = first[kSecImportItemIdentity as String] else { return nil }
    return (identity as! SecIdentity)
}

/// Whether this test host can import the PKCS#12 identity. Where it cannot, the suite shows as skipped (with this
/// reason) instead of passing silently, and the pure `HomeserverTrustTests` remain the evidence.
private var testIdentityAvailable: Bool {
    (try? testIdentity()) != nil
}

/// A TLS listener on loopback serving the test identity. A listener that does not start fails the test.
private func tlsListener() async throws -> (RawHTTPListener, Int) {
    let identity = try #require(try testIdentity())
    let secIdentity = try #require(sec_identity_create(identity))
    let options = NWProtocolTLS.Options()
    sec_protocol_options_set_local_identity(options.securityProtocolOptions, secIdentity)
    let listener = try RawHTTPListener(tls: options) { _ in created }
    return (listener, try await listener.start())
}

/// Real TLS handshakes against the upload session (§8.2 of the upload plan): an anchored host is trusted only through
/// its anchors, and there is no path that accepts any certificate. Also shows which delegate gets the challenge (U22):
/// a rejection reported as `.serverCertificateUntrusted` was recorded by the task's own delegate.
@Suite(.serialized, .timeLimit(.minutes(1)), .enabled(if: testIdentityAvailable, "SecPKCS12Import produced no identity in this test host"))
struct HomeserverTrustWireTests {
    private func put(port: Int, anchors: [String: [Data]]) async throws -> Result<PutOutcome, BlobTransportError> {
        let policy = TransportSecurityPolicy.loopbackForTesting(scheme: .https, port: port, anchoredHosts: anchors)
        let transport = URLSessionBlobTransport(session: .homeserverUploads(policy: policy), builder: StorageRequestBuilder(policy: policy))
        let bytes = Data(repeating: 7, count: 2048)
        let file = try TestFixtures.temporaryFile(bytes)
        defer { try? FileManager.default.removeItem(at: file) }
        let upload = BlobUpload(owner: owner, blobID: "F9YN1FRPBR0WHXM88VKZAQ49ER", contentHash: "", fileURL: file, byteCount: Int64(bytes.count), contentType: "image/jpeg")
        let storage = ResolvedStorage.testing(endpoint: .testing(scheme: .https, host: "localhost", port: port))
        let cookie = try SessionCookie(sessionSecret: "\(owner):SENTINELCOOKIE123", expectedOwner: owner)
        do {
            return .success(try await transport.put(upload, cookie: cookie, at: storage, ifNoneMatch: false, progress: nil))
        } catch {
            return .failure(error)
        }
    }

    @Test func anchoredToItsOwnRootTheUploadGoesThrough() async throws {
        let (listener, port) = try await tlsListener()
        defer { listener.stop() }
        let root = try TestFixtures.data("test-root", "der")
        #expect(try await put(port: port, anchors: ["localhost": [root]]) == .success(.created))
        #expect(listener.captures.count == 1)
    }

    @Test func anchoredToTheISRGRootsTheCookieNeverLeaves() async throws {
        let (listener, port) = try await tlsListener()
        defer { listener.stop() }
        #expect(try await put(port: port, anchors: ["localhost": ISRGRoots.der]) == .failure(.transport(.serverCertificateUntrusted)))
        #expect(listener.connections >= 1, "the listener took the connection: it is the handshake that failed")
        #expect(listener.receivedBytes == 0, "no HTTP bytes: the handshake stopped before the request")
    }

    @Test func withoutAnchorsSystemTrustRefusesTheTestRoot() async throws {
        let (listener, port) = try await tlsListener()
        defer { listener.stop() }
        let result = try await put(port: port, anchors: [:])
        guard case .failure(.transport(let code)) = result else {
            Issue.record("expected a TLS failure, got \(result)")
            return
        }
        let tlsFailures: Set<URLError.Code> = [.serverCertificateUntrusted, .serverCertificateHasUnknownRoot, .serverCertificateHasBadDate, .serverCertificateNotYetValid, .secureConnectionFailed]
        #expect(tlsFailures.contains(code), "\(code)")
        #expect(listener.connections >= 1, "the listener took the connection: it is the handshake that failed")
        #expect(listener.receivedBytes == 0)
    }
}
