import Foundation
import Security

/// Server-trust decisions for the homeserver session (architecture.md, Binary uploads).
///
/// A host in `policy.anchoredHosts` is evaluated against those roots **only** (`SecTrustSetAnchorCertificatesOnly`),
/// so a TLS-inspection root installed by MDM or the user cannot see the requests. Every other host gets iOS system
/// trust, a documented residual. This is the only file in the app that creates a `URLCredential` from a trust.
struct HomeserverTrust: Sendable {
    let policy: TransportSecurityPolicy

    enum Decision: Equatable, Sendable {
        /// Not ours to decide: system trust, or no credential for Basic, Digest, NTLM and client certificates.
        case performDefaultHandling
        /// The anchored evaluation passed.
        case useCredential
        /// The anchored evaluation failed: the connection must not proceed.
        case reject
    }

    /// Anchored evaluation of `serverTrust` for `host`. Pure apart from mutating the trust's anchors.
    func decide(authenticationMethod: String, host: String, serverTrust: SecTrust?) -> Decision {
        guard authenticationMethod == NSURLAuthenticationMethodServerTrust, let serverTrust else { return .performDefaultHandling }
        guard let anchors = policy.anchoredHosts[host.lowercased()] else { return .performDefaultHandling }
        let certificates = anchors.compactMap { SecCertificateCreateWithData(nil, $0 as CFData) }
        // No anchor that parses: fail closed rather than fall back to system trust.
        guard !certificates.isEmpty,
              SecTrustSetAnchorCertificates(serverTrust, certificates as CFArray) == errSecSuccess,
              SecTrustSetAnchorCertificatesOnly(serverTrust, true) == errSecSuccess,
              SecTrustEvaluateWithError(serverTrust, nil)
        else { return .reject }
        return .useCredential
    }

    /// What a delegate answers a challenge with. `rejected` is true when the anchored evaluation failed, so the
    /// transport can report the resulting `-999` as an untrusted certificate instead of a cancellation.
    func disposition(for challenge: URLAuthenticationChallenge) -> (disposition: URLSession.AuthChallengeDisposition, credential: URLCredential?, rejected: Bool) {
        let space = challenge.protectionSpace
        switch decide(authenticationMethod: space.authenticationMethod, host: space.host, serverTrust: space.serverTrust) {
        case .performDefaultHandling:
            return (.performDefaultHandling, nil, false)
        case .reject:
            return (.cancelAuthenticationChallenge, nil, true)
        case .useCredential:
            guard let trust = space.serverTrust else { return (.cancelAuthenticationChallenge, nil, true) }
            return (.useCredential, URLCredential(trust: trust), false)
        }
    }
}

/// The four ISRG roots homeserver.pubky.app is anchored to (DER, from https://letsencrypt.org/certificates/, bundled
/// in `Resources/ISRG`). ISRG Root X1 (expires 2035-06-04), ISRG Root X2 (2040-09-17), Root YE and Root YR (2045-09-02).
enum ISRGRoots {
    static let resourceNames = ["isrgrootx1", "isrg-root-x2", "root-ye", "root-yr"]

    /// SHA-256 of each file, colon-separated upper-case hex, as published by Let's Encrypt. A unit test pins them.
    static let sha256 = [
        "isrgrootx1": "96:BC:EC:06:26:49:76:F3:74:60:77:9A:CF:28:C5:A7:CF:E8:A3:C0:AA:E1:1A:8F:FC:EE:05:C0:BD:DF:08:C6",
        "isrg-root-x2": "69:72:9B:8E:15:A8:6E:FC:17:7A:57:AF:B7:17:1D:FC:64:AD:D2:8C:2F:CA:8C:F1:50:7E:34:45:3C:CB:14:70",
        "root-ye": "E1:4F:FC:AD:5B:00:25:73:10:06:CA:A4:3A:12:1A:22:D8:E9:70:0F:4F:B9:CF:85:2F:02:A7:08:AA:5D:56:66",
        "root-yr": "E5:7B:7E:6F:15:0C:41:91:02:E8:D5:C0:55:72:9F:F9:67:B9:D1:A8:29:BF:00:CE:C8:9C:A6:04:EB:F4:A8:6F",
    ]

    /// The bundled files. A missing file leaves fewer anchors; with none, anchored hosts fail closed.
    static let der: [Data] = resourceNames.compactMap { name in
        Bundle.main.url(forResource: name, withExtension: "der").flatMap { try? Data(contentsOf: $0) }
    }
}
