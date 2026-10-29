import Foundation
import Observation

/// Where Pubky Ring opens: its own scheme when it is installed, its App Store page when it is not.
enum PubkyRing {
    static let appURL = URL(string: "pubkyring://")!
    static let appStoreURL = URL(string: "https://apps.apple.com/app/pubky-ring/id6739356756")!
    static let websiteURL = URL(string: "https://pubkyring.app/")!
}

/// A pubky Pubky Ring shares through the keychain, as the sign-in screen lists it. Only public data: the secret stays
/// in the keychain until the sign-in reads it.
struct RingKey: Equatable, Identifiable, Sendable {
    let pubky: String
    /// From Nexus, else the homeserver's `profile.json`. Nil: the row shows the short pubky.
    var name: String?
    /// From Nexus only.
    var avatarURL: URL?

    var id: String { pubky }
}

/// The sign-in screen's list of the pubkys Pubky Ring shares, with their public profiles.
///
/// It lists account names only (`SharedPubkyKeys.listRingPubkys`); it never reads a secret. Each profile is looked up with
/// an unauthenticated GET, Nexus's details first, then the homeserver's `profile.json` for a pubky Nexus does not know.
/// That tells Nexus and the homeserver which pubkys sit on this device, the same trade-off as Bitkit's picker. Nothing is
/// cached for an account: there is none before sign-in.
@MainActor
@Observable
final class RingKeysModel {
    enum Listing: Equatable, Sendable {
        /// Before the first listing.
        case loading
        /// In the keychain's order (sorted by pubky), so rows do not move as profiles arrive.
        case keys([RingKey])
        /// Nothing to list: Ring shares no pubky, or the keychain could not be read (locked, or a build that is not on
        /// Ring's team).
        case empty(ringInstalled: Bool)
    }

    private(set) var listing: Listing = .loading

    private let sharedKeys: any SharedPubkyKeys
    private let profiles: ProfileService
    private let urlOpener: any URLOpener
    private let sdk: any PubkySDKClient
    /// Bumped by every refresh: what an older one finds afterwards is dropped.
    @ObservationIgnored private var generation = 0
    /// The listed pubkys whose lookup answered: a refresh that does not reload profiles skips them. A pubky that leaves
    /// the list leaves this set too, so it is looked up again when it comes back.
    @ObservationIgnored private var lookedUp: Set<String> = []

    /// `sdk` reads the `profile.json` fallback on its homeserver lane.
    init(sharedKeys: any SharedPubkyKeys, profiles: ProfileService, urlOpener: any URLOpener, sdk: any PubkySDKClient) {
        self.sharedKeys = sharedKeys
        self.profiles = profiles
        self.urlOpener = urlOpener
        self.sdk = sdk
    }

    /// Lists Ring's pubkys again and looks up their profiles, while `state` is signed out only: nobody looks at the list
    /// otherwise, and a signed-in device has no reason to tell Nexus about its other pubkys. Rows keep the profile they
    /// show until a lookup answers. Without `reloadingProfiles`, only pubkys whose lookup has not answered yet are looked
    /// up (a return to the app re-lists the keychain but does not refetch every profile).
    func refresh(in state: AppSessionState, reloadingProfiles: Bool = false) async {
        guard case .signedOut = state else { return }
        if reloadingProfiles { lookedUp.removeAll() }
        generation += 1
        let generation = generation

        // A keychain query is synchronous IPC: off the main actor.
        let sharedKeys = sharedKeys
        let found = await Task.detached { sharedKeys.listRingPubkys() }.value
        guard generation == self.generation else { return }

        let pubkys: [String]
        switch found {
        case .pubkys(let list) where !list.isEmpty:
            pubkys = list
        case .pubkys, .locked, .unavailable:
            lookedUp.removeAll()
            listing = .empty(ringInstalled: urlOpener.canOpen(PubkyRing.appURL))
            return
        }
        lookedUp.formIntersection(pubkys)

        let shownKeys: [RingKey] = if case .keys(let keys) = listing { keys } else { [] }
        let shown = Dictionary(uniqueKeysWithValues: shownKeys.map { ($0.pubky, $0) })
        let rows = pubkys.map { shown[$0] ?? RingKey(pubky: $0) }
        if rows != shownKeys { listing = .keys(rows) }

        let profiles = profiles, sdk = sdk
        await withTaskGroup(of: RingKey?.self) { group in
            for pubky in pubkys where !lookedUp.contains(pubky) {
                group.addTask { await Self.lookUp(pubky, profiles: profiles, sdk: sdk) }
            }
            for await key in group {
                guard generation == self.generation else {
                    group.cancelAll()
                    return
                }
                guard let key else { continue }
                lookedUp.insert(key.pubky)
                guard case .keys(var keys) = listing, let index = keys.firstIndex(where: { $0.pubky == key.pubky }),
                      keys[index] != key else { continue }
                keys[index] = key
                listing = .keys(keys)
            }
        }
    }

    /// Opens Pubky Ring when it is installed (a cold start makes it share its pubkys again), else its App Store page.
    func getOrOpenRing() async {
        _ = await urlOpener.open(urlOpener.canOpen(PubkyRing.appURL) ? PubkyRing.appURL : PubkyRing.appStoreURL)
    }

    /// The row for `pubky` with its profile, or nil when no answer came (a network failure): the row keeps what it shows.
    private nonisolated static func lookUp(_ pubky: String, profiles: ProfileService, sdk: any PubkySDKClient) async -> RingKey? {
        switch await profiles.fetchProfile(pubky: pubky) {
        case .found(let profile):
            return RingKey(pubky: pubky, name: profile.name, avatarURL: profile.avatarURL)
        case .failure:
            return nil
        case .notFound:
            // Nexus has not indexed it yet (a new pubky): the name its homeserver publishes.
            switch SDKResponseDecoder.payload(from: await sdk.getPublic(url: SocialWriteService.profileURI(pubky))) {
            case .success(let json):
                let name = (try? JSONDecoder().decode(PublishedName.self, from: Data(json.utf8)))?.name
                    .trimmingCharacters(in: .whitespacesAndNewlines)
                return RingKey(pubky: pubky, name: name?.isEmpty == false ? name : nil)
            case .failure(.sdk(let message)) where FFIHTTPStatus.parse(message) == 404:
                return RingKey(pubky: pubky)
            case .failure:
                return nil
            }
        }
    }

    /// The one field of `profile.json` the list shows.
    private struct PublishedName: Decodable {
        let name: String
    }
}
