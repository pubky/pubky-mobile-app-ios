import CryptoKit
import Foundation
import Security
import Testing
@testable import PubkyApp

/// The chain homeserver.pubky.app served on 2026-09-30 (`openssl s_client -showcerts`): leaf `homeserver.pubky.app`
/// (2026-08-16 → 2026-11-14) ← YE2 ← Root YE ← ISRG Root X2 ← ISRG Root X1, evaluated at a fixed date inside the
/// leaf's validity and without network fetches.
private func productionTrust(host: String = "homeserver.pubky.app") throws -> SecTrust {
    let certificates = try (1...4).map { index in
        try #require(SecCertificateCreateWithData(nil, try TestFixtures.data("production-chain-\(index)", "der") as CFData))
    }
    var trust: SecTrust?
    let status = SecTrustCreateWithCertificates(certificates as CFArray, SecPolicyCreateSSL(true, host as CFString), &trust)
    #expect(status == errSecSuccess)
    let created = try #require(trust)
    let verifyDate = try #require(Calendar(identifier: .gregorian).date(from: DateComponents(year: 2026, month: 10, day: 1)))
    #expect(SecTrustSetVerifyDate(created, verifyDate as CFDate) == errSecSuccess)
    #expect(SecTrustSetNetworkFetchAllowed(created, false) == errSecSuccess)
    return created
}

/// A challenge of another kind than server trust (Basic, Digest, NTLM, client certificate), with a sender that does
/// nothing: the delegates answer through their return value.
private func challenge(_ method: String, host: String = "homeserver.pubky.app") -> URLAuthenticationChallenge {
    let space = URLProtectionSpace(host: host, port: 443, protocol: NSURLProtectionSpaceHTTPS, realm: "realm", authenticationMethod: method)
    return URLAuthenticationChallenge(protectionSpace: space, proposedCredential: nil, previousFailureCount: 0, failureResponse: nil, error: nil, sender: InertChallengeSender())
}

/// A server-trust protection space carrying a given trust; the real class only gets one from the loading system.
private final class ServerTrustSpace: URLProtectionSpace, @unchecked Sendable {
    private let trust: SecTrust

    init(host: String, trust: SecTrust) {
        self.trust = trust
        super.init(host: host, port: 443, protocol: NSURLProtectionSpaceHTTPS, realm: nil, authenticationMethod: NSURLAuthenticationMethodServerTrust)
    }

    required init?(coder: NSCoder) {
        return nil
    }

    override var serverTrust: SecTrust? { trust }
}

/// A server-trust challenge for homeserver.pubky.app with a fresh copy of the production chain.
private func productionChallenge() throws -> URLAuthenticationChallenge {
    let space = ServerTrustSpace(host: "homeserver.pubky.app", trust: try productionTrust())
    return URLAuthenticationChallenge(protectionSpace: space, proposedCredential: nil, previousFailureCount: 0, failureResponse: nil, error: nil, sender: InertChallengeSender())
}

private final class InertChallengeSender: NSObject, URLAuthenticationChallengeSender {
    func use(_ credential: URLCredential, for challenge: URLAuthenticationChallenge) {}
    func continueWithoutCredential(for challenge: URLAuthenticationChallenge) {}
    func cancel(_ challenge: URLAuthenticationChallenge) {}
}

/// Which roots a host's chain is checked against (architecture.md, Binary uploads).
struct HomeserverTrustTests {
    private let serverTrust = NSURLAuthenticationMethodServerTrust

    @Test func theProductionChainIsTrustedThroughTheISRGAnchors() throws {
        #expect(ISRGRoots.der.count == 4, "all four roots are bundled with the app")
        let decision = HomeserverTrust(policy: .production).decide(authenticationMethod: serverTrust, host: "homeserver.pubky.app", serverTrust: try productionTrust())
        #expect(decision == .useCredential)
    }

    @Test func theSameChainWithAnUnrelatedAnchorIsRejected() throws {
        let unrelated = try TestFixtures.data("unrelated-root", "der")
        let policy = TransportSecurityPolicy.anchoredForTesting(["homeserver.pubky.app": [unrelated]])
        let decision = HomeserverTrust(policy: policy).decide(authenticationMethod: serverTrust, host: "homeserver.pubky.app", serverTrust: try productionTrust())
        #expect(decision == .reject, "anchors only: the system roots do not rescue it")
    }

    @Test func anAnchoredChainIsAnsweredWithATrustCredential() throws {
        let answer = HomeserverTrust(policy: .production).disposition(for: try productionChallenge())
        #expect(answer.disposition == .useCredential)
        #expect(answer.credential != nil)
        #expect(!answer.rejected)
    }

    /// A rejected chain cancels the challenge, and the task delegate records it, so the `-999` that follows is
    /// reported as an untrusted certificate, never as a cancellation.
    @Test func aRejectedChainCancelsTheChallengeAndIsRecorded() async throws {
        let policy = TransportSecurityPolicy.anchoredForTesting(["homeserver.pubky.app": [try TestFixtures.data("unrelated-root", "der")]])
        let answer = HomeserverTrust(policy: policy).disposition(for: try productionChallenge())
        #expect(answer.disposition == .cancelAuthenticationChallenge)
        #expect(answer.credential == nil)
        #expect(answer.rejected)

        let session = URLSession(configuration: .ephemeral)
        let task = session.dataTask(with: try #require(URL(string: "https://homeserver.pubky.app/info")))
        let delegate = UploadTaskDelegate(trust: HomeserverTrust(policy: policy), limits: .head)
        let fromTask = await delegate.urlSession(session, task: task, didReceive: try productionChallenge())
        #expect(fromTask.0 == .cancelAuthenticationChallenge)
        delegate.urlSession(session, task: task, didCompleteWithError: URLError(.cancelled))
        let outcome = await delegate.outcome()
        #expect(outcome.trustRejected)
        #expect(throws: BlobTransportError.transport(.serverCertificateUntrusted)) { try URLSessionBlobTransport.status(of: outcome) }
        session.invalidateAndCancel()
    }

    @Test func noParsableAnchorFailsClosed() throws {
        let policy = TransportSecurityPolicy.anchoredForTesting(["homeserver.pubky.app": [Data("not a certificate".utf8)]])
        let decision = HomeserverTrust(policy: policy).decide(authenticationMethod: serverTrust, host: "homeserver.pubky.app", serverTrust: try productionTrust())
        #expect(decision == .reject)
    }

    @Test func aHostWithoutAnchorsGetsSystemTrustNeverACredential() throws {
        let decision = HomeserverTrust(policy: .production).decide(authenticationMethod: serverTrust, host: "hs.example.org", serverTrust: try productionTrust(host: "hs.example.org"))
        #expect(decision == .performDefaultHandling)
    }

    @Test func otherChallengesGetDefaultHandlingFromBothDelegates() async throws {
        let session = URLSession(configuration: .ephemeral)
        let task = session.dataTask(with: try #require(URL(string: "https://homeserver.pubky.app/x")))
        let trust = HomeserverTrust(policy: .production)
        let methods = [NSURLAuthenticationMethodHTTPBasic, NSURLAuthenticationMethodHTTPDigest, NSURLAuthenticationMethodNTLM, NSURLAuthenticationMethodClientCertificate, NSURLAuthenticationMethodDefault]
        for method in methods {
            let fromTask = await UploadTaskDelegate(trust: trust, limits: .head).urlSession(session, task: task, didReceive: challenge(method))
            let fromSession = await HomeserverSessionDelegate(trust: trust).urlSession(session, task: task, didReceive: challenge(method))
            #expect(fromTask.0 == .performDefaultHandling && fromTask.1 == nil, "\(method)")
            #expect(fromSession.0 == .performDefaultHandling && fromSession.1 == nil, "\(method)")
        }
        session.invalidateAndCancel()
    }

    @Test func theBundledAnchorsAreTheLetsEncryptRoots() throws {
        for name in ISRGRoots.resourceNames {
            let url = try #require(Bundle.main.url(forResource: name, withExtension: "der"), "\(name).der is bundled")
            let digest = SHA256.hash(data: try Data(contentsOf: url)).map { String(format: "%02X", $0) }.joined(separator: ":")
            #expect(digest == ISRGRoots.sha256[name], "\(name)")
        }
        #expect(ISRGRoots.sha256.count == 4)
    }

    /// Nothing else in the app may turn a trust into a credential.
    @Test func onlyHomeserverTrustCreatesATrustCredential() throws {
        let appSources = URL(filePath: #filePath).deletingLastPathComponent().deletingLastPathComponent().appending(path: "PubkyApp")
        let enumerator = try #require(FileManager.default.enumerator(at: appSources, includingPropertiesForKeys: nil), "the app's sources are next to the tests")
        var offenders: [String] = []
        var scanned = 0
        for case let file as URL in enumerator where file.pathExtension == "swift" {
            scanned += 1
            let text = try String(contentsOf: file, encoding: .utf8)
            if text.contains("URLCredential(trust:"), file.lastPathComponent != "HomeserverTrust.swift" { offenders.append(file.lastPathComponent) }
        }
        #expect(scanned > 50, "the scan saw the app's sources")
        #expect(offenders.isEmpty, "\(offenders)")
    }
}
