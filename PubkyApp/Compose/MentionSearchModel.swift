import Foundation
import Observation

/// Mention autocomplete state for one composer (web `useMentionAutocomplete`): watches the text
/// and caret, searches Nexus for the mention being typed and publishes the suggestions.
///
/// The composer calls `update(text:caret:)` on every text or selection change. Suggestions stay
/// until the next results replace them (no flicker while typing), and clear at once when the caret
/// leaves a mention. Errors show no suggestions and no message, like the web.
@MainActor
@Observable
final class MentionSearchModel {
    /// The mention at the caret, or nil when there is none worth searching for.
    private(set) var query: MentionQuery?
    private(set) var suggestions: [NexusUserDetails] = []
    /// True from the input change until its results (or an error) arrive, debounce included.
    private(set) var isSearching = false

    @ObservationIgnored private let repository: NexusRepository
    @ObservationIgnored private let viewer: String
    @ObservationIgnored private let debounce: Duration
    @ObservationIgnored private let sleep: DebounceSleep
    /// Web `requestIdRef`: bumped on every input change and every close, so a response for
    /// anything but the newest input is dropped.
    @ObservationIgnored private var generation = 0
    @ObservationIgnored private var searchTask: Task<Void, Never>?
    /// Web `emptyNameQueryRef`: the name prefix that last returned nothing while it was being
    /// extended, so longer prefixes skip the name search.
    @ObservationIgnored private var emptyNameQuery: String?
    @ObservationIgnored private var previousInput: (text: String, caret: Int)?

    init(repository: NexusRepository, viewer: String, debounce: Duration = MentionRules.debounce, sleep: @escaping DebounceSleep = systemSleep) {
        self.repository = repository
        self.viewer = viewer
        self.debounce = debounce
        self.sleep = sleep
    }

    /// The search the newest input scheduled, for tests to wait for: one that must not change anything is awaited
    /// instead of being given time to.
    var inFlightSearch: Task<Void, Never>? { searchTask }

    /// Returns once the newest input's search has finished (at once when there is none).
    func awaitIdle() async {
        await searchTask?.value
    }

    /// Call on every text or selection change. Repeating the previous input is a no-op, so a text
    /// change and its selection change arriving separately search once.
    func update(text: String, caret: Int) {
        let caret = max(0, min(caret, text.utf16.count))
        if let previousInput, previousInput.caret == caret, previousInput.text.utf16.elementsEqual(text.utf16) { return }

        generation += 1
        // Backspacing, replacing text, moving the caret or starting another mention resumes
        // lookups; only typing on at the same `@` keeps the empty-prefix skip.
        let continuesAttempt = previousInput.map { MentionRules.continuesAttempt(from: $0, to: (text, caret)) } ?? false
        if !continuesAttempt { emptyNameQuery = nil }
        previousInput = (text, caret)
        searchTask?.cancel()
        searchTask = nil

        guard let next = MentionRules.query(in: text, caret: caret) else {
            query = nil
            suggestions = []
            isSearching = false
            return
        }
        if query != next { query = next }
        isSearching = true
        let generation = generation
        searchTask = Task { [debounce, sleep] in
            try? await sleep(debounce)
            guard !Task.isCancelled else { return }
            await search(next, generation: generation)
        }
    }

    /// Writes `user` over the mention at the caret (`pubky<id> `) and closes the list. Returns the
    /// new text and the caret just after the mention for the composer to apply. The range comes
    /// from `text` and `caret` as given, not from `query`, so a tap that lands while a newer edit
    /// is still debouncing still writes over the right characters.
    func select(_ user: NexusUserDetails, in text: String, caret: Int) -> (text: String, caret: Int) {
        let result = MentionRules.complete(userID: user.id, in: text, caret: caret)
        dismiss()
        return result
    }

    /// Closes the list and forgets in-flight searches. The next input change reopens it.
    func dismiss() {
        generation += 1
        searchTask?.cancel()
        searchTask = nil
        emptyNameQuery = nil
        query = nil
        suggestions = []
        isSearching = false
    }

    // MARK: Search

    private func search(_ query: MentionQuery, generation: Int) async {
        async let byName = nameIDs(for: query.nameQuery, generation: generation)
        async let byID = idIDs(for: query.idQuery)
        let found = await byName + byID
        guard generation == self.generation else { return }

        // Web `Array.from(new Set(results.flat())).slice(0, MENTION_USER_LIMIT)`.
        var seen = Set<String>()
        let ids = Array(found.filter { seen.insert($0).inserted }.prefix(MentionRules.userLimit))
        let users = ids.isEmpty ? [] : ((try? await repository.userDetails(ordered: ids, viewer: viewer)) ?? [])
        guard generation == self.generation, !Task.isCancelled else { return }

        suggestions = users
        isSearching = false
    }

    private func nameIDs(for prefix: String?, generation: Int) async -> [String] {
        guard let prefix else { return [] }
        if let emptyNameQuery, MentionRules.isNameQueryWithinEmptyPrefix(prefix, emptyQuery: emptyNameQuery) { return [] }
        guard let ids = try? await repository.searchUserIDs(prefix: prefix, limit: MentionRules.userLimit) else { return [] }
        // A response for older input must not suppress the newer attempt.
        if generation == self.generation { emptyNameQuery = ids.isEmpty ? prefix : nil }
        return ids
    }

    private func idIDs(for prefix: String?) async -> [String] {
        guard let prefix else { return [] }
        return (try? await repository.searchUserIDs(byID: prefix, limit: MentionRules.userLimit)) ?? []
    }
}
