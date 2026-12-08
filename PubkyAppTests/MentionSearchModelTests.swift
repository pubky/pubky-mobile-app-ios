import Foundation
import os
import Testing
@testable import PubkyApp

/// A Nexus stand-in for mention searches: `by_name` and `by_id` answer from the closures, `by_ids`
/// echoes every requested id as a user named `User <first 5 chars>`, everything else is a 404.
private func searchResponder(
    names: @escaping @Sendable (String) -> [String] = { _ in [] },
    ids: @escaping @Sendable (String) -> [String] = { _ in [] }
) -> @Sendable (URLRequest) -> FakeHTTPClient.Response {
    { request in
        guard let url = request.url, let components = URLComponents(url: url, resolvingAgainstBaseURL: false) else {
            return .http(status: 404, body: Data())
        }
        let segments = components.percentEncodedPath.split(separator: "/").map(String.init)
        let last = segments.last?.removingPercentEncoding ?? ""
        if segments.suffix(2).first == "by_name", segments.contains("search") {
            return .http(status: 200, body: NexusFixtures.data(names(last)))
        }
        if segments.suffix(2).first == "by_id", segments.contains("search") {
            return .http(status: 200, body: NexusFixtures.data(ids(last)))
        }
        if components.path.hasSuffix("/v1/stream/users/by_ids") {
            let body = request.httpBody.flatMap { try? JSONSerialization.jsonObject(with: $0) as? [String: Any] }
            let requested = body?["user_ids"] as? [String] ?? []
            return .http(status: 200, body: NexusFixtures.data(requested.map { NexusFixtures.userJSON(id: $0, name: "User \($0.prefix(5))") }))
        }
        return .http(status: 404, body: Data())
    }
}

/// An `HTTPClient` that holds every search request until the test answers it, so responses can
/// arrive in any order. `by_ids` answers at once like `searchResponder`. Ignores cancellation on
/// purpose: the model must drop a late answer even when nothing stops the request.
private final class GatedHTTPClient: HTTPClient {
    struct Pending {
        let path: String
        let continuation: CheckedContinuation<(Data, HTTPURLResponse), Error>
    }

    private struct Started {
        var paths: [String] = []
        var waiters: [(count: Int, continuation: CheckedContinuation<Void, Never>)] = []
    }

    private let state = OSAllocatedUnfairLock(initialState: [Pending]())
    private let started = OSAllocatedUnfairLock(initialState: Started())

    func data(for request: URLRequest) async throws -> (Data, HTTPURLResponse) {
        guard let url = request.url else { throw URLError(.badURL) }
        if url.path.hasSuffix("/v1/stream/users/by_ids") {
            let body = request.httpBody.flatMap { try? JSONSerialization.jsonObject(with: $0) as? [String: Any] }
            let requested = body?["user_ids"] as? [String] ?? []
            return (NexusFixtures.data(requested.map { NexusFixtures.userJSON(id: $0, name: "User \($0.prefix(5))") }), Self.ok(url))
        }
        let ready = started.withLock { started -> [CheckedContinuation<Void, Never>] in
            started.paths.append(url.path)
            let reached = started.waiters.filter { $0.count <= started.paths.count }
            started.waiters.removeAll { $0.count <= started.paths.count }
            return reached.map(\.continuation)
        }
        ready.forEach { $0.resume() }
        return try await withCheckedThrowingContinuation { continuation in
            state.withLock { $0.append(Pending(path: url.path, continuation: continuation)) }
        }
    }

    var startedPaths: [String] { started.withLock { $0.paths } }

    /// Suspends until `count` search requests have reached the client; no polling. A test that never gets there is
    /// stopped by its time limit.
    func waitUntilStarted(_ count: Int) async {
        await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
            let reached = started.withLock { started -> Bool in
                if started.paths.count >= count { return true }
                started.waiters.append((count, continuation))
                return false
            }
            if reached { continuation.resume() }
        }
    }

    /// Answers the oldest held request whose path ends with `suffix`.
    @discardableResult
    func answer(pathSuffix suffix: String, ids: [String]) -> Bool {
        let pending = state.withLock { held -> Pending? in
            guard let index = held.firstIndex(where: { $0.path.hasSuffix(suffix) }) else { return nil }
            return held.remove(at: index)
        }
        guard let pending, let url = URL(string: "https://nexus.pubky.app" + pending.path) else { return false }
        pending.continuation.resume(returning: (NexusFixtures.data(ids), Self.ok(url)))
        return true
    }

    private static func ok(_ url: URL) -> HTTPURLResponse {
        HTTPURLResponse(url: url, statusCode: 200, httpVersion: nil, headerFields: nil) ?? HTTPURLResponse()
    }
}

@MainActor
private func makeModel(_ http: some HTTPClient, debounce: Duration = .zero, sleep: @escaping DebounceSleep = systemSleep) -> MentionSearchModel {
    let repository = NexusRepository(client: NexusClient(http: http), endpoints: NexusEndpoints(configuration: .production), cache: .inMemoryOnly())
    return MentionSearchModel(repository: repository, viewer: SDKFixtures.pubky, debounce: debounce, sleep: sleep)
}

private func searchPaths(_ http: FakeHTTPClient) -> [String] {
    http.requests.compactMap { $0.url?.path }.filter { $0.contains("/v1/search/users/") }
}

/// A 52-character id made of one letter: 0 is `aaaa…`, 1 is `bbbb…`.
private func fakeID(_ index: Int) -> String {
    String(repeating: String(UnicodeScalar(UInt8(97 + index))), count: 52)
}

private let idA = fakeID(0)
private let idB = fakeID(1)
private let idC = fakeID(2)

@MainActor
struct MentionSearchModelTests {
    @Test func aNameQuerySearchesByNameAndHydratesTheUsers() async {
        let http = FakeHTTPClient(searchResponder(names: { $0 == "john" ? [idA, idB] : [] }))
        let model = makeModel(http)
        model.update(text: "Hello @john", caret: 11)
        #expect(model.query?.kind == .name("john"))
        #expect(model.isSearching)
        await model.awaitIdle()
        #expect(!model.isSearching)
        #expect(model.suggestions.map(\.id) == [idA, idB])
        #expect(model.suggestions.map(\.name) == ["User aaaaa", "User bbbbb"])
        #expect(searchPaths(http) == ["/v1/search/users/by_name/john"])
    }

    @Test func anIDQuerySearchesByID() async {
        let http = FakeHTTPClient(searchResponder(ids: { $0 == "abc" ? [idA] : [] }))
        let model = makeModel(http)
        model.update(text: "Hello pubkyabc", caret: 14)
        #expect(model.query?.kind == .id("abc"))
        await model.awaitIdle()
        #expect(!model.isSearching)
        #expect(model.suggestions.map(\.id) == [idA])
        #expect(searchPaths(http) == ["/v1/search/users/by_id/abc"])

        model.update(text: "Hello pk:abd", caret: 12)
        await model.awaitIdle()
        #expect(!model.isSearching)
        #expect(searchPaths(http).last == "/v1/search/users/by_id/abd", "the legacy pk: prefix searches by id too")
    }

    @Test func aTailThatIsBothANameAndAnIDSearchesBothAndMergesInOrder() async {
        let http = FakeHTTPClient(searchResponder(
            names: { _ in [idA, idB] },
            ids: { _ in [idB, idC] }
        ))
        let model = makeModel(http)
        model.update(text: "Hello @john pubkyabc", caret: 20)
        await model.awaitIdle()
        #expect(!model.isSearching)
        #expect(Set(searchPaths(http)) == ["/v1/search/users/by_name/john pubkyabc", "/v1/search/users/by_id/abc"])
        #expect(model.suggestions.map(\.id) == [idA, idB, idC], "name ids first, duplicates dropped")
    }

    @Test func multiwordNamesGoOutAsOnePercentEncodedSegment() async {
        let http = FakeHTTPClient(searchResponder(names: { _ in [idA] }))
        let model = makeModel(http)
        model.update(text: "Hi @John Carvalho", caret: 17)
        await model.awaitIdle()
        #expect(!model.isSearching)
        #expect(http.requests.compactMap(\.url?.absoluteString).first == "https://nexus.pubky.app/v1/search/users/by_name/John%20Carvalho?limit=10")
    }

    @Test func mergedResultsAreLimitedToTen() async {
        let names = (0..<8).map(fakeID)
        let ids = (4..<12).map(fakeID)
        let http = FakeHTTPClient(searchResponder(names: { _ in names }, ids: { _ in ids }))
        let model = makeModel(http)
        model.update(text: "@joe pubkyabc", caret: 13)
        await model.awaitIdle()
        #expect(!model.isSearching)
        #expect(model.suggestions.map(\.id) == (0..<10).map(fakeID))
        #expect(model.suggestions.count == MentionRules.userLimit)
    }

    @Test func theViewerCanBeMentioned() async {
        let http = FakeHTTPClient(searchResponder(names: { _ in [SDKFixtures.pubky] }))
        let model = makeModel(http)
        model.update(text: "@sat", caret: 4)
        await model.awaitIdle()
        #expect(!model.isSearching)
        #expect(model.suggestions.map(\.id) == [SDKFixtures.pubky], "the web does not filter the viewer out")
    }

    @Test func noQueryClearsAtOnceAndSearchesNothing() async {
        let http = FakeHTTPClient(searchResponder(names: { _ in [idA] }))
        let model = makeModel(http)
        model.update(text: "@john", caret: 5)
        await model.awaitIdle()
        #expect(!model.isSearching)
        #expect(!model.suggestions.isEmpty)

        model.update(text: "@john, ", caret: 7)
        #expect(model.query == nil)
        #expect(model.suggestions.isEmpty, "no waiting for a debounce")
        #expect(!model.isSearching)

        model.update(text: "no mention", caret: 10)
        await model.awaitIdle()
        #expect(searchPaths(http).count == 1)
    }

    @Test func aTooShortQueryDoesNotSearch() async {
        let http = FakeHTTPClient(searchResponder(names: { _ in [idA] }))
        let model = makeModel(http)
        model.update(text: "Hello @j", caret: 8)
        #expect(model.query == nil)
        await model.awaitIdle()
        #expect(http.requests.isEmpty)
    }

    @Test func theQueryFollowsTheCaretMidText() async {
        let http = FakeHTTPClient(searchResponder(names: { _ in [idA] }))
        let model = makeModel(http)
        model.update(text: "Hello @john world", caret: 9)
        #expect(model.query == MentionQuery(kind: .name("jo"), range: NSRange(location: 6, length: 3)))
        await model.awaitIdle()
        #expect(!model.isSearching)
        #expect(searchPaths(http) == ["/v1/search/users/by_name/jo"])
    }

    // MARK: Debounce and staleness

    @Test(.timeLimit(.minutes(1))) func debounceCoalescesRapidUpdatesIntoOneSearch() async {
        let http = FakeHTTPClient(searchResponder(names: { _ in [idA] }))
        let sleeper = ManualSleeper()
        let model = makeModel(http, debounce: .milliseconds(120), sleep: sleeper.sleep)
        for text in ["@jo", "@joh", "@john", "@john "] {
            model.update(text: text, caret: text.utf16.count)
        }
        await sleeper.waitUntilRequested(4)
        #expect(sleeper.requested == Array(repeating: .milliseconds(120), count: 4))
        #expect(sleeper.waiting == 1, "each update replaced the wait of the one before")
        #expect(model.isSearching)
        #expect(http.requests.isEmpty, "still inside the debounce window")

        sleeper.fire()
        await model.awaitIdle()
        #expect(!model.isSearching)
        #expect(searchPaths(http) == ["/v1/search/users/by_name/john"], "one search, for the last input")
    }

    @Test(.timeLimit(.minutes(1))) func repeatingTheSameInputDoesNotRestartTheDebounce() async {
        let http = FakeHTTPClient(searchResponder(names: { _ in [idA] }))
        let sleeper = ManualSleeper()
        let model = makeModel(http, debounce: .milliseconds(300), sleep: sleeper.sleep)
        model.update(text: "@john", caret: 5)
        let scheduled = model.inFlightSearch
        model.update(text: "@john", caret: 5)
        #expect(model.inFlightSearch == scheduled, "the repeat left the scheduled search alone instead of replacing it")

        await sleeper.waitUntilRequested(1)
        sleeper.fire()
        await model.awaitIdle()
        #expect(sleeper.requested == [.milliseconds(300)], "one wait, started by the first update")
        #expect(searchPaths(http) == ["/v1/search/users/by_name/john"])
        #expect(!model.isSearching)
    }

    @Test(.timeLimit(.minutes(1))) func aStaleResponseIsDropped() async {
        let http = GatedHTTPClient()
        let model = makeModel(http)
        model.update(text: "@ab", caret: 3)
        let older = model.inFlightSearch
        await http.waitUntilStarted(1)
        model.update(text: "@abc", caret: 4)
        await http.waitUntilStarted(2)
        #expect(http.startedPaths == ["/v1/search/users/by_name/ab", "/v1/search/users/by_name/abc"])

        // The newer search answers first, then the older one arrives late.
        http.answer(pathSuffix: "/by_name/abc", ids: [idB])
        await model.awaitIdle()
        #expect(!model.isSearching)
        #expect(model.suggestions.map(\.id) == [idB])
        http.answer(pathSuffix: "/by_name/ab", ids: [idA])
        await older?.value
        #expect(model.suggestions.map(\.id) == [idB], "the late answer for older input changes nothing")
        #expect(model.query?.kind == .name("abc"))
    }

    @Test(.timeLimit(.minutes(1))) func aResponseForInputThatNoLongerHasAQueryIsDropped() async {
        let http = GatedHTTPClient()
        let model = makeModel(http)
        model.update(text: "@abc", caret: 4)
        let search = model.inFlightSearch
        await http.waitUntilStarted(1)
        model.update(text: "@abc, ", caret: 6)
        http.answer(pathSuffix: "/by_name/abc", ids: [idA])
        await search?.value
        #expect(model.suggestions.isEmpty)
        #expect(!model.isSearching)
    }

    @Test(.timeLimit(.minutes(1))) func suggestionsStayUntilTheNextResultsReplaceThem() async {
        let http = GatedHTTPClient()
        let model = makeModel(http)
        model.update(text: "@ab", caret: 3)
        await http.waitUntilStarted(1)
        http.answer(pathSuffix: "/by_name/ab", ids: [idA])
        await model.awaitIdle()
        #expect(!model.isSearching)

        model.update(text: "@abc", caret: 4)
        #expect(model.isSearching)
        #expect(model.suggestions.map(\.id) == [idA], "no flicker while the next query is in flight")
        await http.waitUntilStarted(2)
        http.answer(pathSuffix: "/by_name/abc", ids: [idB])
        await model.awaitIdle()
        #expect(!model.isSearching)
        #expect(model.suggestions.map(\.id) == [idB])
    }

    // MARK: Empty prefixes

    @Test func aPrefixThatReturnedNothingSkipsTheNameSearchWhileTypingOn() async {
        let http = FakeHTTPClient(searchResponder(names: { _ in [] }))
        let model = makeModel(http)
        model.update(text: "@zz", caret: 3)
        await model.awaitIdle()
        #expect(!model.isSearching)
        #expect(searchPaths(http) == ["/v1/search/users/by_name/zz"])

        model.update(text: "@zzz", caret: 4)
        await model.awaitIdle()
        #expect(!model.isSearching)
        model.update(text: "@zzzy", caret: 5)
        await model.awaitIdle()
        #expect(!model.isSearching)
        #expect(searchPaths(http).count == 1, "extending an empty prefix asks nothing")
        #expect(model.suggestions.isEmpty)
        #expect(model.query?.kind == .name("zzzy"))
    }

    @Test func backspacingOrStartingAnotherMentionSearchesAgain() async {
        let http = FakeHTTPClient(searchResponder(names: { _ in [] }))
        let model = makeModel(http)
        model.update(text: "@zz", caret: 3)
        await model.awaitIdle()
        #expect(!model.isSearching)
        model.update(text: "@zzz", caret: 4)
        await model.awaitIdle()
        #expect(!model.isSearching)
        #expect(searchPaths(http).count == 1)

        model.update(text: "@zz", caret: 3)
        await model.awaitIdle()
        #expect(!model.isSearching)
        #expect(searchPaths(http).count == 2, "backspace resumes lookups")

        model.update(text: "@zz @zz", caret: 7)
        await model.awaitIdle()
        #expect(!model.isSearching)
        #expect(searchPaths(http).count == 3, "a new @ is a new attempt")
    }

    @Test func aUnicodeExtensionCanLeaveTheEmptyInterval() async {
        let http = FakeHTTPClient(searchResponder(names: { $0 == "rocket🚀" ? [idA] : [] }))
        let model = makeModel(http)
        model.update(text: "@rocket", caret: 7)
        await model.awaitIdle()
        #expect(!model.isSearching)
        model.update(text: "@rocket🚀", caret: 9)
        await model.awaitIdle()
        #expect(!model.isSearching)
        #expect(searchPaths(http).count == 2, "the name search runs again")
        #expect(model.suggestions.map(\.id) == [idA])
    }

    @Test func theEmptyPrefixSkipStillSearchesByID() async {
        let http = FakeHTTPClient(searchResponder(names: { _ in [] }, ids: { _ in [idA] }))
        let model = makeModel(http)
        model.update(text: "@pubk", caret: 5)
        await model.awaitIdle()
        #expect(!model.isSearching)
        model.update(text: "@pubky", caret: 6)
        await model.awaitIdle()
        #expect(!model.isSearching)
        model.update(text: "@pubkyabc", caret: 9)
        await model.awaitIdle()
        #expect(!model.isSearching)
        let paths = searchPaths(http)
        #expect(paths.filter { $0.contains("by_name") }.count == 1, "only `pubk` searched by name; `pubky` and `pubkyabc` extend it")
        #expect(paths.last == "/v1/search/users/by_id/abc")
        #expect(model.suggestions.map(\.id) == [idA])
    }

    // MARK: Errors

    @Test func errorsGiveNoSuggestionsAndNoError() async {
        let model = makeModel(FakeHTTPClient { _ in .failure })
        model.update(text: "@john", caret: 5)
        await model.awaitIdle()
        #expect(!model.isSearching)
        #expect(model.suggestions.isEmpty)
        #expect(model.query?.kind == .name("john"))
    }

    @Test func aFailingNameSearchStillShowsTheIDResults() async {
        let http = FakeHTTPClient { request in
            let path = request.url?.path ?? ""
            if path.contains("/by_name/") { return .failure }
            return searchResponder(ids: { _ in [idA] })(request)
        }
        let model = makeModel(http)
        model.update(text: "@john pubkyabc", caret: 14)
        await model.awaitIdle()
        #expect(!model.isSearching)
        #expect(model.suggestions.map(\.id) == [idA])
    }

    @Test func aFailedNameSearchDoesNotCountAsEmpty() async {
        let failures = OSAllocatedUnfairLock(initialState: 1)
        let http = FakeHTTPClient { request in
            let isNameSearch = request.url?.path.contains("/by_name/") == true
            let shouldFail = isNameSearch && failures.withLock { remaining -> Bool in
                defer { remaining = max(0, remaining - 1) }
                return remaining > 0
            }
            return shouldFail ? .failure : searchResponder(names: { _ in [idA] })(request)
        }
        let model = makeModel(http)
        model.update(text: "@jo", caret: 3)
        await model.awaitIdle()
        #expect(!model.isSearching)
        #expect(model.suggestions.isEmpty)
        model.update(text: "@joh", caret: 4)
        await model.awaitIdle()
        #expect(!model.isSearching)
        #expect(model.suggestions.map(\.id) == [idA], "the failed attempt did not block the longer prefix")
    }

    // MARK: Select and dismiss

    @Test func selectWritesTheMentionAndClears() async throws {
        let http = FakeHTTPClient(searchResponder(names: { _ in [idA] }))
        let model = makeModel(http)
        let text = "Hello @jo world"
        model.update(text: text, caret: 9)
        await model.awaitIdle()
        #expect(!model.isSearching)
        let user = try #require(model.suggestions.first)

        let result = model.select(user, in: text, caret: 9)
        #expect(result.text == "Hello pubky\(idA)  world")
        #expect(result.caret == "Hello pubky\(idA) ".utf16.count)
        #expect(model.query == nil)
        #expect(model.suggestions.isEmpty)
        #expect(!model.isSearching)

        // The composer feeds the new text back; there is nothing to search for.
        model.update(text: result.text, caret: result.caret)
        await model.awaitIdle()
        #expect(model.query == nil)
        #expect(searchPaths(http).count == 1)
    }

    @Test(.timeLimit(.minutes(1))) func selectDropsASearchStillInFlight() async {
        let http = GatedHTTPClient()
        let model = makeModel(http)
        model.update(text: "@ab", caret: 3)
        let search = model.inFlightSearch
        await http.waitUntilStarted(1)
        let user = NexusUserDetails(id: idA, name: "A", bio: "", image: nil, links: nil, status: nil, indexedAt: 1)
        let result = model.select(user, in: "@ab", caret: 3)
        #expect(result.text == "pubky\(idA) ")
        http.answer(pathSuffix: "/by_name/ab", ids: [idB])
        await search?.value
        #expect(model.suggestions.isEmpty, "the answer for the mention that was just completed is dropped")
    }

    @Test func selectRecomputesTheRangeFromTheTextItIsGiven() {
        let model = makeModel(FakeHTTPClient { _ in .failure })
        let user = NexusUserDetails(id: idA, name: "A", bio: "", image: nil, links: nil, status: nil, indexedAt: 1)
        model.update(text: "Hello @jo", caret: 9)
        // A newer edit the model has not been told about yet: the tap wins with what the composer holds.
        let result = model.select(user, in: "Hello @john", caret: 11)
        #expect(result.text == "Hello pubky\(idA) ")
    }

    @Test func dismissClosesAndStaysClosedUntilTheInputChanges() async {
        let http = FakeHTTPClient(searchResponder(names: { _ in [idA] }))
        let model = makeModel(http)
        model.update(text: "@john", caret: 5)
        await model.awaitIdle()
        #expect(!model.isSearching)
        #expect(!model.suggestions.isEmpty)

        model.dismiss()
        #expect(model.query == nil)
        #expect(model.suggestions.isEmpty)
        #expect(!model.isSearching)

        model.update(text: "@john", caret: 5)
        await model.awaitIdle()
        #expect(model.query == nil, "the same input does not reopen it")
        #expect(searchPaths(http).count == 1)

        model.update(text: "@johnn", caret: 6)
        #expect(model.query?.kind == .name("johnn"))
        await model.awaitIdle()
        #expect(!model.suggestions.isEmpty)
    }
}
