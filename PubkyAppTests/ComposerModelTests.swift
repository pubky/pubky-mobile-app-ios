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

/// A background activity whose time the test runs out by hand, as iOS does.
@MainActor
private final class ManualBackgroundActivity: BackgroundActivity {
    private(set) var begun: [String] = []
    private(set) var ended: [BackgroundActivityToken] = []
    private var expirations: [Int: @MainActor () -> Void] = [:]

    func begin(name: String, expiration: @escaping @MainActor () -> Void) -> BackgroundActivityToken? {
        begun.append(name)
        let token = BackgroundActivityToken(rawValue: begun.count)
        expirations[token.rawValue] = expiration
        return token
    }

    func end(_ token: BackgroundActivityToken) {
        ended.append(token)
        expirations[token.rawValue] = nil
    }

    /// Calls the expiration handler of every activity still running.
    func expire() {
        let pending = Array(expirations.values)
        pending.forEach { $0() }
    }
}

/// A composer over the fake SDK and the Nexus fixtures, the way `MainView` wires one. The viewer has a session, so
/// photo posts upload through it.
@MainActor
private struct Rig {
    let sdk = FakePubkySDKClient()
    let activity = ManualBackgroundActivity()
    let files = PickedFiles()
    let localPosts: LocalPostsModel
    let tagWrites: TagModel
    let mentions: MentionSearchModel
    let model: ComposerModel

    init(context: ComposeContext = .post, signedIn: Bool = true, author: NexusUserDetails? = nil, loadAuthor: (@Sendable () async -> NexusUserDetails?)? = nil, localProfile: LocalProfileModel? = nil, acceptsFiles: Bool = true, draft: ComposerDraft? = nil) {
        let repository = NexusRepository(client: NexusClient(http: FakeHTTPClient(NexusFixtures.responder())), endpoints: NexusEndpoints(configuration: .production), cache: .inMemoryOnly())
        let store = signedIn ? InMemorySessionStore(initial: StoredSession(pubky: viewer, sessionSecret: SDKFixtures.wellFormedSessionSecret)) : InMemorySessionStore()
        let social = SocialWriteService(sdk: sdk, store: store, pubky: viewer)
        let media = MediaWriteService(
            writes: social,
            preparer: ImagePreparer(outputDirectory: files.directory.appending(path: "out", directoryHint: .isDirectory)),
            sleep: { _ in }
        )
        localPosts = LocalPostsModel(viewer: viewer, repository: repository)
        tagWrites = TagModel(service: social, repository: repository)
        mentions = MentionSearchModel(repository: repository, viewer: viewer, debounce: .zero)
        let intake = AttachmentIntake(remuxer: VideoRemuxer(outputDirectory: files.directory.appending(path: "remux", directoryHint: .isDirectory)), acceptsFiles: acceptsFiles)
        model = ComposerModel(context: context, writes: PostWriteService(service: social), media: media, backgroundActivity: activity, localPosts: localPosts, mentions: mentions, localProfile: localProfile, tagWrites: tagWrites, draft: draft, author: author, loadAuthor: loadAuthor, intake: intake)
    }

    /// Adds one picked JPEG and waits until it is loaded.
    @discardableResult
    func attachPhoto() async throws -> URL {
        let url = try files.jpeg()
        model.addAttachments([loaded(url)])
        #expect(await eventually { !model.isLoadingAttachments })
        return url
    }

    /// Types `text` with the caret at its end, like the text view reports it.
    func type(_ text: String) {
        model.text = text
        model.selection = NSRange(location: text.utf16.count, length: 0)
    }

    var putCalls: [(method: String, url: String, content: String)] { sdk.writeCalls.filter { $0.method == "PUT" } }
    var postCalls: [(method: String, url: String, content: String)] { putCalls.filter { $0.url.contains("/posts/") } }
    var tagCalls: [(method: String, url: String, content: String)] { putCalls.filter { $0.url.contains("/tags/") } }
    var uploadedFileURIs: [String] {
        sdk.filePutCalls.map(\.url)
    }

    var deleteCalls: [(method: String, url: String, content: String)] { sdk.writeCalls.filter { $0.method == "DELETE" } }
}

private func ffiError(_ status: String) -> String {
    "Failed to put: Request failed: Server responded with an error: \(status) - x"
}

/// Files standing in for picked photos: JPEGs written to a test directory, or one over the raw-size limit.
private struct PickedFiles {
    let directory = FileManager.default.temporaryDirectory.appending(path: "ComposerModelTests-\(UUID().uuidString)", directoryHint: .isDirectory)

    /// A small real JPEG, so a publish can prepare it.
    func jpeg() throws -> URL {
        try image(.jpeg)
    }

    /// A small real image of `type`, drawn and encoded with ImageIO.
    func image(_ type: UTType) throws -> URL {
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        let context = CGContext(data: nil, width: 32, height: 24, bitsPerComponent: 8, bytesPerRow: 0, space: CGColorSpace(name: CGColorSpace.sRGB)!, bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue)!
        context.setFillColor(red: 0.2, green: 0.6, blue: 0.9, alpha: 1)
        context.fill(CGRect(x: 0, y: 0, width: 32, height: 24))
        let data = NSMutableData()
        let destination = try #require(CGImageDestinationCreateWithData(data as CFMutableData, type.identifier as CFString, 1, nil), "ImageIO encodes \(type.identifier)")
        CGImageDestinationAddImage(destination, context.makeImage()!, nil)
        _ = CGImageDestinationFinalize(destination)
        let url = directory.appending(path: "picked-\(UUID().uuidString).\(type.preferredFilenameExtension ?? "img")")
        try (data as Data).write(to: url)
        return url
    }

    /// A JPEG one byte over `ImagePreparer.maxRawBytes`: a real header, then zeros (sparse: they are not written).
    func oversized() throws -> URL {
        let url = try jpeg()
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
    private let limit = ComposeRules.postMaxLength
    private func a(_ count: Int) -> String { String(repeating: "a", count: count) }
    /// A new post's composer reopened on a saved draft of `text`: the way text over the limit can be there on open.
    private func restored(_ text: String) -> Rig {
        Rig(draft: ComposerDraft(context: .post, text: text, isArticle: false, articleTitle: "", tags: [], tagDraft: ""))
    }

    @Test func postNeedsSomethingToSay() {
        let rig = Rig()
        #expect(!rig.model.canPublish, "empty")
        rig.type("   \n  ")
        #expect(!rig.model.canPublish, "whitespace is nothing")
        rig.type("  hi  ")
        #expect(rig.model.canPublish)
    }

    @Test func theCountIsUTF16UnitsOfTheTextAsTyped() {
        let rig = Rig()
        rig.type("   \n  ")
        #expect(rig.model.characterCount == 6, "leading and trailing spaces count, as on the web")
        rig.type("  hi  ")
        #expect(rig.model.characterCount == 6)
        rig.type("👨‍👩‍👧")
        #expect(rig.model.characterCount == 8, "JavaScript `.length`: every scalar, two units for each emoji")
        rig.type("é" + "e\u{301}")
        #expect(rig.model.characterCount == 3)
        rig.type("😀" + a(1998))
        #expect(rig.model.characterCount == limit, "an emoji and 1998 letters reach the limit")
        #expect(rig.model.canPublish)
    }

    @Test func typingStopsAtTheLimit() {
        let rig = Rig()
        rig.type(a(1999))
        #expect(rig.model.characterCount == 1999 && rig.model.remaining == 1)
        rig.type(a(2000))
        #expect(rig.model.characterCount == 2000 && rig.model.remaining == 0)
        #expect(rig.model.canPublish, "exactly at the limit")
        #expect(!rig.model.isOverLimit)
        rig.type(a(2001))
        #expect(rig.model.text == a(2000), "2001 is refused: the text stays as it was")
        #expect(rig.model.characterCount == 2000 && rig.model.canPublish)
        rig.type(a(1999) + "😀")
        #expect(rig.model.text == a(2000), "an emoji needs two units of room")
        rig.type(a(1999) + " ")
        #expect(rig.model.text == a(1999) + " ", "a trailing space is a unit like any other")
        rig.type(" " + a(1999) + " ")
        #expect(rig.model.text == a(1999) + " ", "and a leading one")
    }

    @Test func deletingWorksAtTheLimit() {
        let rig = Rig()
        rig.type(a(2000))
        rig.type(a(1999))
        #expect(rig.model.characterCount == 1999)
        rig.type(a(2000))
        #expect(rig.model.characterCount == 2000, "and typing again up to it")
    }

    @Test func aMentionOrAnAtThatWouldRunOverDoesNothing() {
        let rig = Rig()
        rig.type(a(2000))
        rig.model.insertAt()
        #expect(rig.model.text == a(2000))
        #expect(rig.model.selection == NSRange(location: 2000, length: 0), "the caret stays")
        rig.type(a(1999))
        rig.model.insertAt()
        #expect(rig.model.text == a(1999), "\" @\" needs two units")
        rig.type(a(1998) + " ")
        rig.model.insertAt()
        #expect(rig.model.text == a(1998) + " @", "\"@\" after a space needs one")
    }

    @Test(arguments: [true, false])
    func aMentionThatWouldRunOverLeavesTheTextAlone(focused: Bool) {
        let user = NexusUserDetails(id: String(repeating: "b", count: 52), name: "Ann", bio: "", image: nil, links: nil, status: nil, indexedAt: 1)
        // "@An" (3 units) becomes "pubky" + 52 + " " (58): the text grows by 55.
        let rig = Rig()
        rig.type(a(1942) + " @An")
        rig.model.isFocused = focused
        rig.model.selectMention(user)
        #expect(rig.model.text == a(1942) + " @An", "2001 would run over")
        #expect(rig.model.selection == NSRange(location: 1946, length: 0), "the caret stays")
        #expect(rig.model.isFocused == focused, "focus stays as it was")

        rig.type(a(1941) + " @An")
        rig.model.selectMention(user)
        #expect(rig.model.text == a(1941) + " pubky\(user.id) ", "exactly 2000 lands")
        #expect(rig.model.characterCount == limit)
        #expect(rig.model.selection == NSRange(location: limit, length: 0))
    }

    @Test func textOverTheLimitOnOpenIsKeptWhole() {
        let rig = restored(a(2003))
        #expect(rig.model.text == a(2003), "never cut")
        #expect(rig.model.characterCount == 2003 && rig.model.isOverLimit && rig.model.remaining == -3)
        #expect(!rig.model.canPublish, "Post is blocked while over the limit")
        rig.type(a(2003) + "b")
        #expect(rig.model.text == a(2003), "adding is refused")
        rig.type("b" + a(2002))
        #expect(rig.model.text == a(2003), "so is replacing a character while still over")
        rig.type(a(2002))
        #expect(rig.model.characterCount == 2002, "deleting works")
        #expect(!rig.model.canPublish)
        rig.type(a(2000))
        #expect(rig.model.canPublish && !rig.model.isOverLimit, "back at the limit, Post works")
        rig.type(a(2001))
        #expect(rig.model.text == a(2000), "and the limit holds again")
    }

    @Test func publishingDoesNothingOverTheLimit() async {
        let rig = restored(a(2001))
        await rig.model.publish()
        #expect(rig.sdk.writeCalls.isEmpty)
        #expect(rig.model.phase == .editing)
    }

    @Test func aPostAlwaysShowsItsCountAgainstTheLimit() {
        let rig = Rig()
        #expect(rig.model.showsCounter && rig.model.counterText == "0/\(limit)")
        rig.type("New test")
        #expect(rig.model.counterText == "8/\(limit)")
        #expect(!rig.model.isCounterAtLimit)
        rig.type(a(1999))
        #expect(!rig.model.isCounterAtLimit)
        rig.type(a(2000))
        #expect(rig.model.counterText == "2000/\(limit)")
        #expect(rig.model.isCounterAtLimit, "destructive at the limit, as the web's counter (`count >= max`)")
        let over = restored(a(2012))
        #expect(over.model.counterText == "\(limit + 12)/\(limit)")
        #expect(over.model.isCounterAtLimit)
    }

    @Test func voiceOverReadsTheCounterAndPostByState() {
        let rig = Rig()
        rig.type(a(limit - 7))
        #expect(rig.model.counterAccessibilityLabel == "7 characters remaining")
        #expect(rig.model.postAccessibilityLabel == "Post")
        rig.type(a(limit))
        #expect(rig.model.counterAccessibilityLabel == "0 characters remaining")
        #expect(rig.model.postAccessibilityLabel == "Post")
        let over = restored(a(limit + 3))
        #expect(over.model.counterAccessibilityLabel == "3 characters over the limit")
        #expect(over.model.postAccessibilityLabel == "Post, 3 characters over the limit")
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
        #expect(json["content"] as? String == "Hello #pubky" && json["kind"] as? String == "note")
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
        #expect(json["parent"] as? String == "pubky://\(parentAuthor)/pub/social/v1/posts/\(parentID)")

        let published = try #require(rig.model.published)
        #expect(rig.localPosts.replies(to: parent.id, excluding: []).map(\.id) == [published.post.id])
        #expect(rig.localPosts.rootPosts(for: .default, excluding: []).isEmpty, "a reply is not a feed post")
        #expect(rig.localPosts.displayedReplyCount(for: parent) == 3)
    }

    @Test func aRepostPublishesWithoutTextAndShowsTheOriginal() async throws {
        let original = try parentPost()
        let rig = Rig(context: .repost(of: original))
        #expect(rig.model.isRepost && rig.model.original == original)
        #expect(rig.model.canPublish, "the text of a repost is optional")
        #expect(!rig.model.hasContent, "nothing typed: Cancel closes at once")
        await rig.model.publish()

        let call = try #require(rig.postCalls.first)
        let json = try #require(JSONSerialization.jsonObject(with: Data(call.content.utf8)) as? [String: Any])
        #expect(json["embed"] as? String == "pubky://\(parentAuthor)/pub/social/v1/posts/\(parentID)")
        #expect(json["content"] as? String == "")

        let published = try #require(rig.model.published)
        #expect(published.post.post.relationships.reposted == "pubky://\(parentAuthor)/pub/social/v1/posts/\(parentID)")
        #expect(published.post.original?.post.details.id == parentID, "the local card shows the original")
        #expect(published.post.isPlainRepost)
        #expect(rig.localPosts.rootPosts(for: .default, excluding: []).map(\.id) == [published.post.id], "shown in the feed at once")
    }

    @Test func aRepostUpdatesTheOriginalLocally() async throws {
        let original = try parentPost()
        let rig = Rig(context: .repost(of: original))
        rig.model.tagDraft = "bitcoin"
        #expect(rig.model.addTag())
        await rig.model.publish()

        let originalURI = "pubky://\(parentAuthor)/pub/social/v1/posts/\(parentID)"
        #expect(rig.tagCalls.count == 1, "the tag went on the original")
        #expect(rig.tagWrites.tags(for: originalURI, nexus: original.post.tags).map(\.label) == ["bitcoin"], "and shows there at once")
        #expect(rig.localPosts.displayedRepostCount(for: original) == original.post.counts.reposts + 1)
    }

    @Test func aQuotesTagsStayOnTheQuote() async throws {
        let original = try parentPost()
        let rig = Rig(context: .repost(of: original))
        rig.type("So true")
        rig.model.tagDraft = "bitcoin"
        #expect(rig.model.addTag())
        await rig.model.publish()

        let published = try #require(rig.model.published)
        #expect(rig.tagWrites.tags(for: "pubky://\(parentAuthor)/pub/social/v1/posts/\(parentID)", nexus: []).isEmpty)
        #expect(published.post.post.tags.map(\.label) == ["bitcoin"], "the quote's local card carries them")
        #expect(rig.localPosts.displayedRepostCount(for: original) == original.post.counts.reposts + 1, "a quote is a repost too")
    }

    @Test func aRepostEmbedsTheOriginalsURI() async throws {
        let object = NexusFixtures.postJSON(id: parentID, author: parentAuthor, content: "", indexedAt: 1_789_530_927_344, kind: "image", attachments: [NexusFixtures.fileURI])
        let picture = TimelinePost(post: try JSONDecoder().decode(NexusPost.self, from: NexusFixtures.data(object)), author: nil, attachments: [])
        let rig = Rig(context: .repost(of: picture))
        rig.type("Look at this")
        await rig.model.publish()

        let call = try #require(rig.postCalls.first)
        let json = try #require(JSONSerialization.jsonObject(with: Data(call.content.utf8)) as? [String: Any])
        #expect(json["kind"] as? String == "note", "the quote is a note")
        #expect(json["embed"] as? String == "pubky://\(parentAuthor)/pub/social/v1/posts/\(parentID)", "v1 embed is the canonical post URI")
    }

    @Test func aQuoteKeepsItsText() async throws {
        let rig = Rig(context: .repost(of: try parentPost()))
        rig.type("So true")
        await rig.model.publish()
        let published = try #require(rig.model.published)
        #expect(published.post.details.content == "So true")
        #expect(published.post.original != nil && !published.post.isPlainRepost)
    }

    @Test func cancellingBeforeTheTextPUTSendsNothingAndKeepsThePost() async throws {
        let rig = Rig()
        rig.type("Not yet")
        let publishing = try #require(rig.model.startPublish())
        // The task has not run yet: it starts on the main actor once this test yields, already cancelled.
        rig.model.cancelPublish()
        await publishing.value

        #expect(rig.putCalls.isEmpty, "no PUT")
        #expect(rig.model.phase == .failed(.cancelled))
        let id = try #require(rig.model.preparedPostID, "the object is kept for the next tap")

        await rig.model.publish()
        #expect(rig.model.phase == .published)
        #expect(rig.postCalls.count == 1 && rig.postCalls[0].url.contains("/posts/\(id)/"), "the same post")
    }

    @Test func aCancelledResendKeepsThePostAndItsUploads() async throws {
        let rig = Rig()
        rig.type("Look")
        try await rig.attachPhoto()
        rig.sdk.setWriteFailure(ffiError("503 Service Unavailable"), forURLsContaining: "/posts/")
        await rig.model.publish()
        let id = try #require(rig.model.preparedPostID, "an unknown outcome keeps the post")
        rig.sdk.setWriteFailure(nil)

        let resending = try #require(rig.model.startPublish())
        rig.model.cancelPublish()
        await resending.value
        #expect(rig.model.phase == .failed(.cancelled))
        #expect(rig.model.preparedPostID == id, "kept, with its uploads")
        #expect(rig.postCalls.count == 1, "the cancelled re-send sent nothing")

        await rig.model.publish()
        #expect(rig.model.phase == .published)
        #expect(rig.postCalls.count == 2 && rig.postCalls[0].url == rig.postCalls[1].url, "the same post again")
        #expect(rig.postCalls[0].content == rig.postCalls[1].content)
        #expect(rig.sdk.filePutCalls.count == 1, "nothing uploaded again")
        #expect(rig.model.published?.post.attachments.count == 1, "the kept uploads went with it")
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
        #expect(rig.postCalls[1].url.contains("/posts/\(id)/"))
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
        #expect(rig.postCalls.last?.url.contains("/posts/\(published.post.details.id)/") == true)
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
        // Text over the limit: `ComposerLimitTests.publishingDoesNothingOverTheLimit` (it can only arrive on open).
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

    @Test func theAuthorIsTheProfileSavedThisSession() async throws {
        let repository = NexusRepository(client: NexusClient(http: FakeHTTPClient(NexusFixtures.responder())), endpoints: NexusEndpoints(configuration: .production), cache: .inMemoryOnly())
        let localProfile = LocalProfileModel(viewer: viewer, repository: repository)
        let written = try SocialWriteService(sdk: FakePubkySDKClient(), store: InMemorySessionStore(), pubky: viewer)
            .profileObject(name: "Saved Name", bio: "", image: nil, links: [], status: nil)
        await localProfile.record(json: written.json, avatar: .unchanged)

        let known = NexusUserDetails(id: viewer, name: "From profile", bio: "", image: nil, links: nil, status: nil, indexedAt: 0)
        let rig = Rig(author: known, loadAuthor: { viewerDetails }, localProfile: localProfile)
        #expect(rig.model.author?.name == "Saved Name", "the session profile, overlaid")
        await rig.model.loadAuthor()
        #expect(rig.model.author?.name == "Saved Name", "and the loaded details, overlaid")

        rig.type("Hello")
        await rig.model.publish()
        #expect(rig.model.published?.post.author?.name == "Saved Name", "a new post's local card names the saved profile")
        #expect(rig.localPosts.rootPosts(for: .default, excluding: []).first?.author?.name == "Saved Name")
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

    @Test func anUnsupportedTypeIsRefusedWhenItArrives() async throws {
        let rig = Rig()
        let files = PickedFiles()
        let tiff = try files.image(.tiff)
        rig.model.addAttachments([loaded(tiff)])
        #expect(await eventually { rig.model.attachmentMessage != nil })
        #expect(rig.model.attachmentMessage == ComposeFailure.unsupportedTypeMessage(acceptsFiles: true))
        #expect(rig.model.attachments.isEmpty)
        #expect(!PickedFiles.exists(tiff), "deleted")

        rig.model.addAttachments([loaded(try files.image(.tiff)), loaded(try files.image(.bmp)), loaded(try files.jpeg())])
        #expect(await eventually { !rig.model.isLoadingAttachments })
        #expect(rig.model.attachmentMessage == "2 files have an unsupported type. Supported: \(AttachmentTypes.supportedList(acceptsFiles: true)).")
        #expect(rig.model.attachments.count == 1, "the JPEG is added")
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

// MARK: - Publishing with photos

@MainActor
struct ComposerPhotoPublishTests {
    @Test func aPhotoPostUploadsThenPublishesAndShowsTheUploadedFile() async throws {
        let rig = Rig()
        rig.type("Look")
        let original = try await rig.attachPhoto()
        await rig.model.publish()

        #expect(rig.model.phase == .published)
        #expect(rig.sdk.filePutCalls.count == 1, "one v1 media upload")
        let uploadedURI = try #require(rig.uploadedFileURIs.first)
        let post = try #require(rig.postCalls.first)
        let json = try #require(JSONSerialization.jsonObject(with: Data(post.content.utf8)) as? [String: Any])
        #expect(json["kind"] as? String == "image")
        let attachments = try #require(json["attachments"] as? [[String: Any]])
        #expect(attachments.compactMap { $0["uri"] as? String } == [uploadedURI])

        let published = try #require(rig.model.published)
        let file = try #require(published.post.attachments.first)
        #expect(file.uri == uploadedURI)
        let local = try #require(rig.localPosts.localFileURL(for: file.uri), "shown at once from a local file")
        #expect(local == rig.sdk.filePutCalls.first?.fileURL, "the file that was uploaded")
        #expect(!PickedFiles.exists(original), "the picked original (it can carry GPS) is gone")

        rig.model.cancelPublish()
        rig.model.discard()
        #expect(PickedFiles.exists(local), "closing the sheet after a publish leaves the file to local display")
    }

    @Test func aPhotoAloneIsAnImagePost() async throws {
        let rig = Rig()
        try await rig.attachPhoto()
        #expect(rig.model.canPublish)
        await rig.model.publish()
        let post = try #require(rig.postCalls.first)
        let json = try #require(JSONSerialization.jsonObject(with: Data(post.content.utf8)) as? [String: Any])
        #expect(json["kind"] as? String == "image" && json["content"] as? String == "")
        #expect(rig.model.phase == .published)
    }

    @Test func aPublishRunsInsideABackgroundActivity() async throws {
        let rig = Rig()
        rig.type("Text")
        await rig.model.publish()
        let photo = Rig()
        try await photo.attachPhoto()
        await photo.model.publish()
        for activity in [rig.activity, photo.activity] {
            #expect(activity.begun == ["app.pubky.mobile.publish"])
            #expect(activity.ended.count == 1, "ended once the publish is over")
        }
    }

    @Test func aRetryAfterADefiniteRejectionUploadsAgainWithNewIDs() async throws {
        let rig = Rig()
        rig.type("Look")
        let original = try await rig.attachPhoto()
        rig.sdk.setWriteFailure(ffiError("400 Bad Request"), forURLsContaining: "/posts/")
        await rig.model.publish()

        #expect(rig.model.errorMessage == "Could not create post. Try again.")
        #expect(rig.model.preparedPostID == nil, "refused: there is nothing to re-send")
        #expect(!rig.deleteCalls.isEmpty, "its uploads were rolled back")
        #expect(rig.model.text == "Look" && rig.model.attachments.count == 1, "the draft stays")
        guard case .prepared(let sanitized)? = rig.model.attachments.first?.file else {
            Issue.record("the draft item holds the sanitized file")
            return
        }
        #expect(!PickedFiles.exists(original), "and the original is deleted")

        rig.sdk.setWriteFailure(nil)
        await rig.model.publish()
        #expect(rig.model.phase == .published)
        #expect(rig.postCalls.count == 2 && rig.postCalls[0].url != rig.postCalls[1].url, "a new post id")
        #expect(rig.uploadedFileURIs.count == 2 && rig.uploadedFileURIs[0] == rig.uploadedFileURIs[1], "v1 files are content-addressed")
        #expect(rig.sdk.filePutCalls.map(\.fileURL) == [sanitized.fileURL, sanitized.fileURL], "the same sanitized file, not encoded again")
    }

    @Test func anUploadFailureStartsOverToo() async throws {
        let rig = Rig()
        try await rig.attachPhoto()
        rig.sdk.scriptFilePuts([.server(status: 507)])
        await rig.model.publish()
        #expect(rig.model.errorMessage == ComposeFailure.storageLimitMessage)
        #expect(rig.model.preparedPostID == nil)
        #expect(rig.postCalls.isEmpty, "no post without its photos")

        await rig.model.publish()
        #expect(rig.model.phase == .published)
        #expect(rig.sdk.filePutCalls.count == 2)
    }

    @Test func aRetryAfterAnUnknownOutcomeResendsTheSamePostWithoutUploading() async throws {
        let rig = Rig()
        rig.type("Look")
        try await rig.attachPhoto()
        rig.sdk.setWriteFailure(ffiError("503 Service Unavailable"), forURLsContaining: "/posts/")
        await rig.model.publish()

        #expect(rig.model.errorMessage == "Could not create post. Try again.")
        let id = try #require(rig.model.preparedPostID, "it may have landed: kept")
        #expect(rig.deleteCalls.isEmpty, "nothing rolled back")

        rig.sdk.setWriteFailure(nil)
        await rig.model.publish()
        #expect(rig.model.phase == .published)
        #expect(rig.postCalls.count == 2)
        #expect(rig.postCalls[0].url == rig.postCalls[1].url && rig.postCalls[1].url.contains("/posts/\(id)/"), "the same post")
        #expect(rig.postCalls[0].content == rig.postCalls[1].content, "with the same JSON")
        #expect(rig.sdk.filePutCalls.count == 1, "nothing uploaded again")
        #expect(rig.model.published?.post.attachments.count == 1)
    }

    @Test func removingAPhotoAfterAnUnknownOutcomeDropsThePost() async throws {
        let rig = Rig()
        try await rig.attachPhoto()
        try await rig.attachPhoto()
        rig.sdk.setWriteFailure(ffiError("503 Service Unavailable"), forURLsContaining: "/posts/")
        await rig.model.publish()
        #expect(rig.model.preparedPostID != nil)

        rig.model.removeAttachment(try #require(rig.model.attachments.last).id)
        #expect(rig.model.preparedPostID == nil, "the kept post points at both photos")
        rig.sdk.setWriteFailure(nil)
        await rig.model.publish()
        #expect(rig.postCalls.count == 2 && rig.postCalls[0].url != rig.postCalls[1].url, "a new post")
        #expect(rig.model.published?.post.attachments.count == 1)
    }

    @Test(.timeLimit(.minutes(1))) func cancellingMidUploadSendsNothingMore() async throws {
        let rig = Rig()
        try await rig.attachPhoto()
        rig.sdk.holdFilePuts()
        let publishing = try #require(rig.model.startPublish())
        await rig.sdk.waitUntilFilePutsHeld(1)

        rig.model.cancelPublish()
        rig.sdk.releaseFilePuts()
        await publishing.value
        #expect(rig.postCalls.isEmpty, "no post PUT")
        #expect(rig.model.phase == .failed(.cancelled))
        #expect(rig.activity.ended.count == 1)
    }

    @Test(.timeLimit(.minutes(1))) func backgroundTimeRunningOutCancelsThePublishThenEndsTheActivity() async throws {
        let rig = Rig()
        rig.type("Look")
        try await rig.attachPhoto()
        rig.sdk.holdFilePuts()
        let publishing = try #require(rig.model.startPublish())
        await rig.sdk.waitUntilFilePutsHeld(1)

        rig.activity.expire()
        #expect(rig.activity.ended.count == 1, "the activity ends at once")
        rig.sdk.releaseFilePuts()
        await publishing.value
        #expect(rig.postCalls.isEmpty, "nothing more was sent")
        #expect(rig.model.errorMessage == "Could not create post. Try again.", "the generic copy")
        #expect(rig.activity.ended.count == 1, "and is not ended twice")
        #expect(rig.model.attachments.count == 1 && rig.model.canPublish, "the draft stays for a retry")
    }

    @Test(.timeLimit(.minutes(1))) func closingTheSheetMidPublishDeletesTheDraftsFilesWhenItStops() async throws {
        let rig = Rig()
        try await rig.attachPhoto()
        rig.sdk.holdFilePuts()
        let publishing = try #require(rig.model.startPublish())
        await rig.sdk.waitUntilFilePutsHeld(1)
        let sanitized = try #require(rig.model.attachments.first?.fileURL)

        rig.model.cancelPublish()
        rig.model.discard()
        #expect(PickedFiles.exists(sanitized), "in use until the publish stops")
        rig.sdk.releaseFilePuts()
        await publishing.value
        #expect(!PickedFiles.exists(sanitized))
        #expect(rig.model.attachments.isEmpty)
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

    @Test @MainActor func aRepostFailureIsWordedForARepost() async throws {
        let rig = Rig(context: .repost(of: try parentPost()))
        rig.sdk.setWriteFailure("Request failed: 503")
        await rig.model.publish()
        #expect(rig.model.errorMessage == "Could not repost. Try again.")
        #expect(rig.model.canPublish, "Repost retries")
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
        #expect(ComposeContext.repost(of: parent).id == "repost:\(parent.id)")
        #expect(ComposeContext.repost(of: parent) != ComposeContext.reply(to: parent), "a repost is not a reply")
    }
}

// MARK: - Videos, audio and files

/// A pick that hands over `url` at once.
private func pick(_ url: URL, named name: String, from origin: PickedFile.Origin, expected: AttachmentKind?) -> AttachmentPick {
    AttachmentPick(expected: expected) { PickedFile(url: url, name: name, origin: origin) }
}

private func jsonObject(_ text: String) throws -> [String: Any] {
    try #require(JSONSerialization.jsonObject(with: Data(text.utf8)) as? [String: Any])
}

private extension Rig {
    /// Where `document` copies the files chosen in Files.
    var scratch: MediaScratch { MediaScratch(directory: files.directory.appending(path: "scratch", directoryHint: .isDirectory)) }

    /// `url`'s file moved to `name` in a new directory of the test's, so that `document` picks it under that name.
    func named(_ name: String, from url: URL) throws -> URL {
        let directory = files.directory.appending(path: "named-\(UUID().uuidString)", directoryHint: .isDirectory)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        let target = directory.appending(path: name, directoryHint: .notDirectory)
        try FileManager.default.moveItem(at: url, to: target)
        return target
    }

    /// A file chosen in Files, as the composer's importer hands it over.
    func document(_ url: URL, acceptsFiles: Bool = true) -> AttachmentPick {
        AttachmentPick.document(url, acceptsFiles: acceptsFiles, scratch: scratch)
    }

    /// A PDF named `name`, ready for `document`.
    func pdf(named name: String) throws -> URL {
        try named(name, from: MediaFixtures.pdf(in: files.directory))
    }

    var scratchFiles: [String] {
        (try? FileManager.default.contentsOfDirectory(atPath: scratch.directory.path(percentEncoded: false))) ?? []
    }

    /// Nine photos in the draft, loaded.
    func fillWithNinePhotos() async throws {
        model.addAttachments(try (0..<9).map { _ in loaded(try files.jpeg()) })
        #expect(await eventually { !model.isLoadingAttachments })
        #expect(model.attachments.count == 9)
    }
}

@MainActor
@Suite(.timeLimit(.minutes(1)))
struct ComposerFileAttachmentTests {
    @Test func aVideoAnAudioAndAFileKeepTheirOrderAndNames() async throws {
        let rig = Rig()
        let movie = try await MediaFixtures.quickTimeMovie(in: rig.files.directory)
        let wav = try MediaFixtures.wav(in: rig.files.directory)
        let pdf = try MediaFixtures.pdf(in: rig.files.directory)

        rig.model.addPicks([
            pick(movie, named: "Sample video.mov", from: .photos, expected: .video),
            pick(wav, named: "Sample audio.wav", from: .files, expected: nil),
            pick(pdf, named: "Sample document.pdf", from: .files, expected: nil),
        ])
        let loading: [AttachmentKind?] = [.video, nil, nil]
        #expect(rig.model.attachments.map(\.kind) == loading, "while they load: the video is known, the files are not")
        // The movie is converted by AVFoundation, which can take a while on a busy simulator.
        #expect(await eventually(timeout: .seconds(30)) { !rig.model.isLoadingAttachments })

        let kinds: [AttachmentKind?] = [.video, .audio, .file]
        #expect(rig.model.attachments.map(\.kind) == kinds)
        #expect(rig.model.attachments.map(\.name) == ["Sample video.mp4", "Sample audio.wav", "Sample document.pdf"])
        #expect(rig.model.attachmentMessage == nil)
        #expect(rig.model.canPublish, "files alone are a post")
    }

    @Test func fileRejectionsAreTheWebsLines() async throws {
        let rig = Rig()
        let limit = AttachmentTypes.maxFileBytes
        let first = try rig.named("One.pdf", from: MediaFixtures.sparse(in: rig.files.directory, pathExtension: "pdf", bytes: limit + 1))
        let second = try rig.named("Two.pdf", from: MediaFixtures.sparse(in: rig.files.directory, pathExtension: "pdf", bytes: limit + 1))
        let notes = try rig.named("notes.md", from: MediaFixtures.sparse(in: rig.files.directory, pathExtension: "md", bytes: 10))

        rig.model.addPicks([rig.document(first), rig.document(second), rig.document(notes)])

        let supported = "javascript, json, pdf, zip, mpeg, wav, gif, jpeg, png, webp, css, html, plain, xml, mp4, mpeg"
        #expect(rig.model.attachmentMessage == "2 files exceed the 100MB limit.\nUnsupported file type. Supported: \(supported).")
        #expect(rig.model.attachments.isEmpty, "a file the web refuses at once never gets a slot")
        #expect(rig.scratchFiles.isEmpty, "and is never copied")
    }

    @Test func aFileThatCannotLoadIsItsOwnLine() async throws {
        let rig = Rig()
        rig.model.addPicks([AttachmentPick(expected: nil) { nil }])
        #expect(await eventually { rig.model.attachmentMessage != nil })
        #expect(rig.model.attachmentMessage == "A file could not be loaded.")

        rig.model.addPicks([AttachmentPick(expected: nil) { nil }, AttachmentPick(expected: .video) { nil }])
        #expect(await eventually { !rig.model.isLoadingAttachments })
        #expect(rig.model.attachmentMessage == "2 files could not be loaded.")
        #expect(rig.model.attachments.isEmpty)
    }

    @Test func withFilesOffAPDFIsUnsupported() async throws {
        let rig = Rig(acceptsFiles: false)
        let pdf = try rig.pdf(named: "Report.pdf")

        rig.model.addPicks([rig.document(pdf, acceptsFiles: false)])

        #expect(rig.model.attachmentMessage == "Unsupported file type. Supported: gif, jpeg, png, webp.")
        #expect(rig.model.attachments.isEmpty)
    }

    @Test func aPDFPostWritesItsRecordUnderItsNameAndIsAFilePost() async throws {
        let rig = Rig()
        let original = try rig.pdf(named: "Report.pdf")
        let bytes = try Data(contentsOf: original)
        rig.model.addPicks([rig.document(original)])
        #expect(await eventually { !rig.model.isLoadingAttachments })

        await rig.model.publish()

        #expect(rig.model.phase == .published)
        let post = try jsonObject(try #require(rig.postCalls.first).content)
        #expect(post["kind"] as? String == "file")
        let attachments = try #require(post["attachments"] as? [[String: Any]])
        #expect(attachments.first?["name"] as? String == "Report.pdf")
        let put = try #require(rig.sdk.filePutCalls.first)
        #expect(put.url.hasSuffix(".pdf"))
        #expect(try Data(contentsOf: put.fileURL) == bytes, "uploaded byte for byte: a genuine PDF is never sniffed into an image")
        let published = try #require(rig.model.published)
        #expect(published.post.attachments.first?.contentType == "application/pdf")
        #expect(published.post.attachments.first?.name == "Report.pdf")
    }

    @Test func aJPEGNamedPDFIsUploadedAsASanitizedImage() async throws {
        let rig = Rig()
        let properties: [CFString: Any] = [
            kCGImagePropertyGPSDictionary: [
                kCGImagePropertyGPSLatitude: 51.5007, kCGImagePropertyGPSLatitudeRef: "N",
                kCGImagePropertyGPSLongitude: 0.1246, kCGImagePropertyGPSLongitudeRef: "W",
            ] as [CFString: Any],
            kCGImagePropertyTIFFDictionary: [kCGImagePropertyTIFFMake: "SENTINELMAKE"] as [CFString: Any],
        ]
        let jpeg = try #require(TestImages.encode([TestImages.marked(width: 64, height: 48)], type: .jpeg, properties: properties))
        #expect(jpeg.range(of: Data("SENTINELMAKE".utf8)) != nil, "the picked file carries the metadata")
        try FileManager.default.createDirectory(at: rig.files.directory, withIntermediateDirectories: true)
        let source = rig.files.directory.appending(path: "photo-\(UUID().uuidString)", directoryHint: .notDirectory)
        try jpeg.write(to: source)
        let original = try rig.named("Report.pdf", from: source)
        rig.model.addPicks([rig.document(original)])
        #expect(await eventually { !rig.model.isLoadingAttachments })
        #expect(rig.model.attachments.first?.kind == .image, "by its bytes, whatever its name")

        await rig.model.publish()

        #expect(rig.model.phase == .published)
        let put = try #require(rig.sdk.filePutCalls.first)
        #expect(rig.model.published?.post.attachments.first?.contentType == "image/jpeg")
        let uploaded = try Data(contentsOf: put.fileURL)
        #expect(uploaded.range(of: Data("SENTINELMAKE".utf8)) == nil, "the metadata is gone")
        #expect(TestImages.properties(of: put.fileURL)[kCGImagePropertyGPSDictionary] == nil)
        #expect(put.url.hasSuffix(".jpg"))
        let post = try jsonObject(try #require(rig.postCalls.first).content)
        #expect(post["kind"] as? String == "image")
        let attachments = try #require(post["attachments"] as? [[String: Any]])
        #expect(attachments.first?["name"] as? String != "Report.pdf", "a random name, as for a photo")
    }

    @Test func anSVGUnderAnotherNameNeverReachesTheDraft() async throws {
        let rig = Rig()
        try FileManager.default.createDirectory(at: rig.files.directory, withIntermediateDirectories: true)
        let source = rig.files.directory.appending(path: "drawing-\(UUID().uuidString)", directoryHint: .notDirectory)
        try Data(#"<svg xmlns="http://www.w3.org/2000/svg" width="1" height="1"/>"#.utf8).write(to: source)
        let original = try rig.named("drawing.xml", from: source)

        rig.model.addPicks([rig.document(original)])
        #expect(await eventually { rig.model.attachmentMessage != nil })

        #expect(rig.model.attachmentMessage == ComposeFailure.unsupportedTypeMessage(acceptsFiles: true))
        #expect(rig.model.attachments.isEmpty, "publish uploads only the draft's attachments, so it is never uploaded")
        #expect(rig.scratchFiles.isEmpty, "the copy is deleted")
    }

    @Test func aRefusedFileTakesNoSlot() async throws {
        let rig = Rig()
        try await rig.fillWithNinePhotos()
        let tooBig = try rig.named("Big.pdf", from: MediaFixtures.sparse(in: rig.files.directory, pathExtension: "pdf", bytes: AttachmentTypes.maxFileBytes + 1))
        let small = try rig.pdf(named: "a.pdf")

        rig.model.addPicks([rig.document(tooBig), rig.document(small)])
        #expect(await eventually { !rig.model.isLoadingAttachments })

        #expect(rig.model.attachments.count == 10, "the refused file took no slot")
        #expect(rig.model.attachments.last?.name == "a.pdf")
        #expect(rig.model.attachmentMessage == "File exceeds the 100MB limit.")
        #expect(rig.scratchFiles.count == 1, "no copy of the oversized one")

        let other = Rig()
        try await other.fillWithNinePhotos()
        let notes = try other.named("notes.md", from: MediaFixtures.sparse(in: other.files.directory, pathExtension: "md", bytes: 10))
        let picks = [other.document(notes), other.document(try other.pdf(named: "a.pdf")), other.document(try other.pdf(named: "b.pdf"))]

        other.model.addPicks(picks)
        #expect(await eventually { !other.model.isLoadingAttachments })

        #expect(other.model.attachments.count == 10 && other.model.attachments.last?.name == "a.pdf")
        let lines = try #require(other.model.attachmentMessage).split(separator: "\n").map(String.init)
        #expect(lines == [ComposeFailure.unsupportedTypeMessage(acceptsFiles: true), "Maximum 10 files allowed. Some files were not added."], "\(lines)")

        // Once the draft is full the rest of the pick is not examined: a later bad file is not reported.
        let third = Rig()
        try await third.fillWithNinePhotos()
        let more = [third.document(try third.pdf(named: "a.pdf")), third.document(try third.named("notes.md", from: MediaFixtures.sparse(in: third.files.directory, pathExtension: "md", bytes: 10)))]
        third.model.addPicks(more)
        #expect(await eventually { !third.model.isLoadingAttachments })
        #expect(third.model.attachments.count == 10)
        #expect(third.model.attachmentMessage == "Maximum 10 files allowed. Some files were not added.", "as on the web, where the loop stops at the full draft")
    }

    @Test func aFileRefusedWhenPickedKeepsThePostOfAnUnknownOutcome() async throws {
        let rig = Rig()
        rig.type("Look")
        try await rig.attachPhoto()
        rig.sdk.setWriteFailure(ffiError("503 Service Unavailable"), forURLsContaining: "/posts/")
        await rig.model.publish()
        let id = try #require(rig.model.preparedPostID, "an unknown outcome keeps the post")
        rig.sdk.setWriteFailure(nil)

        let notes = try rig.named("notes.md", from: MediaFixtures.sparse(in: rig.files.directory, pathExtension: "md", bytes: 10))
        rig.model.addPicks([rig.document(notes)])
        #expect(rig.model.attachments.count == 1, "nothing was added")
        #expect(rig.model.preparedPostID == id, "so the kept post still matches the draft")
        #expect(rig.model.inlineMessage == ComposeFailure.unsupportedTypeMessage(acceptsFiles: true), "the refusal shows, not the failure")

        await rig.model.publish()
        #expect(rig.model.phase == .published)
        #expect(rig.postCalls.count == 2 && rig.postCalls[0].url == rig.postCalls[1].url, "the same post again, not a duplicate")
        #expect(rig.sdk.filePutCalls.count == 1, "nothing uploaded again")
    }

    @Test func aVideoMakesItAVideoPost() async throws {
        let rig = Rig()
        let movie = try await MediaFixtures.quickTimeMovie(in: rig.files.directory)
        rig.model.addPicks([pick(movie, named: "Clip.mov", from: .photos, expected: .video)])
        // The movie is converted by AVFoundation, which can take a while on a busy simulator.
        #expect(await eventually(timeout: .seconds(30)) { !rig.model.isLoadingAttachments })
        try await rig.attachPhoto()

        await rig.model.publish()

        #expect(rig.model.phase == .published)
        let post = try jsonObject(try #require(rig.postCalls.first).content)
        #expect(post["kind"] as? String == "video")
        #expect(rig.sdk.filePutCalls.count == 2)
        #expect(Set(try #require(rig.model.published).post.attachments.map(\.contentType)) == ["video/mp4", "image/jpeg"])
    }

    @Test func removingAFileDeletesOnlyTheScratchCopy() async throws {
        let rig = Rig()
        let original = try rig.pdf(named: "Report.pdf")
        rig.model.addPicks([rig.document(original)])
        #expect(await eventually { !rig.model.isLoadingAttachments })
        let copy = try #require(rig.model.attachments.first?.fileURL)
        #expect(copy != original && rig.scratch.contains(copy) && PickedFiles.exists(copy))

        rig.model.removeAttachment(try #require(rig.model.attachments.first).id)

        #expect(!PickedFiles.exists(copy), "the draft's copy is deleted")
        #expect(PickedFiles.exists(original), "the user's file is not")
    }
}

// MARK: - Attachment tile labels

struct ComposerAttachmentLabelTests {
    @Test func aLoadedImageKeepsItsLabel() {
        #expect(ComposerAttachmentsRow.label(kind: .image, name: nil, index: 0, count: 1, isLoading: false) == "Image 1 of 1")
        #expect(ComposerAttachmentsRow.label(kind: .image, name: "6f1e.jpg", index: 1, count: 3, isLoading: false) == "Image 2 of 3", "a photo's name is random: not spoken")
    }

    @Test func aLoadingTileSaysWhatIsLoading() {
        #expect(ComposerAttachmentsRow.label(kind: .image, name: nil, index: 0, count: 3, isLoading: true) == "Loading image 1 of 3")
        #expect(ComposerAttachmentsRow.label(kind: .video, name: nil, index: 0, count: 3, isLoading: true) == "Loading video 1 of 3")
        #expect(ComposerAttachmentsRow.label(kind: nil, name: nil, index: 1, count: 3, isLoading: true) == "Loading file 2 of 3", "a file from Files is unknown until it loads")
        #expect(ComposerAttachmentsRow.label(kind: .audio, name: nil, index: 2, count: 3, isLoading: true) == "Loading file 3 of 3")
    }

    @Test func aVideoAnAudioAndAFileAreToldApartByTheirNames() {
        #expect(ComposerAttachmentsRow.label(kind: .video, name: "Sample video.mp4", index: 0, count: 3, isLoading: false) == "Video 1 of 3, Sample video.mp4")
        #expect(ComposerAttachmentsRow.label(kind: .audio, name: "Sample audio.wav", index: 1, count: 3, isLoading: false) == "Audio 2 of 3, Sample audio.wav")
        #expect(ComposerAttachmentsRow.label(kind: .file, name: "Sample document.pdf", index: 2, count: 3, isLoading: false) == "File 3 of 3, Sample document.pdf")
    }

    @Test func theKindFollowsTheFileRecordsType() {
        #expect(AttachmentKind(contentType: "image/png") == .image)
        #expect(AttachmentKind(contentType: "video/mp4") == .video)
        #expect(AttachmentKind(contentType: "video/mpeg") == .video)
        #expect(AttachmentKind(contentType: "audio/wav") == .audio)
        #expect(AttachmentKind(contentType: "application/pdf") == .file)
        #expect(AttachmentKind(contentType: "text/plain") == .file)
    }
}
