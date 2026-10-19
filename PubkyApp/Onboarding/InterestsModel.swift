import Foundation
import Observation

/// The onboarding's tags-of-interest step (web `TagsOfInterestForm` over `useInterestTags`): the month's popular tags to
/// pick from, and the viewer's own. The selection is canonical (trimmed, lower-cased), valid, not one Nexus reserves,
/// free of repeats, in the order it was picked and at most `OnboardingPolicy.maxInterests` long: the order is part of the
/// starter-pack request. Nothing is written anywhere; the selection feeds the follow suggestions.
@MainActor
@Observable
final class InterestsModel {
    /// The popular tags, in Nexus's order, without the reserved ones.
    private(set) var popular: [String] = []
    /// The popular tags have not arrived yet (or failed): the step shows a spinner, and the viewer's own tags wait.
    private(set) var isLoadingPopular = true
    /// The selection, canonical, in the order it was made.
    private(set) var selected: [String] = []
    /// The "add tag" field, cleaned as it is typed (web `useTagInput`): lower-cased, without spaces, commas or colons, and
    /// at most a tag's length. The composer's tag field does the same.
    var draft = "" {
        didSet {
            let cleaned = Self.sanitizedDraft(draft)
            if cleaned != draft { draft = cleaned }
        }
    }

    @ObservationIgnored private let nexus: NexusRepository
    /// The one fetch, shared by every `loadPopular()` call.
    @ObservationIgnored private var loadTask: Task<Void, Never>?
    /// The last fetch failed: the step asks again when it is shown again (the web's hook fetches on every mount).
    @ObservationIgnored private var lastLoadFailed = false

    init(nexus: NexusRepository) {
        self.nexus = nexus
    }

    // MARK: Popular interests

    /// Fetches the popular tags: a screen that appears again waits for the same fetch, and asks again only after a
    /// failure. A failure leaves `popular` empty (the web: "Popular interests are unavailable. You can still add your
    /// own.").
    func loadPopular() async {
        if loadTask == nil || lastLoadFailed {
            lastLoadFailed = false
            isLoadingPopular = true
            loadTask = Task { await fetchPopular() }
        }
        await loadTask?.value
    }

    private func fetchPopular() async {
        defer { isLoadingPopular = false }
        guard let tags = try? await nexus.interestTags() else {
            lastLoadFailed = true
            return
        }
        var seen = Set<String>()
        var labels: [String] = []
        for tag in tags {
            let label = ComposeRules.canonicalLabel(tag.label)
            guard !label.isEmpty, !OnboardingPolicy.reservedInterestTags.contains(label), seen.insert(label).inserted else { continue }
            labels.append(label)
        }
        popular = labels
    }

    // MARK: Selection

    func isSelected(_ label: String) -> Bool {
        selected.contains(ComposeRules.canonicalLabel(label))
    }

    /// A chip's tap (web `toggleTag`): selects an unselected tag, while there is room, or deselects a selected one.
    func toggle(_ label: String) {
        if isSelected(label) {
            remove(label)
        } else {
            add(label)
        }
    }

    /// The field's Return (web `useTagInput.handleTagSubmit`): adds `draft` when it is a valid interest and there is
    /// room, and clears the field whatever came of it. A tag already selected, a reserved label and a tag at the limit
    /// are dropped without a word, as the web drops them. Nothing happens to an empty field. True when a tag was added.
    @discardableResult
    func addDraft() -> Bool {
        guard !draft.isEmpty else { return false }
        let added = add(draft)
        draft = ""
        return added
    }

    /// Deselects a tag (web `removeTag`).
    func remove(_ label: String) {
        let canonical = ComposeRules.canonicalLabel(label)
        selected.removeAll { $0 == canonical }
    }

    @discardableResult
    private func add(_ raw: String) -> Bool {
        guard let label = Self.interest(raw), !selected.contains(label), !isAtLimit else { return false }
        selected.append(label)
        // Web `clearOnLimitReached`: the field empties when the selection fills up, by a chip too, so it shows "5 tags max".
        if isAtLimit { draft = "" }
        return true
    }

    /// At the limit the unselected chips are disabled and the field says "5 tags max".
    var isAtLimit: Bool { selected.count >= OnboardingPolicy.maxInterests }

    /// The count in "Popular interests (N selected)": the selected tags that are popular ones.
    var selectedPopularCount: Int {
        let popularLabels = Set(popular)
        return selected.filter { popularLabels.contains($0) }.count
    }

    /// The viewer's own interests, shown as removable chips: the selected tags that are not popular ones. None until
    /// the popular ones are known, so a selected popular tag never shows twice while they load.
    var customTags: [String] {
        guard !isLoadingPopular else { return [] }
        let popularLabels = Set(popular)
        return selected.filter { !popularLabels.contains($0) }
    }

    /// Web `sanitizeTagInput(…).toLowerCase()` with the input's length cap: what a typed or pasted text becomes.
    /// Mirrors `ComposerModel.sanitizedDraft`: move both into `ComposeRules` once the composer's changes settle.
    private static func sanitizedDraft(_ text: String) -> String {
        var cleaned = String.UnicodeScalarView()
        for scalar in text.lowercased().unicodeScalars where !scalar.properties.isWhitespace && scalar != "," && scalar != ":" {
            guard cleaned.count < ComposeRules.tagMaxLength else { break }
            cleaned.append(scalar)
        }
        return String(cleaned)
    }

    /// Web `canonicalizeTagLabel` + `isValidTagLabel` + not reserved. Validity is specs': the label is the one
    /// `SocialWriteService.sanitizedLabel` returns for it (length and banned characters), so no rule is copied here.
    /// Nil when the label cannot be an interest.
    static func interest(_ raw: String) -> String? {
        let label = ComposeRules.canonicalLabel(raw)
        guard !label.isEmpty,
              SocialWriteService.sanitizedLabel(label) == label,
              !OnboardingPolicy.reservedInterestTags.contains(label)
        else { return nil }
        return label
    }
}
