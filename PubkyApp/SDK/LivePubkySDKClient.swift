import Foundation
import PubkyCoreKit

/// Production `PubkySDKClient` backed by the vendored pubky-core-ffi bindings.
///
/// Three kinds of execution lane:
/// - the general lane, one serial thread for the auth calls (start, approve, revalidate, sign out) and the key
///   derivation, which return promptly and must never queue behind data traffic;
/// - the homeserver lane, one serial thread for the data calls (put, delete, list, get) and the PKARR resolution
///   calls (homeserver of a user, HTTPS records of a key). Each of those is
///   PKARR resolution plus a homeserver round trip with no app-side timeout, and a screen can queue a dozen
///   of them (custom feeds, settings sync), so a slow homeserver delays other data calls but never a
///   sign-in, a restore or a sign-out;
/// - detached workers, one throwaway thread per `awaitCookieAuthApproval`, because that call can
///   block indefinitely and must never hold up restore, sign-out or late-session revocation.
///
/// Rust panics surface as `fatalError` through the generated `try!` wrappers. That is a crash by
/// design; nothing here attempts to catch it.
final class LivePubkySDKClient: PubkySDKClient {
    private let generalLane: SerialLane
    private let homeserverLane: SerialLane

    /// The lanes are injectable so a test can park one and watch the other keep working.
    init(
        generalLane: SerialLane = SerialLane(name: "app.pubky.mobile.sdk.general"),
        homeserverLane: SerialLane = SerialLane(name: "app.pubky.mobile.sdk.homeserver")
    ) {
        self.generalLane = generalLane
        self.homeserverLane = homeserverLane
    }

    func startCookieAuthFlow(capabilities: String) async -> [String] {
        await generalLane.run { PubkyCoreKit.startCookieAuthFlow(capabilitiesStr: capabilities) }
    }

    func awaitCookieAuthApproval() async -> [String] {
        await DetachedBlockingWorker.run(name: "app.pubky.mobile.sdk.await") {
            PubkyCoreKit.awaitCookieAuthApproval()
        }
    }

    func approveAuthorization(url: String, secretKey: String) async -> [String] {
        await generalLane.run { PubkyCoreKit.auth(url: url, secretKey: secretKey) }
    }

    func publicKey(secretKey: String) async -> [String] {
        await generalLane.run { PubkyCoreKit.getPublicKeyFromSecretKey(secretKey: secretKey) }
    }

    func revalidateSession(sessionSecret: String) async -> [String] {
        await generalLane.run { PubkyCoreKit.revalidateSession(sessionSecret: sessionSecret) }
    }

    func signOut(sessionSecret: String) async -> [String] {
        await generalLane.run { PubkyCoreKit.signOut(sessionSecret: sessionSecret) }
    }

    func putWithSession(url: String, content: String, sessionSecret: String) async -> [String] {
        await homeserverLane.run { PubkyCoreKit.putWithSession(url: url, content: content, sessionSecret: sessionSecret) }
    }

    func deleteWithSession(url: String, sessionSecret: String) async -> [String] {
        await homeserverLane.run { PubkyCoreKit.deleteWithSession(url: url, sessionSecret: sessionSecret) }
    }

    func listPublic(url: String) async -> [String] {
        await homeserverLane.run { PubkyCoreKit.list(url: url) }
    }

    func getPublic(url: String) async -> [String] {
        await homeserverLane.run { PubkyCoreKit.get(url: url) }
    }

    func getHomeserver(pubky: String) async -> [String] {
        await homeserverLane.run { PubkyCoreKit.getHomeserver(pubky: pubky) }
    }

    func resolveHttps(publicKey: String) async -> [String] {
        await homeserverLane.run { PubkyCoreKit.resolveHttps(publicKey: publicKey) }
    }
}
