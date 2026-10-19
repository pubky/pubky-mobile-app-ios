import Foundation
import Testing
@testable import PubkyApp

private let viewer = SDKFixtures.pubky
private let otherViewer = "zm5a38z6ijwqhwmhgbnt91a8bb5hg9fir39rqmxmi1jc5uitezxy"

private func post(_ id: String = "0035Q4D3H1SF0", content: String = "Hello from the fixture feed") -> TimelinePost {
    let object = NexusFixtures.postJSON(id: id, author: NexusFixtures.author, content: content, indexedAt: 1_789_530_927_344, replies: 2, tags: [("pubky", 3)])
    return TimelinePost(post: try! JSONDecoder().decode(NexusPost.self, from: NexusFixtures.data(object)), author: nil, attachments: [])
}

private func draft(_ context: ComposeContext = .post, text: String = "Half a thought", isArticle: Bool = false, title: String = "", tags: [String] = [], tagDraft: String = "") -> ComposerDraft {
    ComposerDraft(context: context, text: text, isArticle: isArticle, articleTitle: title, tags: tags, tagDraft: tagDraft)!
}

/// A `UserDefaults` suite of its own, removed when the test ends.
private struct Suite {
    let name = "ComposerDraftStoreTests.\(UUID().uuidString)"
    var store: UserDefaultsComposerDraftStore { UserDefaultsComposerDraftStore(suiteName: name) }
    var defaults: UserDefaults? { UserDefaults(suiteName: name) }
    func remove() { defaults?.removePersistentDomain(forName: name) }
}

struct ComposerDraftStoreTests {
    @Test func aDraftRoundTripsWithItsReplyParent() throws {
        let suite = Suite()
        defer { suite.remove() }
        let parent = post()
        let saved = draft(.reply(to: parent), text: "I agree", tags: ["art"], tagDraft: "mus")
        suite.store.write(saved, pubky: viewer)

        let read = try #require(suite.store.read(pubky: viewer))
        #expect(read == saved)
        #expect(read.context == .reply(to: parent))
        #expect(read.context.parent == parent, "the whole parent travels with the draft, so it reopens without a request")
        #expect(read.text == "I agree" && read.tags == ["art"] && read.tagDraft == "mus")

        let original = post("0035Q2WK2N3QG", content: "The original")
        suite.store.write(draft(.repost(of: original), text: "my quote"), pubky: viewer)
        #expect(suite.store.read(pubky: viewer)?.context.original == original)

        suite.store.write(draft(text: "Body", isArticle: true, title: "Title"), pubky: viewer)
        let article = try #require(suite.store.read(pubky: viewer))
        #expect(article.isArticle && article.articleTitle == "Title" && article.context == .post)
    }

    @Test func eachAccountHasItsOwnDraft() {
        let suite = Suite()
        defer { suite.remove() }
        suite.store.write(draft(text: "mine"), pubky: viewer)
        suite.store.write(draft(text: "theirs"), pubky: otherViewer)
        #expect(suite.store.read(pubky: viewer)?.text == "mine")
        #expect(suite.store.read(pubky: otherViewer)?.text == "theirs")

        suite.store.remove(pubky: viewer)
        #expect(suite.store.read(pubky: viewer) == nil)
        #expect(suite.store.read(pubky: otherViewer)?.text == "theirs", "removing one account's draft leaves the other's")
        #expect(suite.store.read(pubky: "nobody") == nil)
    }

    @Test func theSweepRemovesTheDraftOfEveryAccount() throws {
        let suite = Suite()
        defer { suite.remove() }
        suite.store.write(draft(text: "mine"), pubky: viewer)
        suite.store.write(draft(text: "theirs"), pubky: otherViewer)
        let defaults = try #require(suite.defaults)
        defaults.set("kept", forKey: "somethingElse")

        AccountDefaults.removeAll(from: defaults)
        #expect(suite.store.read(pubky: viewer) == nil)
        #expect(suite.store.read(pubky: otherViewer) == nil)
        #expect(defaults.string(forKey: "somethingElse") == "kept")
    }

    @MainActor
    @Test func anEditMakesNoDraft() throws {
        let edited = try ComposerTestRig.ownPost()
        #expect(ComposerDraft(context: .edit(edited), text: "New text", isArticle: false, articleTitle: "", tags: [], tagDraft: "") == nil)
    }

    @Test func aDraftHasContentWhenSomethingIsWorthKeeping() {
        #expect(draft(text: "text").hasContent)
        #expect(draft(text: "", isArticle: true, title: "A title").hasContent)
        #expect(draft(text: "", tags: ["art"]).hasContent)
        #expect(draft(text: "", tagDraft: "mus").hasContent, "a half-typed tag")
        #expect(!draft(text: "   \n", title: " ", tags: [], tagDraft: " ").hasContent)
        #expect(!draft(text: "").hasContent)
    }

    @MainActor
    @Test func signOutRemovesTheSavedDraft() async {
        let suite = Suite()
        defer { suite.remove() }
        suite.store.write(draft(text: "mine"), pubky: viewer)
        suite.store.write(draft(text: "theirs"), pubky: otherViewer)
        let defaults = suite.defaults
        defaults?.set("kept", forKey: "somethingElse")
        let store = InMemorySessionStore(initial: StoredSession(pubky: viewer, sessionSecret: SDKFixtures.sessionSecret))
        let h = AppSessionModelTests.Harness(store: store, accountDefaults: defaults)
        await h.model.start()
        #expect(suite.store.read(pubky: viewer) != nil, "signing in keeps it")

        await h.model.signOut()
        #expect(suite.store.read(pubky: viewer) == nil)
        #expect(suite.store.read(pubky: otherViewer) == nil, "every account's, as with the other defaults")
        #expect(defaults?.string(forKey: "somethingElse") == "kept")
    }
}
