import Foundation
import PubkyCoreKit

/// Production `PubkySDKClient` backed by the vendored pubky-core-ffi bindings.
///
/// One serial thread, the homeserver lane, for the public reads (list, get) and the PKARR resolution calls (homeserver of
/// a user, HTTPS records of a key). Each of those is PKARR resolution plus a homeserver round trip with no app-side
/// timeout, and a screen can queue a dozen of them (custom feeds, settings sync). Sign-in, restore, sign-out and every
/// owned request go through the crate's own runtime instead (`LiveGrantAuthClient`), so none of them queues here.
///
/// Rust panics surface as `fatalError` through the generated `try!` wrappers. That is a crash by
/// design; nothing here attempts to catch it.
final class LivePubkySDKClient: PubkySDKClient {
    private let homeserverLane: SerialLane

    /// The lane is injectable so a test can park it.
    init(homeserverLane: SerialLane = SerialLane(name: "app.pubky.mobile.sdk.homeserver")) {
        self.homeserverLane = homeserverLane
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
