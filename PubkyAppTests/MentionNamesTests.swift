import Foundation
import os
import Testing
@testable import PubkyApp

/// A 52-character pubky made of one letter: 0 is `aaaa…`, 1 is `bbbb…`.
private func fakePubky(_ index: Int) -> String {
    String(repeating: String(UnicodeScalar(UInt8(97 + index % 26))), count: 52)
}

/// 52 characters, distinct for every `index` below 26 * 26.
private func numberedPubky(_ index: Int) -> String {
    let letters = Array("abcdefghijklmnopqrstuvwxyz")
    return String(repeating: "x", count: 50) + String(letters[index / 26]) + String(letters[index % 26])
}

private let alice = fakePubky(0)
private let bob = fakePubky(1)

struct MentionMarkerTests {
    private func mentionRuns(_ text: AttributedString) -> [(text: String, pubky: String?, link: URL?)] {
        text.runs.compactMap { run in
            guard run.link != nil else { return nil }
            return (String(text[run.range].characters), run[MentionAttribute.self], run.link)
        }
    }

    @Test func mentionsCarryTheirPubky() {
        let parsed = PostContentParser.attributedString(for: "cc pubky\(alice) and pk:\(bob)")
        let runs = mentionRuns(parsed)
        #expect(runs.map(\.pubky) == [alice, bob])
        #expect(runs.map(\.text) == ["@" + alice.shortPubky, "@" + bob.shortPubky])
    }

    @Test func aProfileURLLooksLikeAMentionButIsNotOne() throws {
        let parsed = PostContentParser.attributedString(for: "see https://pubky.app/profile/\(alice)")
        let runs = mentionRuns(parsed)
        try #require(runs.count == 1)
        #expect(runs.first?.text == "@" + alice.shortPubky, "displayed exactly like a mention")
        #expect(runs.first?.pubky == nil)
        #expect(PostContentParser.mentionedPubkys(in: parsed).isEmpty)
    }

    @Test func aMarkdownLinkToAProfileIsNotAMention() {
        let parsed = PostContentParser.attributedString(for: "[my friend](https://pubky.app/profile/\(alice))")
        #expect(PostContentParser.mentionedPubkys(in: parsed).isEmpty)
        #expect(String(parsed.characters).contains("my friend"))
    }

    @Test func mentionedPubkysAreInOrderWithoutRepeats() {
        let parsed = PostContentParser.attributedString(for: "pubky\(bob) pubky\(alice) pk:\(bob)")
        #expect(PostContentParser.mentionedPubkys(in: parsed) == [bob, alice])
        #expect(PostContentParser.mentionedPubkys(in: PostContentParser.attributedString(for: "no one #here")).isEmpty)
    }

    @Test func knownNamesReplaceTheShortPubkyAndKeepTheLink() {
        let parsed = PostContentParser.attributedString(for: "hi pubky\(alice), pubky\(bob) and pubky\(alice) **again**")
        let named = PostContentParser.applyingMentionNames(parsed, [alice: "Alice"])
        #expect(String(named.characters) == "hi @Alice, @\(bob.shortPubky) and @Alice again")
        let runs = mentionRuns(named)
        #expect(runs.map(\.text) == ["@Alice", "@" + bob.shortPubky, "@Alice"])
        #expect(runs.map { $0.link.flatMap(PostLink.init(url:)) } == [.profile(pubky: alice), .profile(pubky: bob), .profile(pubky: alice)])
        #expect(runs.map(\.pubky) == [alice, bob, alice], "the marker stays, so a later name can still apply")
        let bold = named.runs.first { String(named[$0.range].characters) == "again" }
        #expect(bold?.inlinePresentationIntent == .stronglyEmphasized, "the rest of the text keeps its styling")
    }

    @Test func aProfileURLIsNeverRenamed() {
        let parsed = PostContentParser.attributedString(for: "https://pubky.app/profile/\(alice)")
        let named = PostContentParser.applyingMentionNames(parsed, [alice: "Alice"])
        #expect(String(named.characters) == "@" + alice.shortPubky)
    }

    @Test func namesAreInsertedVerbatim() {
        let parsed = PostContentParser.attributedString(for: "pubky\(alice)")
        let named = PostContentParser.applyingMentionNames(parsed, [alice: "**Al** #ice 🌴"])
        #expect(String(named.characters) == "@**Al** #ice 🌴")
        #expect(named.runs.count == 1, "one run: no markdown, no hashtag")
    }

    @Test func theCachedTextIsUnchangedButForTheMarker() {
        let content = "hey pubky\(alice) https://pubky.app/profile/\(bob)"
        #expect(String(PostRenderCache().attributedText(content).characters) == "hey @\(alice.shortPubky) @\(bob.shortPubky)")
    }
}

/// Nexus answering `users/by_ids` from a name table the test can change, recording every request's ids.
private final class NameServer: Sendable {
    private struct State {
        var names: [String: String] = [:]
        var calls: [[String]] = []
        var failing = false
    }

    private let state = OSAllocatedUnfairLock(initialState: State())
    let http: FakeHTTPClient

    init(_ names: [String: String]) {
        let state = self.state
        state.withLock { $0.names = names }
        http = FakeHTTPClient { request in
            guard request.url?.path.hasSuffix("/v1/stream/users/by_ids") == true else { return .http(status: 404, body: Data()) }
            let body = request.httpBody.flatMap { try? JSONSerialization.jsonObject(with: $0) as? [String: Any] }
            let requested = body?["user_ids"] as? [String] ?? []
            let (names, failing) = state.withLock { state in
                state.calls.append(requested)
                return (state.names, state.failing)
            }
            if failing { return .failure }
            let users = requested.compactMap { id in names[id].map { NexusFixtures.userJSON(id: id, name: $0) } }
            return .http(status: 200, body: NexusFixtures.data(users))
        }
    }

    var calls: [[String]] { state.withLock { $0.calls } }
    func set(_ pubky: String, _ name: String?) { state.withLock { $0.names[pubky] = name } }
    func fail(_ failing: Bool) { state.withLock { $0.failing = failing } }
}

/// One clock for the store and the repository's user cache, which both apply `NexusPolicy.userTTL`.
private final class TestClock: Sendable {
    private let start = (instant: ContinuousClock.now, date: Date())
    private let elapsed = OSAllocatedUnfairLock(initialState: Duration.zero)
    var now: ContinuousClock.Instant { start.instant + elapsed.withLock { $0 } }
    var date: Date { start.date.addingTimeInterval(TimeInterval(elapsed.withLock { $0 }.components.seconds)) }
    func advance(_ duration: Duration) { elapsed.withLock { $0 += duration } }
}

@MainActor
struct MentionNamesTests {
    private func makeStore(_ server: NameServer, clock: TestClock = TestClock(), viewer: String = SDKFixtures.pubky) -> MentionNames {
        let repository = NexusRepository(client: NexusClient(http: server.http), endpoints: NexusEndpoints(configuration: .production), cache: .inMemoryOnly(now: { clock.date }))
        return MentionNames(repository: repository, viewer: viewer, gather: .zero, sleep: { _ in }, now: { clock.now })
    }

    @Test func requestsInTheSameMomentShareOneCall() async {
        let server = NameServer([alice: "Alice", bob: "Bob"])
        let store = makeStore(server)
        store.request([alice])
        store.request([bob, alice])
        await store.awaitIdle()
        #expect(server.calls.count == 1)
        #expect(Set(server.calls.first ?? []) == [alice, bob])
        #expect(store.names == [alice: "Alice", bob: "Bob"])
    }

    @Test func aLookedUpPubkyIsNotAskedForAgainWithinTheTTL() async {
        let server = NameServer([alice: "Alice", bob: ""])
        let clock = TestClock()
        let store = makeStore(server, clock: clock)
        store.request([alice, bob])
        await store.awaitIdle()
        #expect(store.names == [alice: "Alice"], "a nameless profile has no entry")
        clock.advance(NexusPolicy.userTTL - .seconds(1))
        store.request([alice, bob])
        await store.awaitIdle()
        #expect(server.calls.count == 1, "named or not, both are settled")
    }

    @Test func afterTheTTLAPubkyIsAskedForAgainAndCanGainOrLoseItsName() async {
        let carol = fakePubky(2)
        let server = NameServer([alice: "Alice", bob: "Bob"])
        let clock = TestClock()
        let store = makeStore(server, clock: clock)
        store.request([alice, bob, carol])
        await store.awaitIdle()
        #expect(store.names == [alice: "Alice", bob: "Bob"])

        server.set(alice, "")
        server.set(bob, nil)
        server.set(carol, "Carol")
        clock.advance(NexusPolicy.userTTL + .seconds(1))
        store.request([alice, bob, carol])
        await store.awaitIdle()
        #expect(server.calls.count == 2)
        #expect(store.names == [carol: "Carol"], "nameless and missing users lose their names; one indexed since gains one")
    }

    @Test func aFailedLookupIsAskedForAgainNextTime() async {
        let server = NameServer([alice: "Alice"])
        server.fail(true)
        let store = makeStore(server)
        store.request([alice])
        await store.awaitIdle()
        #expect(store.names.isEmpty)
        server.fail(false)
        store.request([alice])
        await store.awaitIdle()
        #expect(server.calls.count == 2)
        #expect(store.names == [alice: "Alice"])
    }

    @Test func pubkysAskedForDuringALookupGoOutOnceAfterIt() async {
        let server = NameServer([alice: "Alice", bob: "Bob"])
        server.http.hold { $0.url?.path.hasSuffix("/v1/stream/users/by_ids") == true }
        let store = makeStore(server)
        store.request([alice])
        await server.http.waitUntilHeld(1)
        store.request([alice, bob])
        store.request([bob])
        server.http.releaseHeld()
        await store.awaitIdle()
        #expect(server.calls == [[alice], [bob]])
        #expect(store.names == [alice: "Alice", bob: "Bob"])
    }

    @Test func moreThanOneHundredPubkysGoOutInChunks() async {
        let pubkys = (0..<101).map(numberedPubky)
        let server = NameServer(Dictionary(uniqueKeysWithValues: pubkys.map { ($0, "User") }))
        let store = makeStore(server)
        store.request(pubkys)
        await store.awaitIdle()
        #expect(server.calls.map(\.count) == [100, 1])
        #expect(store.names.count == 101)
    }

    @Test func theViewersSavedNameWinsOverNexus() async {
        let viewer = fakePubky(3)
        let server = NameServer([viewer: "Old name"])
        let store = makeStore(server, viewer: viewer)
        store.request([viewer])
        await store.awaitIdle()
        #expect(store.names(localName: nil)[viewer] == "Old name")
        #expect(store.names(localName: "")[viewer] == "Old name")
        #expect(store.names(localName: "New name")[viewer] == "New name")
    }
}
