import Foundation
import Testing
@testable import PubkyApp

private let viewer = SDKFixtures.pubky
private let parentAuthor = NexusFixtures.author
private let parentID = "0035Q4D3H1SF0"

private let viewerDetails = NexusUserDetails(id: viewer, name: "Satoshi", bio: "", image: nil, links: nil, status: nil, indexedAt: 1_757_000_000_000)

/// The parent as the feed loaded it: two replies counted.
private func parentPost(replies: Int = 2) throws -> TimelinePost {
    let object = NexusFixtures.postJSON(id: parentID, author: parentAuthor, content: "Hello from the fixture feed", indexedAt: 1_789_530_927_344, replies: replies)
    return TimelinePost(post: try JSONDecoder().decode(NexusPost.self, from: NexusFixtures.data(object)), author: nil, attachments: [])
}

/// A composer over the fake SDK and Nexus fixtures, the way `MainView` wires one.
@MainActor
private struct Rig {
    let sdk = FakePubkySDKClient()
    let localPosts: LocalPostsModel
    let mentions: MentionSearchModel
    let model: ComposerModel

    init(context: ComposeContext = .post, signedIn: Bool = true, author: NexusUserDetails? = nil, loadAuthor: (@Sendable () async -> NexusUserDetails?)? = nil) {
        let repository = NexusRepository(client: NexusClient(http: FakeHTTPClient(NexusFixtures.responder())), endpoints: NexusEndpoints(configuration: .production), cache: .inMemoryOnly())
        let store = signedIn ? InMemorySessionStore(initial: StoredSession(pubky: viewer, sessionSecret: SDKFixtures.sessionSecret)) : InMemorySessionStore()
        let writes = PostWriteService(service: SocialWriteService(sdk: sdk, store: store, pubky: viewer))
        localPosts = LocalPostsModel(viewer: viewer, repository: repository)
        mentions = MentionSearchModel(repository: repository, viewer: viewer, debounce: .zero)
        model = ComposerModel(context: context, writes: writes, localPosts: localPosts, mentions: mentions, author: author, loadAuthor: loadAuthor)
    }

    /// Types `text` with the caret at its end, like the text view reports it.
    func type(_ text: String) {
        model.text = text
        model.selection = NSRange(location: text.utf16.count, length: 0)
    }

    var putCalls: [(method: String, url: String, content: String)] { sdk.writeCalls.filter { $0.method == "PUT" } }
    var postCalls: [(method: String, url: String, content: String)] { putCalls.filter { $0.url.contains("/posts/") } }
    var tagCalls: [(method: String, url: String, content: String)] { putCalls.filter { $0.url.contains("/tags/") } }
}

/// Polls until `condition` holds; false on timeout.
@MainActor
private func eventually(timeout: Duration = .seconds(5), _ condition: () -> Bool) async -> Bool {
    let deadline = ContinuousClock.now.advanced(by: timeout)
    while ContinuousClock.now < deadline {
        if condition() { return true }
        try? await Task.sleep(for: .milliseconds(5))
    }
    return condition()
}

// MARK: - Limit, counter and Post

@MainActor
struct ComposerLimitTests {
    @Test func postNeedsSomethingToSayWithinTheLimit() {
        let rig = Rig()
        #expect(!rig.model.canPublish, "empty")
        rig.type("   \n  ")
        #expect(!rig.model.canPublish, "whitespace is nothing")
        #expect(rig.model.characterCount == 0)
        rig.type("  hi  ")
        #expect(rig.model.canPublish)
        #expect(rig.model.characterCount == 2, "counted on the trimmed text")
        rig.type(String(repeating: "a", count: ComposeRules.postMaxLength))
        #expect(rig.model.canPublish, "exactly at the limit")
        #expect(rig.model.remaining == 0 && !rig.model.isOverLimit)
        rig.type(String(repeating: "a", count: ComposeRules.postMaxLength + 1))
        #expect(!rig.model.canPublish)
        #expect(rig.model.isOverLimit && rig.model.remaining == -1, "typing past the limit is allowed, Post is not")
    }

    @Test func charactersAreCountedLikeSpecsDoes() {
        let rig = Rig()
        rig.type("👨‍👩‍👧")
        #expect(rig.model.characterCount == 5, "Unicode scalars, not the one grapheme a reader sees")
        rig.type("é" + "e\u{301}")
        #expect(rig.model.characterCount == 3)
        rig.type(String(repeating: "👍", count: ComposeRules.postMaxLength))
        #expect(rig.model.canPublish, "an emoji is one character, two UTF-16 units")
    }

    @Test func theCounterAppearsWhenTwoHundredOrFewerRemain() {
        let rig = Rig()
        #expect(!rig.model.showsCounter)
        rig.type(String(repeating: "a", count: ComposeRules.postMaxLength - ComposerModel.counterThreshold - 1))
        #expect(!rig.model.showsCounter && rig.model.remaining == 201)
        rig.type(String(repeating: "a", count: ComposeRules.postMaxLength - ComposerModel.counterThreshold))
        #expect(rig.model.showsCounter && rig.model.remaining == 200)
        rig.type(String(repeating: "a", count: ComposeRules.postMaxLength + 12))
        #expect(rig.model.showsCounter && rig.model.remaining == -12)
    }

    @Test func voiceOverReadsTheCounterAndPostByState() {
        let rig = Rig()
        rig.type(String(repeating: "a", count: ComposeRules.postMaxLength - 7))
        #expect(rig.model.counterAccessibilityLabel == "7 characters remaining")
        #expect(rig.model.postAccessibilityLabel == "Post")
        rig.type(String(repeating: "a", count: ComposeRules.postMaxLength + 3))
        #expect(rig.model.counterAccessibilityLabel == "3 characters over the limit")
        #expect(rig.model.postAccessibilityLabel == "Post, 3 characters over the limit")
    }

    @Test func somethingToLoseIsTextOrTags() {
        let rig = Rig()
        #expect(!rig.model.hasContent)
        rig.type(" \n ")
        #expect(!rig.model.hasContent, "whitespace is not content")
        rig.type("hi")
        #expect(rig.model.hasContent)
        rig.type("")
        rig.model.tagDraft = "news"
        rig.model.addTag()
        #expect(rig.model.hasContent, "a tag alone is content")
        rig.model.removeTag("news")
        rig.model.tagDraft = "half"
        #expect(rig.model.hasContent, "so is a tag being typed")
    }
}

// MARK: - Tags

@MainActor
struct ComposerTagTests {
    @Test func aTagIsAddedAsSpecsStoresIt() {
        let rig = Rig()
        rig.model.tagDraft = "Bitcoin"
        #expect(rig.model.tagDraft == "bitcoin", "lower-cased as it is typed, like the web input")
        #expect(rig.model.addTag())
        #expect(rig.model.explicitTags == ["bitcoin"])
        #expect(rig.model.tagDraft.isEmpty && rig.model.tagMessage == nil)
    }

    @Test func theDraftKeepsToWhatSpecsAccepts() {
        let rig = Rig()
        rig.model.tagDraft = "Two Words, a:b"
        #expect(rig.model.tagDraft == "twowordsab", "whitespace, commas and colons never get in")
        rig.model.tagDraft = String(repeating: "x", count: 30)
        #expect(rig.model.tagDraft.count == ComposeRules.tagMaxLength)
        rig.model.tagDraft = String(repeating: "👍", count: 30)
        #expect(rig.model.tagDraft.unicodeScalars.count == ComposeRules.tagMaxLength, "counted like specs: scalars")
    }

    @Test func aLabelSpecsReducesToNothingStaysInTheFieldWithAMessage() {
        let rig = Rig()
        // The draft filter lets a byte order mark through; specs strips it, leaving no label at all.
        let empty = "\u{FEFF}"
        #expect((SocialWriteService.sanitizedLabel(empty) ?? "").isEmpty, "the premise: specs has the last word")
        rig.model.tagDraft = empty
        #expect(!rig.model.addTag())
        #expect(rig.model.explicitTags.isEmpty)
        #expect(rig.model.tagDraft == empty, "kept, so it can be fixed")
        #expect(rig.model.tagMessage == "That tag can't be used. Use up to \(ComposeRules.tagMaxLength) characters, no spaces.")
        rig.model.tagDraft = "fine"
        #expect(rig.model.tagMessage == nil, "editing clears the message")
    }

    @Test func aRepeatIsIgnoredCaseInsensitively() {
        let rig = Rig()
        rig.model.tagDraft = "Art"
        rig.model.addTag()
        rig.model.tagDraft = "ART"
        #expect(rig.model.addTag(), "consumed")
        #expect(rig.model.explicitTags == ["art"])
        #expect(rig.model.tagDraft.isEmpty && rig.model.tagMessage == nil)
    }

    @Test func aBlankDraftJustClears() {
        let rig = Rig()
        #expect(rig.model.addTag())
        #expect(rig.model.explicitTags.isEmpty && rig.model.tagMessage == nil)
    }

    @Test func fiveTagsAreTheMostAndTheSixthGetsAMessage() {
        let rig = Rig()
        for label in ["a", "b", "c", "d", "e"] {
            rig.model.tagDraft = label
            #expect(rig.model.addTag())
        }
        rig.model.tagDraft = "f"
        #expect(!rig.model.addTag(), "refused, not thrown")
        #expect(rig.model.explicitTags == ["a", "b", "c", "d", "e"])
        #expect(rig.model.tagDraft == "f")
        #expect(rig.model.tagMessage == "You can add up to \(ComposeRules.maxTags) tags.")

        rig.model.removeTag("c")
        #expect(rig.model.explicitTags == ["a", "b", "d", "e"])
        #expect(rig.model.tagMessage == nil)
        #expect(rig.model.addTag())
        #expect(rig.model.explicitTags == ["a", "b", "d", "e", "f"])
    }

    @Test func hashtagsInTheTextShowAsDerivedTags() {
        let rig = Rig()
        rig.type("Hi #Pubky and #nostr #pubky")
        #expect(rig.model.derivedTags == ["pubky", "nostr"], "canonical, once each, in order")
        rig.type("`#code` and #real")
        #expect(rig.model.derivedTags == ["real"], "a hashtag in code is not a tag, like the renderer")
        rig.type("no tags here")
        #expect(rig.model.derivedTags.isEmpty)
    }

    @Test func derivedTagsSkipExplicitOnesAndStayWithinTheCap() {
        let rig = Rig()
        rig.model.tagDraft = "pubky"
        rig.model.addTag()
        rig.type("#Pubky #a #b #c #d #e")
        #expect(rig.model.derivedTags == ["a", "b", "c", "d"], "explicit first and never repeated: five in all")

        for label in ["x", "y", "z"] {
            rig.model.tagDraft = label
            rig.model.addTag()
        }
        #expect(rig.model.explicitTags.count == 4)
        #expect(rig.model.derivedTags == ["a"], "four explicit leave room for one")

        rig.model.tagDraft = "w"
        rig.model.addTag()
        #expect(rig.model.derivedTags.isEmpty, "five explicit leave none")
        rig.model.removeTag("w")
        #expect(rig.model.derivedTags == ["a"])
    }

    @Test func derivedTagsMatchWhatPublishingWrites() async throws {
        let rig = Rig()
        rig.model.tagDraft = "art"
        rig.model.addTag()
        rig.type("Hello #pubky #nostr #Art")
        let shown = rig.model.explicitTags + rig.model.derivedTags
        await rig.model.publish()
        let published = try #require(rig.model.published)
        #expect(published.post.post.tags.map(\.label) == shown, "what the chips promised is what was tagged")
    }
}

// MARK: - Mentions

@MainActor
struct ComposerMentionTests {
    private let user = NexusUserDetails(id: String(repeating: "a", count: 52), name: "Ann", bio: "", image: nil, links: nil, status: nil, indexedAt: 1)

    @Test func selectingASuggestionWritesTheIDAndMovesTheCaret() {
        let rig = Rig()
        rig.model.text = "Hello @An world"
        rig.model.selection = NSRange(location: 9, length: 0)
        rig.model.selectMention(user)
        #expect(rig.model.text == "Hello pubky\(user.id)  world", "over the mention up to the caret, then the space after it, then the rest")
        #expect(rig.model.selection == NSRange(location: 6 + 5 + 52 + 1, length: 0), "just after the inserted id and its space")
        #expect(rig.model.isFocused)
    }

    @Test func selectingAtTheEndAppendsTheIDAndASpace() {
        let rig = Rig()
        rig.type("cc @An")
        rig.model.selectMention(user)
        #expect(rig.model.text == "cc pubky\(user.id) ")
        #expect(rig.model.selection == NSRange(location: rig.model.text.utf16.count, length: 0))
    }

    @Test func selectingAnIDMentionKeepsThePrefixForm() {
        let rig = Rig()
        rig.type("see pk:aa")
        rig.model.selectMention(user)
        #expect(rig.model.text == "see pubky\(user.id) ", "the id pattern is replaced whole, `pk:` included")
    }

    @Test func textAndCaretChangesFeedTheMentionSearch() async {
        let rig = Rig()
        rig.type("hello @Fix")
        rig.model.syncMentions()
        #expect(rig.mentions.query?.kind == .name("Fix"))
        #expect(await eventually { !rig.mentions.suggestions.isEmpty })
        #expect(rig.mentions.suggestions.first?.name == "Fixture Author")

        rig.model.selection = NSRange(location: 0, length: 0)
        rig.model.syncMentions()
        #expect(rig.mentions.query == nil, "the caret left the mention")
        #expect(rig.mentions.suggestions.isEmpty)
    }

    @Test func aMentionInputIsTheTextAndCaretByteForByte() {
        let rig = Rig()
        rig.model.text = "é"
        rig.model.selection = NSRange(location: 1, length: 0)
        let precomposed = rig.model.mentionInput
        rig.model.text = "e\u{301}"
        #expect(rig.model.mentionInput != precomposed, "canonically equal, but not the same offsets")
        #expect(rig.model.mentionInput == ComposerModel.MentionInput(text: "e\u{301}", caret: 1))
    }

    @Test(arguments: [
        ("", 0, "@", 1),
        ("hello", 5, "hello @", 7),
        ("hello ", 6, "hello @", 7),
        ("hello\n", 6, "hello\n@", 7),
        ("ab", 1, "a @b", 3),
        ("ab", 0, "@ab", 1),
        ("👍", 2, "👍 @", 4),
    ])
    func theAtButtonStartsAMention(text: String, caret: Int, expected: String, expectedCaret: Int) {
        let rig = Rig()
        rig.model.text = text
        rig.model.selection = NSRange(location: caret, length: 0)
        rig.model.insertAt()
        #expect(rig.model.text == expected)
        #expect(rig.model.selection == NSRange(location: expectedCaret, length: 0))
    }

    @Test func theAtButtonReplacesASelection() {
        let rig = Rig()
        rig.model.text = "hello world"
        rig.model.selection = NSRange(location: 6, length: 5)
        rig.model.insertAt()
        #expect(rig.model.text == "hello @")
        #expect(rig.model.selection == NSRange(location: 7, length: 0))
    }
}

// MARK: - Publishing

@MainActor
struct ComposerPublishTests {
    @Test func aPostIsPutThenTaggedThenRecorded() async throws {
        let rig = Rig(author: viewerDetails)
        rig.type("  Hello #pubky  ")
        rig.model.tagDraft = "news"
        rig.model.addTag()
        await rig.model.publish()

        #expect(rig.model.phase == .published)
        let published = try #require(rig.model.published)
        #expect(published.tags.written == ["news", "pubky"] && !published.someTagsFailed)

        let post = try #require(rig.postCalls.first)
        #expect(rig.postCalls.count == 1 && post.method == "PUT")
        let json = try #require(JSONSerialization.jsonObject(with: Data(post.content.utf8)) as? [String: Any])
        #expect(json["content"] as? String == "Hello #pubky" && json["kind"] as? String == "short")
        #expect(rig.putCalls.first?.url == post.url, "tags only after the post")
        #expect(rig.tagCalls.count == 2)

        #expect(published.post.details.content == "Hello #pubky")
        #expect(published.post.author == viewerDetails)
        #expect(rig.localPosts.rootPosts(for: .default, excluding: []).map(\.id) == [published.post.id], "shown at once")
        #expect(rig.model.preparedPostID == nil)
        #expect(!rig.model.canPublish && !rig.model.isEditable, "nothing more to do in this composer")
    }

    @Test func aReplyRecordsWhereItBelongsAndTheParentsCount() async throws {
        let parent = try parentPost(replies: 2)
        let rig = Rig(context: .reply(to: parent))
        #expect(rig.model.isReply && rig.model.parent == parent)
        rig.type("I agree")
        await rig.model.publish()

        let call = try #require(rig.postCalls.first)
        let json = try #require(JSONSerialization.jsonObject(with: Data(call.content.utf8)) as? [String: Any])
        #expect(json["parent"] as? String == "pubky://\(parentAuthor)/pub/pubky.app/posts/\(parentID)")

        let published = try #require(rig.model.published)
        #expect(rig.localPosts.replies(to: parent.id, excluding: []).map(\.id) == [published.post.id])
        #expect(rig.localPosts.rootPosts(for: .default, excluding: []).isEmpty, "a reply is not a feed post")
        #expect(rig.localPosts.displayedReplyCount(for: parent) == 3)
    }

    @Test func aFailureKeepsTheTextAndThePreparedObject() async throws {
        let rig = Rig()
        rig.type("Will fail")
        rig.sdk.setWriteFailure("Request failed: 503")
        await rig.model.publish()

        #expect(rig.model.phase == .failed(.homeserver("Request failed: 503")))
        #expect(rig.model.text == "Will fail")
        #expect(rig.model.canPublish, "Post retries")
        #expect(rig.model.published == nil)
        #expect(rig.localPosts.entries.isEmpty, "nothing is shown until the homeserver accepted it")
        let id = try #require(rig.model.preparedPostID)
        #expect(rig.model.errorMessage == "Couldn't reach your homeserver. Your post is still here, try again.")
        #expect(!(rig.model.errorMessage ?? "").contains("503"), "never the SDK's own message")

        rig.sdk.setWriteFailure(nil)
        await rig.model.publish()
        #expect(rig.model.phase == .published)
        #expect(rig.postCalls.count == 2)
        #expect(rig.postCalls[0].url == rig.postCalls[1].url, "the retry PUTs the same URL")
        #expect(rig.postCalls[0].content == rig.postCalls[1].content, "and the same JSON")
        #expect(rig.postCalls[1].url.hasSuffix("/posts/\(id)"))
        #expect(rig.model.published?.post.details.id == id)
        #expect(rig.model.errorMessage == nil)
    }

    @Test func editingTheTextAfterAFailureMakesANewObject() async throws {
        let rig = Rig()
        rig.type("First try")
        rig.sdk.setWriteFailure("Request failed: 503")
        await rig.model.publish()
        let first = try #require(rig.model.preparedPostID)

        rig.type("Second try")
        #expect(rig.model.preparedPostID == nil, "dropped by the edit")
        #expect(rig.model.phase == .editing && rig.model.errorMessage == nil, "the failure was about the old text")

        rig.sdk.setWriteFailure(nil)
        await rig.model.publish()
        let published = try #require(rig.model.published)
        #expect(published.post.details.id != first, "a new timestamp id: the old attempt is not resent")
        #expect(published.post.details.content == "Second try")
        #expect(rig.postCalls.last?.url.hasSuffix("/posts/\(published.post.details.id)") == true)
    }

    @Test func editingTheTagsAfterAFailureMakesANewObject() async throws {
        let rig = Rig()
        rig.type("Hello")
        rig.sdk.setWriteFailure("Request failed: 503")
        await rig.model.publish()
        #expect(rig.model.preparedPostID != nil)

        rig.model.tagDraft = "later"
        rig.model.addTag()
        #expect(rig.model.preparedPostID == nil)
        rig.sdk.setWriteFailure(nil)
        await rig.model.publish()
        #expect(rig.model.published?.tags.written == ["later"])
    }

    @Test func aDoubleTapWhilePublishingIsIgnored() async {
        let rig = Rig()
        rig.type("Once only")
        async let first: Void = rig.model.publish()
        async let second: Void = rig.model.publish()
        _ = await (first, second)

        #expect(rig.postCalls.count == 1, "one PUT, not two")
        #expect(rig.localPosts.entries.count == 1)
        #expect(rig.model.phase == .published)
    }

    @Test func nothingIsEditableWhilePublishing() async {
        let rig = Rig()
        rig.type("Hello")
        rig.sdk.holdWrites()
        let publishing = Task { await rig.model.publish() }
        #expect(await rig.sdk.waitForHeldWrites(1), "the post PUT is in flight")
        #expect(rig.model.isPublishing, "suspended in the PUT")
        #expect(!rig.model.isEditable && !rig.model.canPublish)
        rig.model.insertAt()
        rig.model.tagDraft = "late"
        #expect(!rig.model.addTag())
        #expect(rig.model.text == "Hello" && rig.model.explicitTags.isEmpty)
        rig.sdk.releaseWrites()
        await publishing.value
        #expect(rig.model.published != nil)
    }

    @Test func publishingDoesNothingWhenPostIsDisabled() async {
        let rig = Rig()
        await rig.model.publish()
        rig.type("   ")
        await rig.model.publish()
        rig.type(String(repeating: "a", count: ComposeRules.postMaxLength + 1))
        await rig.model.publish()
        #expect(rig.sdk.writeCalls.isEmpty)
        #expect(rig.model.phase == .editing)
    }

    @Test func aMissingSessionIsAFailureNotAWrite() async {
        let rig = Rig(signedIn: false)
        rig.type("Hello")
        await rig.model.publish()
        #expect(rig.model.phase == .failed(.notSignedIn))
        #expect(rig.model.errorMessage == "Your session has expired. Sign in again to post.")
        #expect(rig.sdk.writeCalls.isEmpty)
        #expect(rig.model.preparedPostID != nil, "signing in again and tapping Post re-sends the same object")
    }

    @Test func aTagThatFailsDoesNotFailThePost() async throws {
        let rig = Rig()
        rig.type("Hello #pubky #nostr")
        rig.sdk.setWriteFailure("Request failed: 503", forURLsContaining: "/tags/")
        await rig.model.publish()

        #expect(rig.model.phase == .published)
        let published = try #require(rig.model.published)
        #expect(published.someTagsFailed && published.tags.failed == ["pubky", "nostr"] && published.tags.written.isEmpty)
        #expect(published.post.post.tags.isEmpty, "only the tags that landed are shown")
        #expect(rig.localPosts.post(published.post.id) != nil, "the post is out")
    }

    @Test func theAuthorLoadsBestEffortAndPublishingNeverWaitsForIt() async throws {
        let rig = Rig(loadAuthor: { viewerDetails })
        #expect(rig.model.author == nil)
        await rig.model.loadAuthor()
        #expect(rig.model.author == viewerDetails)

        let missing = Rig(loadAuthor: { nil })
        await missing.model.loadAuthor()
        #expect(missing.model.author == nil)
        missing.type("No profile yet")
        await missing.model.publish()
        let published = try #require(missing.model.published)
        #expect(published.post.author == nil, "an unknown author renders as unnamed")
    }

    @Test func theKnownProfileIsNotReplacedByAFailedLoad() async {
        let known = NexusUserDetails(id: viewer, name: "From profile", bio: "", image: nil, links: nil, status: nil, indexedAt: 0)
        let rig = Rig(author: known, loadAuthor: { nil })
        await rig.model.loadAuthor()
        #expect(rig.model.author == known)
    }

    @Test func theSessionProfileBuildsTheDetails() {
        let profile = UserProfile(pubky: viewer, name: "Satoshi", avatarURL: URL(string: "https://cdn.pubky.app/avatar/\(viewer)?v=1757000000000"))
        let details = NexusUserDetails(profile: profile)
        #expect(details.id == viewer && details.name == "Satoshi")
        #expect(details.image != nil && details.indexedAt == 1_757_000_000_000, "the avatar and its version")
        let bare = NexusUserDetails(profile: UserProfile(pubky: viewer, name: nil, avatarURL: nil))
        #expect(bare.name.isEmpty && bare.image == nil)
    }
}

// MARK: - Copy

struct ComposerCopyTests {
    @Test func everyFailureHasStaticCopy() {
        #expect(ComposerModel.message(for: .notSignedIn) == "Your session has expired. Sign in again to post.")
        #expect(ComposerModel.message(for: .invalid("empty content")) == "This post can't be published. Check its length and try again.")
        #expect(ComposerModel.message(for: .homeserver("Request failed: 503")) == "Couldn't reach your homeserver. Your post is still here, try again.")
        #expect(ComposerModel.message(for: .notSignedIn, isReply: true) == "Your session has expired. Sign in again to reply.")
        #expect(ComposerModel.message(for: .invalid("x"), isReply: true) == "This reply can't be published. Check its length and try again.")
        #expect(ComposerModel.message(for: .homeserver("x"), isReply: true) == "Couldn't reach your homeserver. Your reply is still here, try again.")
    }

    @Test func rawSDKTextNeverReachesTheCopy() {
        for error in [SocialWriteError.invalid("secret detail"), .homeserver("Request failed: 500 at https://x")] {
            let message = ComposerModel.message(for: error)
            #expect(!message.contains("secret") && !message.contains("500") && !message.contains("https"))
        }
    }

    @Test func aContextIsIdentifiedByItsTarget() throws {
        let parent = try parentPost(replies: 2)
        let other = try parentPost(replies: 9)
        #expect(ComposeContext.post.id == "post")
        #expect(ComposeContext.reply(to: parent).id == "reply:\(parent.id)")
        #expect(ComposeContext.reply(to: parent) == ComposeContext.reply(to: other), "same target, same presentation")
        #expect(ComposeContext.reply(to: parent) != ComposeContext.post)
        #expect(Set([ComposeContext.post, .reply(to: parent), .reply(to: other)]).count == 2)
    }
}
