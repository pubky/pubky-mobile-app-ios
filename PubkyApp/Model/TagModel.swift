import Foundation
import Observation

/// The viewer's tags on posts and profiles, layered over what Nexus reports: an optimistic
/// override per `(uri, label)` while a write is in flight or until Nexus catches up, rolled back on
/// failure. Lives in the environment so every chip agrees.
@MainActor
@Observable
final class TagModel {
    struct Key: Hashable, Sendable {
        let uri: String
        let label: String
    }

    /// `true`: the viewer has this tag on the target; `false`: they removed it.
    private(set) var overrides: [Key: Bool] = [:]
    private(set) var pending: Set<Key> = []
    private(set) var lastError: SocialWriteError?

    private let service: SocialWriteService
    private let repository: NexusRepository
    let pubky: String

    init(service: SocialWriteService, repository: NexusRepository) {
        self.service = service
        self.repository = repository
        self.pubky = service.pubky
    }

    /// Nexus's tag list with the viewer's local writes applied: relationship and tagger count
    /// adjusted, and labels the viewer just added appended as new chips.
    func tags(for uri: String, nexus: [NexusTag]) -> [NexusTag] {
        var result = nexus.map { tag -> NexusTag in
            let current = tag.isTagged(by: pubky)
            guard let mine = overrides[Key(uri: uri, label: tag.label)], mine != current else { return tag }
            let taggers = mine ? tag.taggers + [pubky] : tag.taggers.filter { $0 != pubky }
            return NexusTag(label: tag.label, taggers: taggers, taggersCount: max(0, tag.taggersCount + (mine ? 1 : -1)), relationship: mine)
        }
        let known = Set(nexus.map(\.label))
        for (key, mine) in overrides where key.uri == uri && mine && !known.contains(key.label) {
            result.append(NexusTag(label: key.label, taggers: [pubky], taggersCount: 1, relationship: true))
        }
        return result
    }

    func isPending(uri: String, label: String) -> Bool { pending.contains(Key(uri: uri, label: label)) }

    /// The models of a post card's expanded tags, read as this viewer.
    func postTagsPanel(author: String, id: String) -> PostTagsPanelModel {
        PostTagsPanelModel(
            tags: ProfileTagsModel(repository: repository, postAuthor: author, postID: id, viewer: pubky),
            taggers: TaggersModel(repository: repository, viewer: pubky),
            endpoints: repository.endpoints
        )
    }

    /// Labels a publish has written on `uri` (for a plain repost, the reposted post): shown there at once, as the
    /// web's `TagApplication.commitCreate` writes each tag locally first. Nothing is sent.
    func showWritten(_ labels: [String], on uri: String) {
        for label in labels { overrides[Key(uri: uri, label: label)] = true }
    }

    /// Adds the viewer's tag when they don't have it, removes it when they do.
    func toggle(uri: String, label: String, nexusRelationship: Bool) async {
        let key = Key(uri: uri, label: label)
        guard !pending.contains(key) else { return }
        let had = overrides[key] ?? nexusRelationship
        _ = await write(key, tagged: !had, previous: had, nexus: nexusRelationship)
    }

    /// Adds a new label typed by the viewer. Returns the label specs stored (sanitized), or nil when specs
    /// rejected it or the homeserver refused the write. The outcome is this write's own: `lastError` is shared by
    /// every write and another one may have set it meanwhile.
    func add(uri: String, rawLabel: String) async -> String? {
        guard let label = SocialWriteService.sanitizedLabel(rawLabel), !label.isEmpty else {
            lastError = .invalid("label")
            return nil
        }
        let key = Key(uri: uri, label: label)
        guard !pending.contains(key), overrides[key] != true else { return label }
        return await write(key, tagged: true, previous: overrides[key] ?? false, nexus: false) ? label : nil
    }

    /// Whether the homeserver accepted the write; on a refusal the override is rolled back and `lastError` set.
    private func write(_ key: Key, tagged: Bool, previous: Bool, nexus: Bool) async -> Bool {
        lastError = nil
        pending.insert(key)
        overrides[key] = tagged
        defer { pending.remove(key) }
        do {
            if tagged {
                try await service.tag(uri: key.uri, label: key.label)
            } else {
                try await service.untag(uri: key.uri, label: key.label)
            }
            await invalidate(key.uri)
            return true
        } catch {
            overrides[key] = previous == nexus ? nil : previous
            lastError = error
            return false
        }
    }

    /// The target's cached view carries its tags; drop it so the next open refetches.
    private func invalidate(_ uri: String) async {
        let ids = NexusRepository.compositeIDs(fromPostURIs: [uri])
        if let id = ids.first {
            await repository.cache.remove(key: NexusRepository.Key.post(id, viewer: pubky))
        } else if let owner = uri.dropFirst("pubky://".count).split(separator: "/").first {
            await repository.cache.remove(key: NexusRepository.Key.userView(String(owner), viewer: pubky))
        }
    }

    func dismissError() { lastError = nil }
}
