import Foundation
import Testing
@testable import PubkyApp

private let viewer = SDKFixtures.pubky
private let ana = NexusFixtures.author
private let ben = "zm5a38z6ijwqhwmhgbnt91a8bb5hg9fir39rqmxmi1jc5uitezxy"

/// Hot tags, the starter-pack ids (ana and ben, neither followed), their `by_ids` and the influencers stream.
private func responder() -> @Sendable (URLRequest) -> FakeHTTPClient.Response {
    { request in
        guard let path = request.url?.path else { return .http(status: 404, body: Data()) }
        func user(_ id: String) -> [String: Any] {
            var object = NexusFixtures.userJSON(id: id, name: "User \(id.prefix(4))")
            object["relationship"] = ["following": false, "followed_by": false] as [String: Any]
            return object
        }
        if path.hasSuffix("/v0/tags/hot") {
            let tags: [[String: Any]] = ["bitcoin", "keys", "pubky"].map { ["label": $0, "taggers_id": [ana], "tagged_count": 5, "taggers_count": 1] }
            return .http(status: 200, body: NexusFixtures.data(tags))
        }
        if path.hasSuffix("/v0/stream/users/ids") {
            return .http(status: 200, body: NexusFixtures.data([ana, ben]))
        }
        if path.hasSuffix("/v0/stream/users/by_ids") || path.hasSuffix("/v0/stream/users") {
            return .http(status: 200, body: NexusFixtures.data([user(ana), user(ben)]))
        }
        return .http(status: 404, body: Data())
    }
}

/// What `onFinish` handed over.
@MainActor
private final class Handovers {
    var list: [SessionCarryOver] = []
}

@MainActor
private struct Rig {
    let http = FakeHTTPClient(responder())
    let sdk: FakePubkySDKClient
    let handovers = Handovers()
    let model: OnboardingModel

    init() {
        let sdk = FakePubkySDKClient()
        // A revisit reads the profile the create wrote.
        sdk.storeWrites(toURLsContaining: "/profile.json")
        let store = InMemorySessionStore(initial: StoredSession(pubky: viewer, sessionSecret: SDKFixtures.wellFormedSessionSecret))
        let repository = NexusRepository(client: NexusClient(http: http), endpoints: NexusEndpoints(configuration: .production), cache: .inMemoryOnly())
        let writes = SocialWriteService(sdk: sdk, store: store, pubky: viewer)
        let directory = FileManager.default.temporaryDirectory.appending(path: "OnboardingModelTests-\(UUID().uuidString)", directoryHint: .isDirectory)
        let media = MediaWriteService(
            writes: writes,
            transport: FakeBlobTransport(),
            preparer: ImagePreparer(outputDirectory: directory.appending(path: "out", directoryHint: .isDirectory)),
            sleep: { _ in }
        )
        let handovers = self.handovers
        self.sdk = sdk
        model = OnboardingModel(
            viewer: viewer,
            nexus: repository,
            writes: writes,
            media: media,
            backgroundActivity: NoopBackgroundActivity(),
            scratch: MediaScratch(directory: directory.appending(path: "scratch", directoryHint: .isDirectory)),
            onFinish: { handovers.list.append($0) }
        )
    }

    var profilePuts: [(method: String, url: String, content: String)] {
        sdk.writeCalls.filter { $0.method == "PUT" && $0.url.hasSuffix("/profile.json") }
    }

    /// The first visit: the form seeds, `name` is typed and Continue saves.
    func createProfile(named name: String = "Satoshi") async {
        await model.profile.load()
        model.profile.name = name
        await model.continueFromProfile()?.value
    }

    /// The suggestions step, loaded (ana and ben).
    func openSuggestions() async {
        await createProfile()
        model.continueFromInterests()
        await model.suggestions.load(interests: model.interests.selected)
    }
}

/// The onboarding's flow (web `/onboarding/profile`, `/tags`, `/follow`): how the steps connect, not what each does.
@MainActor
struct OnboardingModelTests {
    private func ffiError(_ status: String) -> String {
        "Failed to put: Request failed: Server responded with an error: \(status) - x"
    }

    @Test func stepsGoProfileInterestsSuggestions() async throws {
        let rig = Rig()
        #expect(rig.model.step == .profile)
        await rig.createProfile()
        #expect(rig.model.step == .interests, "the create goes on to the tags")
        #expect(rig.model.notice == nil, "quietly: only a later edit says \"Profile updated\"")
        rig.model.continueFromInterests()
        #expect(rig.model.step == .suggestions)
    }

    @Test func theFirstProfileStepHasNoBack() async throws {
        let rig = Rig()
        #expect(!rig.model.hasCreatedProfile, "Back is disabled on the first visit")
        await rig.createProfile()
        #expect(rig.model.hasCreatedProfile, "and enabled on a revisit")
    }

    @Test func backFromInterestsRevisitsTheProfileAsAnEdit() async throws {
        let rig = Rig()
        await rig.createProfile(named: "Satoshi")
        rig.model.backFromInterests()

        #expect(rig.model.step == .profile)
        #expect(rig.model.profile.mode == .edit && rig.model.profile.name == "Satoshi", "the saved profile, not a new random name")
        #expect(rig.model.profile.submitText == .continue)
        rig.model.backFromProfile()
        #expect(rig.model.step == .interests, "the revisit's Back goes to the tags")
    }

    @Test func aRevisitWithoutChangesContinuesWithoutAPUT() async throws {
        let rig = Rig()
        await rig.createProfile()
        rig.model.backFromInterests()
        let save = rig.model.continueFromProfile()

        #expect(save == nil, "nothing to save")
        #expect(rig.model.step == .interests)
        #expect(rig.profilePuts.count == 1, "only the create")
        #expect(rig.model.notice == nil)
    }

    @Test func aRevisitWithChangesSavesThenContinuesWithProfileUpdated() async throws {
        let rig = Rig()
        await rig.createProfile()
        rig.model.backFromInterests()
        rig.model.profile.bio = "Edited"
        await rig.model.continueFromProfile()?.value

        #expect(rig.profilePuts.count == 2)
        #expect(rig.model.step == .interests)
        #expect(rig.model.notice?.message == "Profile updated" && rig.model.notice?.isError == false)
    }

    @Test func anUnchangedContinueAfterARevisitSaveSendsNoPUT() async throws {
        let rig = Rig()
        await rig.createProfile()
        rig.model.backFromInterests()
        rig.model.profile.bio = "Edited"
        await rig.model.continueFromProfile()?.value
        #expect(rig.profilePuts.count == 2)

        rig.model.backFromInterests()
        #expect(rig.model.continueFromProfile() == nil)
        #expect(rig.profilePuts.count == 2, "the form is an edit of the last save: unchanged is unchanged")
        #expect(rig.model.step == .interests)
    }

    @Test func aFailedSaveStaysWithItsMessage() async throws {
        let rig = Rig()
        await rig.model.profile.load()
        rig.sdk.setWriteFailure(ffiError("503 Service Unavailable"))
        await rig.model.continueFromProfile()?.value

        #expect(rig.model.step == .profile && !rig.model.hasCreatedProfile)
        #expect(rig.model.notice?.message == "Could not refresh profile" && rig.model.notice?.isError == true)
        #expect(rig.model.profile.submitText == .tryAgain)

        rig.sdk.setWriteFailure(nil)
        await rig.model.continueFromProfile()?.value
        #expect(rig.model.step == .interests, "Try again! goes through")
    }

    @Test func theSelectionSurvivesBackAndForth() async throws {
        let rig = Rig()
        await rig.createProfile()
        rig.model.interests.toggle("music")
        rig.model.interests.toggle("bitcoin")
        rig.model.continueFromInterests()
        await rig.model.suggestions.load(interests: rig.model.interests.selected)
        rig.model.backFromSuggestions()
        rig.model.backFromInterests()
        rig.model.continueFromProfile()
        #expect(rig.model.step == .interests)
        #expect(rig.model.interests.selected == ["music", "bitcoin"], "in the order picked")
    }

    @Test(.timeLimit(.minutes(1))) func suggestionsAreLockedWhileAFollowIsPending() async throws {
        let rig = Rig()
        await rig.createProfile()
        rig.model.continueFromInterests()
        #expect(rig.model.isSuggestionsLocked, "not loaded yet")
        await rig.model.suggestions.load(interests: [])
        #expect(!rig.model.isSuggestionsLocked)

        rig.sdk.holdWrites()
        let following = Task { await rig.model.follows.toggle(ana, nexus: false) }
        await rig.sdk.waitUntilWritesHeld(1)
        #expect(rig.model.follows.isPending(ana))
        #expect(rig.model.isSuggestionsLocked)
        rig.model.backFromSuggestions()
        #expect(rig.model.step == .suggestions, "Back waits")
        await rig.model.finish()
        #expect(rig.handovers.list.isEmpty && !rig.model.isFinishing, "and so does Finish")

        rig.sdk.releaseWrites()
        await following.value
        #expect(!rig.model.isSuggestionsLocked)
        rig.model.backFromSuggestions()
        #expect(rig.model.step == .interests)
    }

    @Test func followAllSaysHowItWentInANotice() async throws {
        let rig = Rig()
        await rig.openSuggestions()
        await rig.model.followAll()
        #expect(rig.model.notice?.message == "Following 2 people" && rig.model.notice?.isError == false)
        #expect(rig.model.follows.lastError == nil)

        let other = Rig()
        await other.openSuggestions()
        other.sdk.setWriteFailure("Request failed: 503")
        await other.model.followAll()
        #expect(other.model.notice?.message == "Failed to follow suggested people" && other.model.notice?.isError == true)
    }

    @Test func finishCarriesTheLocalProfileAndFollowsOver() async throws {
        let rig = Rig()
        await rig.openSuggestions()
        await rig.model.follows.toggle(ana, nexus: false)
        await rig.model.finish()

        let carry = try #require(rig.handovers.list.first)
        #expect(rig.handovers.list.count == 1 && rig.model.isFinishing)
        #expect(carry.pubky == viewer)
        #expect(carry.localProfile === rig.model.localProfile && carry.localProfile.entry?.name == "Satoshi", "the profile just created")
        #expect(carry.follows === rig.model.follows && carry.follows.isFollowing(ana, nexus: false), "the follows made here")

        await rig.model.finish()
        #expect(rig.handovers.list.count == 1, "Finish hands over once")
    }

    @Test func aFollowThatFailedIsNotAnErrorBannerOnHome() async throws {
        let rig = Rig()
        await rig.openSuggestions()
        rig.sdk.setWriteFailure("Request failed: 503")
        await rig.model.follows.toggle(ana, nexus: false)
        #expect(rig.model.follows.lastError != nil, "the banner of the step")

        await rig.model.finish()
        let carry = try #require(rig.handovers.list.first)
        #expect(carry.follows.lastError == nil, "Home does not open on it")
        #expect(carry.homeFilter == FeedFilter(reach: .all), "and a refused follow is no follow")
    }

    @Test func finishWithNoFollowLandsOnAll() async throws {
        let rig = Rig()
        await rig.openSuggestions()
        await rig.model.finish()
        let carry = try #require(rig.handovers.list.first)
        #expect(carry.homeFilter == FeedFilter(reach: .all), "an empty My network is a dead end")
    }

    @Test func finishWithAFollowKeepsTheDefaultFeed() async throws {
        let rig = Rig()
        await rig.openSuggestions()
        await rig.model.follows.toggle(ana, nexus: false)
        await rig.model.finish()
        let carry = try #require(rig.handovers.list.first)
        #expect(carry.homeFilter == nil, "Home keeps its default, My network")
    }

    @Test func aFollowThatWasUndoneIsNoFollow() async throws {
        let rig = Rig()
        await rig.openSuggestions()
        await rig.model.follows.toggle(ana, nexus: false)
        await rig.model.follows.toggle(ana, nexus: false)
        await rig.model.finish()
        #expect(rig.handovers.list.first?.homeFilter == FeedFilter(reach: .all))
    }

    @Test func finishShowsTheWelcome() async throws {
        let rig = Rig()
        await rig.openSuggestions()
        await rig.model.finish()
        #expect(rig.handovers.list.first?.showsWelcome == true)
    }

    @Test func aNoticeIsDismissedOnlyWhileItIsTheOneShowing() async throws {
        let rig = Rig()
        await rig.model.profile.load()
        rig.sdk.setWriteFailure(ffiError("503 Service Unavailable"))
        await rig.model.continueFromProfile()?.value
        let first = try #require(rig.model.notice)
        await rig.model.continueFromProfile()?.value
        let second = try #require(rig.model.notice)
        #expect(first.id != second.id, "the same message again is a notice of its own")

        rig.model.dismiss(first)
        #expect(rig.model.notice == second, "an older notice's timer does not clear a newer one")
        rig.model.dismiss(second)
        #expect(rig.model.notice == nil)
    }
}
