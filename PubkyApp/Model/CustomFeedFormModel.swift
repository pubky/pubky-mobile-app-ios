import Foundation
import Observation
import SwiftUI

/// What a saved-feed form ended with, for the screen that opened it (the confirmation banner and the tab selection).
enum CustomFeedOutcome: Equatable {
    case created(CustomFeed)
    /// `old` as it was listed, `feed` as written: under another id when its config changed.
    case updated(old: CustomFeed, feed: CustomFeed)
    case deleted(CustomFeed)
}

/// One Create Feed / Edit Feed form (web `CustomFeedDialog` over `useCustomFeedForm`): its fields, what the pickers
/// offer, and the save and delete with the web's failure copy. No views in here, so everything the form does can be
/// tested by calling methods. One per sheet.
///
/// The web's icon picker is not offered (it browses all of Lucide): a new feed gets the default icon and an edit keeps
/// the stored one. "Tagged as" (reach `wot` with profile tags) cannot be authored here, because Home has no such reach;
/// an existing one is edited with its profile tags kept.
@MainActor
@Observable
final class CustomFeedFormModel {
    enum Mode: Equatable {
        case create
        case edit(CustomFeed)
    }

    /// The form's reach: a spec reach, or the web's UI-only "Tagged as", which is stored as `wot` with profile tags.
    enum ReachChoice: Hashable {
        case reach(String)
        case taggedAs
    }

    /// One entry of a picker.
    struct Option: Identifiable {
        let value: String
        let title: String
        let icon: ImageResource

        var id: String { value }
    }

    /// The label of an entry the form cannot offer as a choice (web `UNSUPPORTED_OPTION_LABEL`).
    static let unsupportedTitle = "Unsupported (set elsewhere)"
    /// The Content value for "no content filter" (web `CUSTOM_FEED_CONTENT_ALL`); stored as no `content`.
    static let allContent = "all"

    /// Web `REACH_OPTION_VALUES` less Tagged as, labels and icons from `REACH_FILTER_META`.
    static let reachOptions: [Option] = [
        Option(value: "wot", title: "My network", icon: .iconWaypoints),
        Option(value: "following", title: "Following", icon: .iconUsersRound),
        Option(value: "friends", title: "Friends", icon: .iconHeartHandshake),
        Option(value: "me", title: "Me", icon: .iconUserRound),
        Option(value: "all", title: "All", icon: .iconRadio),
    ]
    static let sortOptions: [Option] = [
        Option(value: "recent", title: "Recent", icon: .iconSquareAsterisk),
        Option(value: "popularity", title: "Popularity", icon: .iconFlame),
    ]
    static let layoutOptions: [Option] = [
        Option(value: "columns", title: "Columns", icon: .iconColumns3),
        Option(value: "wide", title: "Wide", icon: .iconRows2),
        Option(value: "visual", title: "Visual", icon: .iconGrid2X2),
        Option(value: "list", title: "List", icon: .iconRows4),
        Option(value: "cards", title: "Cards", icon: .iconLayoutDashboard),
    ]
    /// Web `allContentFilters`; `allContent` is "All".
    static let contentOptions: [Option] = [
        Option(value: allContent, title: "All", icon: .iconLayers),
        Option(value: "note", title: "Posts", icon: .iconStickyNote),
        Option(value: "article", title: "Articles", icon: .iconNewspaper),
        Option(value: "collection", title: "Collections", icon: .iconLibrary),
        Option(value: "image", title: "Images", icon: .iconPicture),
        Option(value: "video", title: "Videos", icon: .iconCirclePlay),
        Option(value: "link", title: "Links", icon: .iconLink),
        Option(value: "file", title: "Files", icon: .iconDownload),
    ]
    /// What the Visual layout can show (web `isVisualCustomFeedContentSupported`).
    private static let visualContent: Set<String> = [allContent, "image", "video"]

    let mode: Mode
    var name: String
    private(set) var reach: ReachChoice
    var sort: String
    /// Switching to Visual resets a content it cannot show to All (web `handleLayoutChange`).
    var layout: String {
        didSet { applyVisualRule() }
    }

    /// The post kind, nil for All.
    var content: String?
    private(set) var tags: [String]
    /// Profile tags: shown, never authored (see the type's comment).
    private(set) var domainTags: [String]
    var tagDraft = ""
    /// A message under the tag field when the typed tag is refused.
    private(set) var tagMessage: String?
    /// The stored icon, kept as it is; `activity` for a new feed.
    let icon: String
    private(set) var isWorking = false
    /// The web's failure toast for the last save or delete that did not happen; the form stays as it was.
    private(set) var errorMessage: String?

    @ObservationIgnored private let feeds: CustomFeedsModel

    init(mode: Mode, feeds: CustomFeedsModel) {
        self.mode = mode
        self.feeds = feeds
        let draft: CustomFeedDraft
        switch mode {
        case .create: draft = .defaults
        case .edit(let feed): draft = CustomFeedDraft(feed: feed)
        }
        name = draft.name
        icon = draft.icon
        tags = draft.tags
        domainTags = draft.domainTags
        // Tagged as is `wot` with profile tags (web `customFeedFormValuesFromFeed`).
        reach = draft.reach == "wot" && !draft.domainTags.isEmpty ? .taggedAs : .reach(draft.reach)
        // The menus have no entry for a sort or layout another client left out or misspelled, so they start from the
        // defaults instead of showing nothing selected.
        sort = Self.sortOptions.contains { $0.value == draft.sort } ? draft.sort : CustomFeedDraft.defaults.sort
        layout = Self.layoutOptions.contains { $0.value == draft.layout } ? draft.layout : CustomFeedDraft.defaults.layout
        content = draft.content.map { PostKind(wireValue: $0)?.rawValue ?? $0 }
        applyVisualRule()
    }

    // MARK: Pickers

    /// The reach as the menu's label says it.
    var reachTitle: String {
        switch reach {
        case .taggedAs: return "Tagged as"
        case .reach(let value): return Self.reachOptions.first { $0.value == value }?.title ?? Self.unsupportedTitle
        }
    }

    /// The stored reach is none of the ones this form offers and is not Tagged as: shown as a disabled entry.
    var isUnsupportedReach: Bool {
        guard case .reach(let value) = reach else { return false }
        return !Self.reachOptions.contains { $0.value == value }
    }

    /// What the Content menu offers: everything, or with the Visual layout only All, Images and Videos.
    var contentChoices: [Option] {
        layout == "visual" ? Self.contentOptions.filter { Self.visualContent.contains($0.value) } : Self.contentOptions
    }

    /// The stored content is none of the choices (a kind this app does not know): shown as a disabled entry.
    var isUnsupportedContent: Bool {
        guard let content else { return false }
        return !contentChoices.contains { $0.value == content }
    }

    var contentTitle: String {
        guard let content else { return "All" }
        return contentChoices.first { $0.value == content }?.title ?? Self.unsupportedTitle
    }

    var sortTitle: String { Self.sortOptions.first { $0.value == sort }?.title ?? Self.unsupportedTitle }
    var layoutTitle: String { Self.layoutOptions.first { $0.value == layout }?.title ?? Self.unsupportedTitle }

    /// Picking any reach drops the profile tags (web `handleReachChange`): they are authored only under Tagged as, so
    /// they would otherwise be kept on a reach that does not take them.
    func pick(reach value: String) {
        reach = .reach(value)
        domainTags = []
    }

    /// `Self.allContent` for All.
    func pick(content value: String) {
        content = value == Self.allContent ? nil : value
    }

    private func applyVisualRule() {
        if layout == "visual", let content, !Self.visualContent.contains(content) { self.content = nil }
    }

    // MARK: Tags

    /// The tag field's prompt: "limit reached" at the cap (web `TagInput`), else "add tag".
    var tagPlaceholder: String { canAddTag ? "add tag" : "limit reached" }

    /// Under the cap of `CustomFeedRules.maxTags` (the web's runtime `maxStreamTags`) and not busy.
    var canAddTag: Bool { tags.count < CustomFeedRules.maxTags && !isWorking }

    /// Commits the tag field: the label as specs will store it, a repeat ignored (the field clears), a label specs
    /// rejects refused with a message and kept in the field. Returns whether the draft was consumed.
    @discardableResult
    func addTag() -> Bool {
        guard !isWorking else { return false }
        let draft = tagDraft.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !draft.isEmpty else {
            tagDraft = ""
            return true
        }
        guard let label = SocialWriteService.sanitizedLabel(draft), !label.isEmpty else {
            tagMessage = "That tag can't be used. Use up to \(ComposeRules.tagMaxLength) characters, no spaces."
            return false
        }
        if tags.contains(label) {
            tagDraft = ""
            tagMessage = nil
            return true
        }
        guard tags.count < CustomFeedRules.maxTags else {
            tagMessage = "You can add up to \(CustomFeedRules.maxTags) tags."
            return false
        }
        tags.append(label)
        tagDraft = ""
        tagMessage = nil
        return true
    }

    func removeTag(_ label: String) {
        guard !isWorking else { return }
        tags.removeAll { $0 == label }
        tagMessage = nil
    }

    // MARK: Saving

    /// A name, and at least one post or profile tag (web `customFeedFormSchema`), and Tagged as needs a profile tag.
    var canSave: Bool {
        guard !isWorking, !name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return false }
        guard !tags.isEmpty || !domainTags.isEmpty else { return false }
        return reach != .taggedAs || !domainTags.isEmpty
    }

    /// Writes the feed. The feed as written, or nil with `errorMessage` set to the web's copy for the mode and the form as
    /// it was, so Save can be tried again.
    func save() async -> CustomFeed? {
        guard canSave else { return nil }
        isWorking = true
        errorMessage = nil
        defer { isWorking = false }
        let result: Result<CustomFeed, FeedWriteError>
        switch mode {
        case .create: result = await feeds.create(draft)
        case .edit(let feed): result = await feeds.update(feed, to: draft)
        }
        switch result {
        case .success(let feed):
            return feed
        case .failure:
            errorMessage = mode == .create ? "Could not create feed. Try again." : "Could not update feed. Try again."
            return nil
        }
    }

    /// Deletes the feed being edited, without a question, as the web's Delete Feed. False in create mode, and when the
    /// homeserver refused (with `errorMessage` set).
    func delete() async -> Bool {
        guard case .edit(let feed) = mode, !isWorking else { return false }
        isWorking = true
        errorMessage = nil
        defer { isWorking = false }
        switch await feeds.delete(feed) {
        case .success:
            return true
        case .failure:
            errorMessage = "Could not delete feed. Try again."
            return false
        }
    }

    /// The fields as the web writes them: Tagged as is `wot` with the profile tags.
    private var draft: CustomFeedDraft {
        var draft: CustomFeedDraft
        switch mode {
        case .create: draft = .defaults
        case .edit(let feed): draft = CustomFeedDraft(feed: feed)
        }
        draft.name = name
        draft.tags = tags
        draft.domainTags = domainTags
        switch reach {
        case .taggedAs: draft.reach = "wot"
        case .reach(let value): draft.reach = value
        }
        draft.sort = sort
        draft.layout = layout
        draft.content = content
        return draft
    }
}
