import Foundation
import PubkyCoreKit

/// Production `PubkySDKClient` backed by the vendored pubky-core-ffi bindings.
///
/// Two execution lanes:
/// - the general lane, one serial thread for calls that return promptly;
/// - detached workers, one throwaway thread per `awaitCookieAuthApproval`, because that call can
///   block indefinitely and must never hold up restore, sign-out or late-session revocation.
///
/// Rust panics surface as `fatalError` through the generated `try!` wrappers. That is a crash by
/// design; nothing here attempts to catch it.
final class LivePubkySDKClient: PubkySDKClient {
    private let generalLane = SerialLane(name: "app.pubky.ios.sdk.general")

    init() {}

    func startCookieAuthFlow(capabilities: String) async -> [String] {
        await generalLane.run { PubkyCoreKit.startCookieAuthFlow(capabilitiesStr: capabilities) }
    }

    func awaitCookieAuthApproval() async -> [String] {
        await DetachedBlockingWorker.run(name: "app.pubky.ios.sdk.await") {
            PubkyCoreKit.awaitCookieAuthApproval()
        }
    }

    func revalidateSession(sessionSecret: String) async -> [String] {
        await generalLane.run { PubkyCoreKit.revalidateSession(sessionSecret: sessionSecret) }
    }

    func signOut(sessionSecret: String) async -> [String] {
        await generalLane.run { PubkyCoreKit.signOut(sessionSecret: sessionSecret) }
    }

    func putWithSession(url: String, content: String, sessionSecret: String) async -> [String] {
        await generalLane.run { PubkyCoreKit.putWithSession(url: url, content: content, sessionSecret: sessionSecret) }
    }

    func deleteWithSession(url: String, sessionSecret: String) async -> [String] {
        await generalLane.run { PubkyCoreKit.deleteWithSession(url: url, sessionSecret: sessionSecret) }
    }

    func listPublic(url: String) async -> [String] {
        await generalLane.run { PubkyCoreKit.list(url: url) }
    }

    func getPublic(url: String) async -> [String] {
        await generalLane.run { PubkyCoreKit.get(url: url) }
    }
}
