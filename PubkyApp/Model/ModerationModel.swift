import Foundation
import Observation

/// Web `detectModerationFromTags`: which tags make content moderated.
struct ModerationRules: Equatable, Sendable {
    let moderatorID: String
    let labels: Set<String>

    init(moderatorID: String, labels: Set<String>) {
        self.moderatorID = moderatorID
        self.labels = labels
    }

    init(configuration: AppConfiguration) {
        self.init(moderatorID: configuration.moderationID, labels: configuration.moderatedTags)
    }

    /// A tag with one of `labels` (exactly, case included) that `moderatorID` is a tagger of. Never with an empty moderator.
    func isModerated(_ tags: [NexusTag]) -> Bool {
        guard !moderatorID.isEmpty else { return false }
        return tags.contains { labels.contains($0.label) && $0.taggers.contains(moderatorID) }
    }
}

/// What is blurred right now (web `ModerationController`): moderated, the Privacy setting "Blur censored posts or profile
/// pictures" on, and not shown yet this session. One per signed-in session, in the environment.
@MainActor
@Observable
final class ModerationModel {
    /// Composite post ids the viewer chose to see (web `setUnBlur`). Session memory only.
    private(set) var unblurred: Set<String> = []

    @ObservationIgnored let rules: ModerationRules
    @ObservationIgnored private let preferences: PreferencesModel
    @ObservationIgnored private let isEnabled: Bool

    init(preferences: PreferencesModel, rules: ModerationRules, isEnabled: Bool = FeatureFlags.moderationBlur) {
        self.preferences = preferences
        self.rules = rules
        self.isEnabled = isEnabled
    }

    func isBlurred(_ post: TimelinePost) -> Bool {
        isBlurred(id: post.id, tags: post.post.tags)
    }

    /// `id` is the composite `author:postId`. The tags are checked first: a post that is not moderated reads neither
    /// the setting nor the shown posts, so a change to either does not redraw it.
    func isBlurred(id: String, tags: [NexusTag]) -> Bool {
        guard isEnabled, rules.isModerated(tags), preferences.preferences.privacy.blurCensored else { return false }
        return !unblurred.contains(id)
    }

    /// Shows `id` for the rest of the session, wherever it is drawn.
    func unblur(_ id: String) {
        unblurred.insert(id)
    }
}
