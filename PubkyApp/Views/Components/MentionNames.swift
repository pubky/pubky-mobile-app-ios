import Foundation
import Observation
import SwiftUI

/// The names of the users mentioned in post text, so a mention reads `@name` instead of the short pubky (web
/// `PostMentions`, which loads each mentioned profile). Post text asks for the pubkys it shows; the ones asked for in
/// the same moment go out together, through the cache-first `fetchUserDetails` (one `users/by_ids` call for the rest).
/// A looked-up pubky, named or not, is asked for again only after `NexusPolicy.userTTL`, the user cache's own rule, so
/// a profile indexed or renamed later catches up within a session.
@MainActor
@Observable
final class MentionNames {
    /// Pubky → name, for the looked-up users that have one.
    private(set) var names: [String: String] = [:]

    /// Nexus rejects a `users/by_ids` request with more ids (web `NEXUS_USERS_BY_IDS_MAX_IDS`).
    static let batchLimit = 100

    @ObservationIgnored private let repository: NexusRepository
    @ObservationIgnored private let viewer: String
    @ObservationIgnored private let gather: Duration
    @ObservationIgnored private let sleep: DebounceSleep
    @ObservationIgnored private let now: @Sendable () -> ContinuousClock.Instant
    /// When each pubky was looked up, or asked for while its lookup is pending: not asked for again until the TTL.
    @ObservationIgnored private var settled: [String: ContinuousClock.Instant] = [:]
    @ObservationIgnored private var pending: [String] = []
    @ObservationIgnored private var flushTask: Task<Void, Never>?

    /// `gather`: how long a lookup waits for the rest of the screen's mentions to be asked for, so they share a call.
    init(
        repository: NexusRepository,
        viewer: String,
        gather: Duration = .milliseconds(50),
        sleep: @escaping DebounceSleep = systemSleep,
        now: @escaping @Sendable () -> ContinuousClock.Instant = { .now }
    ) {
        self.repository = repository
        self.viewer = viewer
        self.gather = gather
        self.sleep = sleep
        self.now = now
    }

    /// Looks up the names of `pubkys` that were not looked up within the TTL and are not pending already.
    func request(_ pubkys: some Sequence<String>) {
        let current = now()
        for pubky in pubkys {
            if let at = settled[pubky], at.duration(to: current) < NexusPolicy.userTTL { continue }
            settled[pubky] = current
            pending.append(pubky)
        }
        guard !pending.isEmpty, flushTask == nil else { return }
        flushTask = Task { await flush() }
    }

    /// Returns once every pending lookup has finished (at once when there is none).
    func awaitIdle() async {
        await flushTask?.value
    }

    /// `names` with the viewer's own saved name (`LocalProfileModel`), which Nexus may not have indexed yet, so a
    /// self-mention reads like the rest of the app.
    func names(localName: String?) -> [String: String] {
        guard let localName, !localName.isEmpty else { return names }
        var names = names
        names[viewer] = localName
        return names
    }

    /// `text` with the names of its mentions; `text` itself when it mentions nobody or there is no store (previews).
    static func display(_ text: AttributedString, mentioned: [String], store: MentionNames?, localProfile: LocalProfileModel?) -> AttributedString {
        guard !mentioned.isEmpty, let store else { return text }
        return PostContentParser.applyingMentionNames(text, store.names(localName: localProfile?.entry?.name))
    }

    /// Lookups asked for while one is running go out after it, so none is dropped or sent twice.
    private func flush() async {
        try? await sleep(gather)
        while !pending.isEmpty {
            let batch = pending
            pending = []
            for start in stride(from: 0, to: batch.count, by: Self.batchLimit) {
                await lookUp(Array(batch[start..<min(start + Self.batchLimit, batch.count)]))
            }
        }
        flushTask = nil
    }

    /// Every pubky asked for gets the answer's name or, nameless or not returned, loses the one it had (the web falls
    /// back to the pubky then). A failed call forgets them, so the next time they are shown asks again.
    private func lookUp(_ pubkys: [String]) async {
        do {
            let found = try await repository.fetchUserDetails(pubkys, viewer: viewer)
            let current = now()
            var updated = names
            for pubky in pubkys {
                settled[pubky] = current
                if let name = found[pubky]?.name, !name.isEmpty {
                    updated[pubky] = name
                } else {
                    updated[pubky] = nil
                }
            }
            if updated != names { names = updated }
        } catch {
            for pubky in pubkys { settled[pubky] = nil }
        }
    }
}

extension EnvironmentValues {
    /// Installed by `MainView`; `nil` (previews, tests) shows every mention as its short pubky.
    @Entry var mentionNames: MentionNames? = nil
}
