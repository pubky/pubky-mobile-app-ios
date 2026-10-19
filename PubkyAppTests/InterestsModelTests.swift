import Foundation
import Testing
@testable import PubkyApp

/// The onboarding's tags-of-interest step (web `useInterestTags` and `TagsOfInterestForm`).
@MainActor
struct InterestsModelTests {
    /// A Nexus whose popular tags are `labels`.
    private func rig(labels: [String] = ["bitcoin", "keys", "pubky"]) -> (model: InterestsModel, http: FakeHTTPClient) {
        let http = FakeHTTPClient { request in
            guard request.url?.path.hasSuffix("/v0/tags/hot") == true else { return .http(status: 404, body: Data()) }
            let tags: [[String: Any]] = labels.map { ["label": $0, "taggers_id": [NexusFixtures.author], "tagged_count": 5, "taggers_count": 1] }
            return .http(status: 200, body: NexusFixtures.data(tags))
        }
        return (InterestsModel(nexus: repository(http)), http)
    }

    private func repository(_ http: FakeHTTPClient) -> NexusRepository {
        NexusRepository(client: NexusClient(http: http), endpoints: NexusEndpoints(configuration: .production), cache: .inMemoryOnly())
    }

    // MARK: Popular interests

    @Test func popularInterestsAreThe21HotOfThisMonthWithoutReservedLabels() async throws {
        let (model, http) = rig(labels: ["bitcoin", "Violence", "pubky", "bitcoin", "il_adult_nu_sex_act", "music", "hatespeech"])
        #expect(model.isLoadingPopular && model.popular.isEmpty)
        await model.loadPopular()

        #expect(model.popular == ["bitcoin", "pubky", "music"], "Nexus's order, reserved labels dropped (case-insensitively), repeats once")
        #expect(!model.isLoadingPopular)
        #expect(http.requests.count == 1)
        let url = try #require(http.requests.first?.url)
        #expect(url.path.hasSuffix("/v0/tags/hot"))
        let query = try #require(URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems)
        #expect(query.contains(URLQueryItem(name: "limit", value: "21")))
        #expect(query.contains(URLQueryItem(name: "timeframe", value: "this_month")))
        #expect(!query.contains { $0.name == "reach" }, "no reach: everyone's tags")
    }

    @Test func popularInterestsLoadOnce() async throws {
        let (model, http) = rig()
        await model.loadPopular()
        await model.loadPopular()
        #expect(http.requests.count == 1, "a screen that appears again does not fetch again")
        #expect(model.popular == ["bitcoin", "keys", "pubky"])
    }

    @Test func aFailedLoadLeavesNoPopularInterests() async throws {
        let http = FakeHTTPClient { _ in .failure }
        let model = InterestsModel(nexus: repository(http))
        model.draft = "music"
        model.addDraft()
        await model.loadPopular()

        #expect(model.popular.isEmpty && !model.isLoadingPopular, "the empty copy, not a spinner")
        #expect(model.selected == ["music"], "the viewer can still add their own")
        #expect(model.customTags == ["music"])
    }

    @Test func aFailedLoadIsTriedAgainWhenTheStepIsShownAgain() async throws {
        let failing = FakeHTTPClient { _ in .failure }
        let model = InterestsModel(nexus: repository(failing))
        await model.loadPopular()
        #expect(failing.requests.count == 1 && model.popular.isEmpty)
        await model.loadPopular()
        #expect(failing.requests.count == 2, "the web's hook fetches on every mount")
        #expect(!model.isLoadingPopular)
    }

    // MARK: Selection

    @Test func theSelectionIsCanonicalInOrderAndStopsAtFive() async throws {
        let (model, _) = rig()
        await model.loadPopular()
        model.toggle(" Zebra ")
        model.toggle("apple")
        model.draft = "  MUSIC "
        #expect(model.addDraft())
        #expect(model.draft.isEmpty)
        model.toggle("pubky")
        #expect(!model.isAtLimit)
        model.toggle("bitcoin")

        #expect(model.selected == ["zebra", "apple", "music", "pubky", "bitcoin"], "canonical, in the order picked (not sorted)")
        #expect(model.isAtLimit)
        model.toggle("keys")
        model.draft = "sixth"
        #expect(!model.addDraft(), "no room")
        #expect(model.selected.count == 5 && !model.isSelected("keys") && !model.isSelected("sixth"))
        #expect(model.draft.isEmpty, "the field clears at the limit, as the web's does")
    }

    @Test func aChipThatFillsTheSelectionEmptiesTheField() async throws {
        let (model, _) = rig()
        await model.loadPopular()
        for label in ["zebra", "apple", "music"] { model.toggle(label) }
        model.draft = "mus"
        model.toggle("pubky")
        #expect(model.draft == "mus", "below the limit a chip leaves the field alone")

        model.toggle("bitcoin")
        #expect(model.isAtLimit)
        #expect(model.draft == "", "web clearOnLimitReached: the field shows \"5 tags max\", not the text typed so far")
    }

    @Test func aRepeatOnlyClearsTheField() async throws {
        let (model, _) = rig()
        model.toggle("bitcoin")
        model.draft = " BITCOIN "
        #expect(!model.addDraft(), "nothing was added")
        #expect(model.draft.isEmpty)
        #expect(model.selected == ["bitcoin"])
    }

    @Test(arguments: ["Violence", "il_adult_nu_sex_act", "TERRORISM"])
    func aReservedLabelIsDroppedAndTheFieldCleared(raw: String) async throws {
        let (model, _) = rig()
        model.draft = raw
        #expect(!model.addDraft())
        #expect(model.draft.isEmpty, "the web empties the field whatever became of the tag")
        #expect(model.selected.isEmpty)
    }

    @Test func textIsCleanedAsItIsTyped() async throws {
        let (model, _) = rig()
        model.draft = "Machine Learning"
        #expect(model.draft == "machinelearning", "lower case, no spaces")
        model.draft = "a:b,c d\te"
        #expect(model.draft == "abcde", "no colons, commas or whitespace")
        model.draft = String(repeating: "x", count: 25)
        #expect(model.draft == String(repeating: "x", count: 20), "at most a tag's length")

        model.draft = "Machine Learning"
        #expect(model.addDraft())
        #expect(model.selected == ["machinelearning"] && model.draft.isEmpty)
    }

    @Test func anEmptyFieldAddsNothing() async throws {
        let (model, _) = rig()
        #expect(!model.addDraft())
        model.draft = " ,: "
        #expect(model.draft.isEmpty, "all of it was cleaned away")
        #expect(!model.addDraft() && model.selected.isEmpty)
    }

    @Test(arguments: ["Violence", "il_adult_nu_sex_act", "abcdefghijklmnopqrstu", "a:b", "a,b", "two words", "", "   "])
    func aChipCannotSelectAReservedOrInvalidLabel(raw: String) async throws {
        let (model, _) = rig()
        #expect(InterestsModel.interest(raw) == nil)
        model.toggle(raw)
        #expect(model.selected.isEmpty)
    }

    @Test func aLabelOfTwentyCharactersIsFine() {
        #expect(InterestsModel.interest(String(repeating: "x", count: 20)) == String(repeating: "x", count: 20))
        #expect(InterestsModel.interest(String(repeating: "x", count: 21)) == nil)
        #expect(InterestsModel.interest("  BitCoin ") == "bitcoin")
    }

    @Test func toggleSelectsAndDeselects() async throws {
        let (model, _) = rig()
        model.toggle("bitcoin")
        #expect(model.isSelected("bitcoin") && model.isSelected(" Bitcoin "))
        model.toggle("BITCOIN")
        #expect(!model.isSelected("bitcoin") && model.selected.isEmpty)

        // At the limit a selected chip can still be deselected; the others do nothing.
        for label in ["a", "b", "c", "d", "e"] { model.toggle(label) }
        model.toggle("f")
        #expect(model.selected == ["a", "b", "c", "d", "e"])
        model.toggle("c")
        #expect(model.selected == ["a", "b", "d", "e"] && !model.isAtLimit)
        model.remove("A")
        #expect(model.selected == ["b", "d", "e"])
    }

    // MARK: Derived lists

    @Test func customTagsAreTheSelectedOnesThatAreNotPopular() async throws {
        let (model, _) = rig()
        await model.loadPopular()
        model.toggle("bitcoin")
        model.toggle("music")
        model.toggle("pubky")
        model.toggle("art")

        #expect(model.customTags == ["music", "art"], "in the order picked, without the popular ones")
    }

    @Test func customTagsWaitForThePopularOnes() async throws {
        let (model, _) = rig()
        model.toggle("bitcoin")
        model.toggle("music")
        #expect(model.customTags.isEmpty, "while loading, a popular tag would show as a custom one too")

        await model.loadPopular()
        #expect(model.customTags == ["music"])
    }

    @Test func selectedPopularCountCountsOnlyPopularOnes() async throws {
        let (model, _) = rig()
        await model.loadPopular()
        #expect(model.selectedPopularCount == 0)
        model.toggle("bitcoin")
        model.toggle("music")
        #expect(model.selectedPopularCount == 1, "music is the viewer's own")
        model.toggle("keys")
        #expect(model.selectedPopularCount == 2)
    }
}
