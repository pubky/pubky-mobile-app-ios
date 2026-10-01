import CoreGraphics
import Foundation
import ImageIO
import os
import Testing
import UniformTypeIdentifiers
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

/// Files standing in for picked photos: JPEGs written to a test directory, or one over the raw-size limit.
private struct PickedFiles {
    let directory = FileManager.default.temporaryDirectory.appending(path: "ComposerModelTests-\(UUID().uuidString)", directoryHint: .isDirectory)

    /// A small real JPEG, so a publish can prepare it.
    func jpeg() throws -> URL {
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        let context = CGContext(data: nil, width: 32, height: 24, bitsPerComponent: 8, bytesPerRow: 0, space: CGColorSpace(name: CGColorSpace.sRGB)!, bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue)!
        context.setFillColor(red: 0.2, green: 0.6, blue: 0.9, alpha: 1)
        context.fill(CGRect(x: 0, y: 0, width: 32, height: 24))
        let data = NSMutableData()
        let destination = CGImageDestinationCreateWithData(data as CFMutableData, UTType.jpeg.identifier as CFString, 1, nil)!
        CGImageDestinationAddImage(destination, context.makeImage()!, nil)
        _ = CGImageDestinationFinalize(destination)
        let url = directory.appending(path: "picked-\(UUID().uuidString).jpeg")
        try (data as Data).write(to: url)
        return url
    }

    /// A file one byte over `ImagePreparer.maxRawBytes` (sparse: nothing is written).
    func oversized() throws -> URL {
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        let url = directory.appending(path: "picked-\(UUID().uuidString).jpeg")
        FileManager.default.createFile(atPath: url.path(percentEncoded: false), contents: nil)
        let handle = try FileHandle(forWritingTo: url)
        try handle.truncate(atOffset: UInt64(ImagePreparer.maxRawBytes + 1))
        try handle.close()
        return url
    }

    static func exists(_ url: URL) -> Bool {
        FileManager.default.fileExists(atPath: url.path(percentEncoded: false))
    }
}

/// A picked item whose file arrives when the test says so (`PhotosPicker` loads asynchronously, from iCloud too).
private final class PendingLoad: Sendable {
    private enum State {
        case waiting(CheckedContinuation<URL?, Never>?)
        case finished(URL?)
    }

    private let state = OSAllocatedUnfairLock<State>(uncheckedState: .waiting(nil))

    var load: ComposerModel.AttachmentLoad {
        { await self.value() }
    }

    private func value() async -> URL? {
        await withCheckedContinuation { (continuation: CheckedContinuation<URL?, Never>) in
            let finished = state.withLockUnchecked { state -> URL?? in
                if case .finished(let url) = state { return .some(url) }
                state = .waiting(continuation)
                return nil
            }
            if let finished { continuation.resume(returning: finished) }
        }
    }

    /// Delivers the file, or a failed load (nil).
    func finish(_ url: URL?) {
        let waiting = state.withLockUnchecked { state -> CheckedContinuation<URL?, Never>? in
            defer { state = .finished(url) }
            if case .waiting(let continuation) = state { return continuation }
            return nil
        }
        waiting?.resume(returning: url)
    }
}

/// A load that hands over `url` at once.
private func loaded(_ url: URL?) -> ComposerModel.AttachmentLoad {
    { url }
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

        #expect(rig.model.phase == .failed(.write(.homeserver("Request failed: 503"))))
        #expect(rig.model.text == "Will fail")
        #expect(rig.model.canPublish, "Post retries")
        #expect(rig.model.published == nil)
        #expect(rig.localPosts.entries.isEmpty, "nothing is shown until the homeserver accepted it")
        let id = try #require(rig.model.preparedPostID)
        #expect(rig.model.errorMessage == "Could not create post. Try again.")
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
        #expect(rig.model.phase == .failed(.write(.notSignedIn)))
        #expect(rig.model.errorMessage == "Session expired. Please sign in.")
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

// MARK: - Photos

@MainActor
struct ComposerAttachmentTests {
    @Test func aPickedPhotoIsALoadingSlotUntilItsFileArrives() async throws {
        let rig = Rig()
        let files = PickedFiles()
        let pending = PendingLoad()
        rig.model.addAttachments([pending.load])

        #expect(rig.model.attachments.count == 1 && rig.model.isLoadingAttachments)
        #expect(rig.model.hasContent, "a photo is something to lose")
        #expect(!rig.model.canPublish, "Post waits for the photo")

        let url = try files.jpeg()
        pending.finish(url)
        #expect(await eventually { !rig.model.isLoadingAttachments })
        #expect(rig.model.attachments.first?.file == .original(url))
        #expect(rig.model.canPublish, "a photo alone is a post")
        #expect(rig.model.attachmentMessage == nil)
    }

    @Test func noPublishWhileAPhotoIsLoading() async throws {
        let rig = Rig()
        rig.type("With a photo")
        let pending = PendingLoad()
        rig.model.addAttachments([pending.load])
        #expect(!rig.model.canPublish)

        await rig.model.publish()
        #expect(rig.sdk.writeCalls.isEmpty, "nothing is sent")
        #expect(rig.model.phase == .editing)
        pending.finish(nil)
    }

    @Test func aPickBeyondTheLimitAddsWhatFitsAndSaysSo() async throws {
        let rig = Rig()
        let files = PickedFiles()
        let urls = try (0..<12).map { _ in try files.jpeg() }
        rig.model.addAttachments(urls.map { loaded($0) })
        #expect(rig.model.attachments.count == ComposeRules.maxAttachments)
        #expect(rig.model.attachmentMessage == "Maximum 10 files allowed. Some files were not added.")
        #expect(rig.model.remainingAttachmentSlots == 0 && !rig.model.canAddAttachments, "the photo button is disabled at 10")
        #expect(await eventually { !rig.model.isLoadingAttachments })

        rig.model.addAttachments([loaded(try files.jpeg())])
        #expect(rig.model.attachments.count == 10)
        #expect(rig.model.attachmentMessage == "Maximum 10 files allowed", "a pick when full is refused whole, as on the web")
    }

    @Test func rejectionsAreTalliedOneLinePerReason() async throws {
        let rig = Rig()
        let files = PickedFiles()
        let tooBig = try [files.oversized(), files.oversized()]
        rig.model.addAttachments([loaded(tooBig[0]), loaded(nil), loaded(try files.jpeg()), loaded(tooBig[1])])
        #expect(await eventually { !rig.model.isLoadingAttachments })

        #expect(rig.model.attachments.count == 1, "only the good one is added")
        let lines = try #require(rig.model.attachmentMessage).split(separator: "\n").map(String.init)
        #expect(Set(lines) == ["2 images exceed the 20MB limit.", "An image could not be loaded."], "\(lines)")
        #expect(!tooBig.contains(where: PickedFiles.exists), "refused files are deleted")
        #expect(rig.model.inlineMessage == rig.model.attachmentMessage, "on the inline line")
        #expect(rig.model.errorMessage == nil && rig.model.phase == .editing, "not a publish failure")
    }

    @Test func oneRefusalIsSingular() async throws {
        let rig = Rig()
        rig.model.addAttachments([loaded(try PickedFiles().oversized())])
        #expect(await eventually { rig.model.attachmentMessage != nil })
        #expect(rig.model.attachmentMessage == "Image exceeds the 20MB limit.")
        #expect(rig.model.attachments.isEmpty)
    }

    @Test func theMessageIsClearedByTheNextPickARemovalOrAPublish() async throws {
        let rig = Rig()
        let files = PickedFiles()
        rig.model.addAttachments([loaded(nil)])
        #expect(await eventually { rig.model.attachmentMessage != nil })
        rig.model.addAttachments([loaded(try files.jpeg())])
        #expect(rig.model.attachmentMessage == nil, "the next pick")
        #expect(await eventually { !rig.model.isLoadingAttachments })

        rig.model.addAttachments([loaded(nil)])
        #expect(await eventually { rig.model.attachmentMessage != nil })
        rig.model.removeAttachment(try #require(rig.model.attachments.first).id)
        #expect(rig.model.attachmentMessage == nil, "a removal")

        rig.type("Text only")
        rig.model.addAttachments([loaded(nil)])
        #expect(await eventually { rig.model.attachmentMessage != nil })
        await rig.model.publish()
        #expect(rig.model.attachmentMessage == nil, "a publish")
        #expect(rig.model.phase == .published)
    }

    @Test func removingAPhotoDeletesItsFile() async throws {
        let rig = Rig()
        let files = PickedFiles()
        let urls = try [files.jpeg(), files.jpeg()]
        rig.model.addAttachments(urls.map { loaded($0) })
        #expect(await eventually { !rig.model.isLoadingAttachments })

        rig.model.removeAttachment(rig.model.attachments[0].id)
        #expect(rig.model.attachments.map(\.fileURL) == [urls[1]])
        #expect(!PickedFiles.exists(urls[0]) && PickedFiles.exists(urls[1]))
    }

    @Test func aLoadingSlotCanBeRemovedAndItsLateFileIsDeleted() async throws {
        let rig = Rig()
        let pending = PendingLoad()
        rig.model.addAttachments([pending.load])
        rig.model.removeAttachment(try #require(rig.model.attachments.first).id)
        #expect(rig.model.attachments.isEmpty && !rig.model.isLoadingAttachments)

        let late = try PickedFiles().jpeg()
        pending.finish(late)
        #expect(await eventually { !PickedFiles.exists(late) }, "it arrived after all: deleted")
        #expect(rig.model.attachmentMessage == nil, "not reported")
    }

    @Test func discardingTheDraftDeletesEveryFile() async throws {
        let rig = Rig()
        let files = PickedFiles()
        let ready = try files.jpeg()
        let pending = PendingLoad()
        rig.model.addAttachments([loaded(ready), pending.load])
        #expect(await eventually { rig.model.attachments.first?.isLoading == false })

        rig.model.discard()
        #expect(rig.model.attachments.isEmpty)
        #expect(!PickedFiles.exists(ready))
        let late = try files.jpeg()
        pending.finish(late)
        #expect(await eventually { !PickedFiles.exists(late) })
    }

    @Test func addingOrRemovingAPhotoDropsThePreparedPost() async throws {
        let rig = Rig()
        rig.type("Will fail")
        rig.sdk.setWriteFailure("Request failed: 503")
        await rig.model.publish()
        #expect(rig.model.preparedPostID != nil)

        rig.model.addAttachments([loaded(try PickedFiles().jpeg())])
        #expect(rig.model.preparedPostID == nil, "the post would not point at the photo")
        #expect(rig.model.phase == .editing && rig.model.errorMessage == nil, "the failure was about the old draft")
    }

    @Test func nothingChangesWhilePublishing() async throws {
        let rig = Rig()
        rig.type("Hello")
        rig.sdk.holdWrites()
        let publishing = Task { await rig.model.publish() }
        #expect(await rig.sdk.waitForHeldWrites(1))
        #expect(!rig.model.canAddAttachments, "the photo button is disabled")
        rig.model.addAttachments([loaded(try PickedFiles().jpeg())])
        #expect(rig.model.attachments.isEmpty)
        rig.sdk.releaseWrites()
        await publishing.value
    }
}

// MARK: - Copy

struct ComposerCopyTests {
    /// The composer shows `ComposeFailure`'s copy (the table `ComposeFailureTests` checks), worded for a reply in a
    /// reply composer.
    @Test @MainActor func aReplyFailureIsWordedForAReply() async throws {
        let rig = Rig(context: .reply(to: try parentPost()))
        rig.type("I agree")
        rig.sdk.setWriteFailure("Request failed: 503")
        await rig.model.publish()
        #expect(rig.model.errorMessage == "Could not post reply. Try again.")
    }

    @Test func rawSDKTextNeverReachesTheCopy() {
        for error in [SocialWriteError.invalid("secret detail"), .homeserver("Request failed: 500 at https://x")] {
            for isReply in [false, true] {
                let message = ComposeFailure.write(error).message(isReply: isReply)
                #expect(!message.contains("secret") && !message.contains("500") && !message.contains("https"))
            }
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
