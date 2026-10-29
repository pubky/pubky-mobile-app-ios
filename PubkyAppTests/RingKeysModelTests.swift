import Foundation
import os
import Testing
@testable import PubkyApp

private let satoshi = SDKFixtures.pubky
private let hal = NexusFixtures.author
private let fresh = "zm5a38z6ijwqhwmhgbnt91a8bb5hg9fir39rqmxmi1jc5uitezxy"
/// A record's data; the list never reads it.
private let secret = String(repeating: "ab", count: 32)

/// What the fake Nexus knows: a name per pubky; anyone else is a 404. `offline` fails every request. A request answers
/// with what it knows when it is answered, so a held one answers with what was set meanwhile.
private final class FakeNexus: Sendable {
    private let state: OSAllocatedUnfairLock<(names: [String: String], offline: Bool)>

    init(_ names: [String: String]) {
        state = OSAllocatedUnfairLock(initialState: (names, false))
    }

    var names: [String: String] {
        get { state.withLock { $0.names } }
        set { state.withLock { $0.names = newValue } }
    }

    var offline: Bool {
        get { state.withLock { $0.offline } }
        set { state.withLock { $0.offline = newValue } }
    }

    func respond(_ request: URLRequest) -> FakeHTTPClient.Response {
        let (names, offline) = state.withLock { ($0.names, $0.offline) }
        if offline { return .failure }
        let parts = request.url?.pathComponents ?? []
        guard parts.count >= 2, parts.last == "details", let name = names[parts[parts.count - 2]] else {
            return .http(status: 404, body: Data())
        }
        return .http(status: 200, body: FakeHTTPClient.userDetailsJSON(id: parts[parts.count - 2], name: name, indexedAt: 7))
    }
}

@MainActor
private struct Rig {
    let keys: FakeSharedPubkyKeys
    let nexus: FakeNexus
    let http: FakeHTTPClient
    let sdk = FakePubkySDKClient()
    let opener = FakeURLOpener()
    let model: RingKeysModel

    init(pubkys: [String] = [satoshi, hal], nexusNames: [String: String] = [satoshi: "Satoshi"]) {
        keys = FakeSharedPubkyKeys(secrets: Dictionary(uniqueKeysWithValues: pubkys.map { ($0, secret) }))
        let nexus = FakeNexus(nexusNames)
        self.nexus = nexus
        http = FakeHTTPClient { nexus.respond($0) }
        model = RingKeysModel(
            sharedKeys: keys,
            profiles: ProfileService(configuration: .production, http: http),
            urlOpener: opener,
            sdk: sdk
        )
    }

    func refresh() async {
        await model.refresh(in: .signedOut(notice: nil), reloadingProfiles: true)
    }

    func avatar(_ pubky: String) -> URL? {
        URL(string: "https://nexus.pubky.app/static/avatar/\(pubky)?v=7")
    }
}

@MainActor
struct RingKeysModelTests {
    @Test func listsRingsPubkysWithTheirNexusProfilesAndNeverReadsASecret() async {
        let rig = Rig(nexusNames: [satoshi: "Satoshi", hal: "  Hal  "])
        #expect(rig.model.listing == .loading)

        await rig.refresh()

        // The keychain's order (sorted by pubky), names trimmed, Nexus's avatars.
        #expect(rig.model.listing == .keys([
            RingKey(pubky: hal, name: "Hal", avatarURL: rig.avatar(hal)),
            RingKey(pubky: satoshi, name: "Satoshi", avatarURL: rig.avatar(satoshi)),
        ].sorted { $0.pubky < $1.pubky }))
        #expect(rig.keys.secretReads.isEmpty)
        #expect(rig.sdk.publicReadCalls.isEmpty)
    }

    @Test func aPubkyNexusDoesNotKnowTakesTheNameItsHomeserverPublishes() async {
        let rig = Rig(pubkys: [hal])
        rig.sdk.setPublicFile(#"{"name":" Hal Finney ","bio":"ignored"}"#, at: SocialWriteService.profileURI(hal))

        await rig.refresh()

        #expect(rig.model.listing == .keys([RingKey(pubky: hal, name: "Hal Finney")]))
        #expect(rig.sdk.publicReadCalls == [SocialWriteService.profileURI(hal)])
    }

    @Test func aPubkyWithNoProfileAnywhereIsItsBareKey() async {
        let rig = Rig(pubkys: [fresh, hal])
        // An empty name counts as none.
        rig.sdk.setPublicFile(#"{"name":"   "}"#, at: SocialWriteService.profileURI(hal))

        await rig.refresh()

        #expect(rig.model.listing == .keys([RingKey(pubky: fresh), RingKey(pubky: hal)].sorted { $0.pubky < $1.pubky }))
    }

    @Test func noRingPubkysIsEmptyWithWhetherRingIsInstalled() async {
        let rig = Rig(pubkys: [])
        await rig.refresh()
        #expect(rig.model.listing == .empty(ringInstalled: true))

        rig.opener.canOpenResult = false
        await rig.refresh()
        #expect(rig.model.listing == .empty(ringInstalled: false))
        #expect(rig.http.requests.isEmpty)
    }

    @Test(arguments: [FakeSharedPubkyKeys.Outage.locked, .unavailable(status: -34018)])
    func anUnreadableKeychainIsUnavailable(outage: FakeSharedPubkyKeys.Outage) async {
        let rig = Rig()
        rig.keys.outage = outage
        rig.opener.canOpenResult = false

        await rig.refresh()

        #expect(rig.model.listing == .empty(ringInstalled: false))
        #expect(rig.http.requests.isEmpty)
    }

    @Test func aRefreshThatDoesNotReloadLooksUpOnlyNewAndUnansweredPubkys() async {
        let rig = Rig(pubkys: [satoshi])
        rig.nexus.offline = true
        await rig.refresh()
        #expect(rig.http.requests.count == 1)

        // The failed lookup is tried again; once it answers, a return to the app asks nothing.
        rig.nexus.offline = false
        await rig.model.refresh(in: .signedOut(notice: nil))
        #expect(rig.http.requests.count == 2)
        await rig.model.refresh(in: .signedOut(notice: nil))
        #expect(rig.http.requests.count == 2)
        #expect(rig.model.listing == .keys([RingKey(pubky: satoshi, name: "Satoshi", avatarURL: rig.avatar(satoshi))]))

        // A pubky Ring adds meanwhile is looked up; reloading looks every one up again.
        rig.keys.secrets[hal] = secret
        await rig.model.refresh(in: .signedOut(notice: nil))
        #expect(rig.http.requests.count == 3)
        await rig.refresh()
        #expect(rig.http.requests.count == 5)
    }

    @Test func aPubkyThatLeavesTheListIsLookedUpAgainWhenItReturns() async {
        let rig = Rig(pubkys: [satoshi])
        await rig.refresh()
        let found = RingKeysModel.Listing.keys([RingKey(pubky: satoshi, name: "Satoshi", avatarURL: rig.avatar(satoshi))])
        #expect(rig.model.listing == found)
        #expect(rig.http.requests.count == 1)

        // The keychain locks: the rows go, and a return to the app once it unlocks looks the pubky up again.
        rig.keys.outage = .locked
        await rig.model.refresh(in: .signedOut(notice: nil))
        #expect(rig.model.listing == .empty(ringInstalled: true))

        rig.keys.outage = nil
        await rig.model.refresh(in: .signedOut(notice: nil))
        #expect(rig.model.listing == found)
        #expect(rig.http.requests.count == 2)
    }

    @Test func aFailedLookupKeepsTheProfileTheRowShows() async {
        let rig = Rig(pubkys: [satoshi])
        await rig.refresh()
        let found = RingKeysModel.Listing.keys([RingKey(pubky: satoshi, name: "Satoshi", avatarURL: rig.avatar(satoshi))])
        #expect(rig.model.listing == found)

        rig.nexus.offline = true
        await rig.refresh()
        #expect(rig.model.listing == found)

        // Nexus does not know it any more and its homeserver cannot be reached: no answer either.
        rig.nexus.offline = false
        rig.nexus.names = [:]
        rig.sdk.setReadFailure("Request failed: error sending request")
        await rig.refresh()
        #expect(rig.model.listing == found)
    }

    @Test func rowsKeepTheirProfileWhileARefreshRuns() async {
        let rig = Rig(pubkys: [satoshi])
        await rig.refresh()
        let found = RingKeysModel.Listing.keys([RingKey(pubky: satoshi, name: "Satoshi", avatarURL: rig.avatar(satoshi))])

        rig.http.hold { _ in true }
        let refresh = Task { await rig.refresh() }
        await rig.http.waitUntilHeld(1)
        #expect(rig.model.listing == found)

        rig.http.releaseHeld()
        await refresh.value
        #expect(rig.model.listing == found)
    }

    @Test func anOlderRefreshsAnswersAreDropped() async {
        let rig = Rig(pubkys: [satoshi])
        // Only the first refresh's lookup waits.
        let isFirst = OSAllocatedUnfairLock(initialState: true)
        rig.http.hold { _ in isFirst.withLock { first in defer { first = false }; return first } }
        let first = Task { await rig.refresh() }
        await rig.http.waitUntilHeld(1)

        await rig.refresh()
        let second = RingKeysModel.Listing.keys([RingKey(pubky: satoshi, name: "Satoshi", avatarURL: rig.avatar(satoshi))])
        #expect(rig.model.listing == second)

        // The first lookup now answers with another name, which only a stale refresh would show.
        rig.nexus.names = [satoshi: "Stale"]
        rig.http.releaseHeld()
        await first.value
        #expect(rig.model.listing == second)
    }

    @Test func getOrOpenRingOpensRingWhenInstalledElseItsAppStorePage() async {
        let rig = Rig()
        await rig.model.getOrOpenRing()
        rig.opener.canOpenResult = false
        await rig.model.getOrOpenRing()

        #expect(rig.opener.openedURLs == [URL(string: "pubkyring://")!, URL(string: "https://apps.apple.com/app/pubky-ring/id6739356756")!])
    }

    @Test(arguments: [
        AppSessionState.launching,
        .restoring,
        .starting,
        .signingInWithRing(pubky: satoshi),
        .finishingPrevious,
        .onboarding(pubky: satoshi),
        .authenticated(pubky: satoshi, profile: .loading),
    ])
    func nothingIsListedOrLookedUpUnlessSignedOut(state: AppSessionState) async {
        let rig = Rig()

        await rig.model.refresh(in: state)

        #expect(rig.model.listing == .loading)
        #expect(rig.http.requests.isEmpty)
        #expect(rig.sdk.publicReadCalls.isEmpty)
    }
}
