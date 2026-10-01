import Foundation
import Testing
@testable import PubkyApp

private let viewer = SDKFixtures.pubky

/// The viewer as Nexus has them in the fixtures: one link (`bitcoin.org`), no avatar, status "🌴 Vacationing". `links`
/// replaces the saved links when given.
private func fixtureUser(name: String = "Satoshi", links: [[String: String]]? = nil) throws -> NexusUser {
    var object = NexusFixtures.userJSON(id: viewer, name: name)
    if let links, var details = object["details"] as? [String: Any] {
        details["links"] = links
        object["details"] = details
    }
    return try JSONDecoder().decode(NexusUser.self, from: NexusFixtures.data(object))
}

/// A form over the fixture Nexus, counting its requests.
@MainActor
private struct Rig {
    let http = FakeHTTPClient(NexusFixtures.responder())
    let repository: NexusRepository
    let model: EditProfileModel

    init() {
        repository = NexusRepository(client: NexusClient(http: http), endpoints: NexusEndpoints(configuration: .production), cache: .inMemoryOnly())
        model = EditProfileModel(viewer: viewer, nexus: repository)
    }

    func cache(_ user: NexusUser) async {
        await repository.cache.write(user, key: NexusRepository.Key.userView(viewer, viewer: viewer))
    }

    var userRequests: Int { http.requests.filter { $0.url?.path.contains("/v0/user/") == true }.count }
}

// MARK: - Seed

@MainActor
struct EditProfileModelTests {
    @Test func aCachedProfileSeedsTheFormWithoutAFetch() async throws {
        let rig = Rig()
        await rig.cache(try fixtureUser(name: "Cached Satoshi"))
        await rig.model.load()

        #expect(rig.model.phase == .loaded)
        #expect(rig.model.name == "Cached Satoshi" && rig.model.bio == "")
        #expect(rig.model.links == [ProfileFormRules.Link(label: "BITCOIN.ORG", url: "https://bitcoin.org")], "titles upper-cased")
        #expect(rig.model.seedStatus == "🌴 Vacationing" && rig.model.seedImage == nil, "kept for the write")
        #expect(rig.userRequests == 0, "the web fetches only on a local miss")
        #expect(rig.model.nameError == nil && rig.model.canSubmit, "a seed is not an edit")
    }

    @Test func nothingCachedMeansOneFetch() async throws {
        let rig = Rig()
        await rig.model.load()
        #expect(rig.model.phase == .loaded)
        #expect(rig.model.name == "Satoshi")
        #expect(rig.userRequests == 1)
    }

    @Test func aSecondLoadNeverSeedsOverEdits() async throws {
        let rig = Rig()
        await rig.model.load()
        rig.model.name = "Edited"
        rig.model.setLinkURL("https://example.com", at: 0)
        await rig.model.load()
        #expect(rig.model.name == "Edited")
        #expect(rig.model.links.first?.url == "https://example.com")
        #expect(rig.userRequests == 1, "no second fetch")
    }

    @Test func aFailedFetchWithNothingCachedFailsAndCanBeRetried() async throws {
        let failing = FakeHTTPClient { _ in .failure }
        let model = EditProfileModel(viewer: viewer, nexus: NexusRepository(client: NexusClient(http: failing), endpoints: NexusEndpoints(configuration: .production), cache: .inMemoryOnly()))
        await model.load()
        guard case .failed = model.phase else {
            Issue.record("expected a failure, got \(model.phase)")
            return
        }
        #expect(!model.canSubmit)
        await model.load()
        #expect(failing.requests.count == 1, "load() does not start over after a failure")
        await model.retry()
        #expect(failing.requests.count == 2, "the failure view's retry does")
    }

    // MARK: Validation

    @Test func theNameIsCheckedOnEveryChange() async throws {
        let rig = Rig()
        await rig.model.load()
        rig.model.name = "ab"
        #expect(rig.model.nameError == "Name must be at least 3 characters" && !rig.model.canSubmit)
        rig.model.name = "[DELETED]"
        #expect(rig.model.nameError == "This name is reserved")
        rig.model.name = "Satoshi N"
        #expect(rig.model.nameError == nil && rig.model.canSubmit)
    }

    @Test func theBioIsCheckedWhenNotEmpty() async throws {
        let rig = Rig()
        await rig.model.load()
        rig.model.bio = String(repeating: "b", count: 161)
        #expect(rig.model.bioError == "Bio must be no more than 160 characters" && !rig.model.canSubmit)
        rig.model.bio = ""
        #expect(rig.model.bioError == nil && rig.model.canSubmit)
    }

    @Test func aLinkIsCheckedWithItsRowsLabel() async throws {
        let rig = Rig()
        await rig.model.load()
        #expect(rig.model.addLink(label: "Twitter", url: "https://x.com/someone"))
        rig.model.setLinkURL("@satoshi", at: 1)
        #expect(rig.model.linkErrors.isEmpty, "a handle in the TWITTER row is fine")
        rig.model.setLinkURL("@satoshi", at: 0)
        #expect(rig.model.linkErrors == [0: "Invalid URL"], "not in BITCOIN.ORG")
        #expect(!rig.model.canSubmit)
        rig.model.setLinkURL("", at: 0)
        #expect(rig.model.linkErrors.isEmpty, "an empty row is fine")
    }

    @Test func deletingALinkClearsEveryLinkError() async throws {
        let rig = Rig()
        await rig.model.load()
        rig.model.addLink(label: "Blog", url: "https://blog.example")
        rig.model.setLinkURL("not a url", at: 0)
        rig.model.setLinkURL("also not", at: 1)
        #expect(rig.model.linkErrors.count == 2)
        rig.model.removeLink(at: 1)
        #expect(rig.model.links.count == 1)
        #expect(rig.model.linkErrors.isEmpty, "web handleDeleteLink clears them all")
    }

    @Test func addLinkAppendsTrimmedUntilFive() async throws {
        let rig = Rig()
        await rig.model.load()
        #expect(rig.model.addLink(label: " Twitter ", url: " https://x.com/satoshi "))
        #expect(rig.model.links.last == ProfileFormRules.Link(label: "Twitter", url: "https://x.com/satoshi"))
        #expect(!rig.model.addLink(label: "My Site", url: "https://example.com"), "the dialog's rules")
        #expect(!rig.model.addLink(label: "Site", url: "example.com"))
        for index in 0..<3 { rig.model.addLink(label: "Link\(index)", url: "https://example.com/\(index)") }
        #expect(rig.model.links.count == 5)
        #expect(!rig.model.canAddLink, "the button is gone at 5")
        #expect(!rig.model.addLink(label: "Sixth", url: "https://example.com/6"))
    }

    // MARK: Submit validation

    @Test func theFullValidationReturnsWhatASaveWrites() async throws {
        let rig = Rig()
        await rig.model.load()
        rig.model.name = "  Satoshi  "
        rig.model.bio = " Bitcoin "
        rig.model.addLink(label: "Twitter", url: "https://x.com/old")
        rig.model.setLinkURL("@satoshi", at: 1)
        rig.model.setLinkURL("", at: 0)

        let draft = try #require(rig.model.validatedDraft())
        #expect(draft.name == "Satoshi" && draft.bio == "Bitcoin")
        #expect(draft.links == [ProfileFormRules.Link(label: "Twitter", url: "https://x.com/satoshi")], "the empty row is dropped")
    }

    @Test func theFullValidationPutsALinkErrorUnderItsOwnRow() async throws {
        // A link saved elsewhere that the form's rules refuse: seeded rows are not checked until a submit.
        let rig = Rig()
        await rig.cache(try fixtureUser(links: [["title": "site", "url": "https://a.example"], ["title": "files", "url": "ftp://files.example"]]))
        await rig.model.load()
        rig.model.setLinkURL("", at: 0)
        #expect(rig.model.linkErrors.isEmpty && rig.model.canSubmit)

        #expect(rig.model.validatedDraft() == nil)
        #expect(rig.model.linkErrors == [1: "Invalid URL"], "under the FILES row (the web's validator would count only the non-empty rows and show it under row 0)")
    }

    @Test func theFullValidationChecksTheNameToo() async throws {
        let rig = Rig()
        await rig.cache(try fixtureUser(name: "ab"))
        await rig.model.load()
        #expect(rig.model.nameError == nil, "a seed is not checked")
        #expect(rig.model.validatedDraft() == nil)
        #expect(rig.model.nameError == "Name must be at least 3 characters")
    }

    @Test func theSubmitGate() async throws {
        let rig = Rig()
        #expect(!rig.model.canSubmit, "nothing seeded: no name")
        await rig.model.load()
        #expect(rig.model.canSubmit)
        rig.model.name = "  ab  "
        #expect(!rig.model.canSubmit)
        rig.model.name = "abc"
        #expect(rig.model.canSubmit)
    }
}
