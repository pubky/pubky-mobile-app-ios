import Foundation

/// What the open composer had when the app left the foreground, kept on this device for the next launch: the text, an
/// article's title, the tags and the tag being typed; never photos (the scratch directory is emptied at launch, and a
/// kept original can carry GPS). Never an edit, as on the web. The web keeps more: an autosave of the open composer that
/// a reload restores (`useDraftAutosave`, `DraftApplication.getAutosaveToRestore`), and up to 10 saved drafts per account
/// that it also writes to the homeserver for other devices.
struct ComposerDraft: Codable, Equatable, Sendable {
    /// What the composer was for, with the post a reply or repost points at (a `TimelinePost` is `Codable`), so it reopens
    /// on the same post without a request.
    enum Target: Codable, Equatable, Sendable {
        case post
        case reply(to: TimelinePost)
        case repost(of: TimelinePost)
    }

    var target: Target
    var text: String
    var isArticle: Bool
    var articleTitle: String
    var tags: [String]
    var tagDraft: String

    /// Nil for an edit: nothing of an edit is kept, it is made again from the post.
    init?(context: ComposeContext, text: String, isArticle: Bool, articleTitle: String, tags: [String], tagDraft: String) {
        switch context {
        case .post: target = .post
        case .reply(let parent): target = .reply(to: parent)
        case .repost(let original): target = .repost(of: original)
        case .edit: return nil
        }
        self.text = text
        self.isArticle = isArticle
        self.articleTitle = articleTitle
        self.tags = tags
        self.tagDraft = tagDraft
    }

    /// The composer this draft reopens.
    var context: ComposeContext {
        switch target {
        case .post: return .post
        case .reply(let parent): return .reply(to: parent)
        case .repost(let original): return .repost(of: original)
        }
    }

    /// Something worth keeping: text, a title, a tag or the tag field, each trimmed. Photos never count: a photo-only
    /// composer has nothing to restore.
    var hasContent: Bool {
        func filled(_ text: String) -> Bool { !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }
        return filled(text) || filled(articleTitle) || tags.contains(where: filled) || filled(tagDraft)
    }
}

/// One saved draft per account.
protocol ComposerDraftStore: Sendable {
    func read(pubky: String) -> ComposerDraft?
    func write(_ draft: ComposerDraft, pubky: String)
    func remove(pubky: String)
}

/// The draft as JSON under `AccountDefaults.composerDraftKey`, so sign-out removes it with the account's other defaults.
struct UserDefaultsComposerDraftStore: ComposerDraftStore {
    /// `UserDefaults` is thread-safe but not marked `Sendable`; the suite name lets us rebuild it.
    private let suiteName: String?

    init(suiteName: String? = nil) {
        self.suiteName = suiteName
    }

    private var defaults: UserDefaults {
        suiteName.flatMap { UserDefaults(suiteName: $0) } ?? .standard
    }

    func read(pubky: String) -> ComposerDraft? {
        guard let data = defaults.data(forKey: AccountDefaults.composerDraftKey(pubky)) else { return nil }
        return try? JSONDecoder().decode(ComposerDraft.self, from: data)
    }

    func write(_ draft: ComposerDraft, pubky: String) {
        guard let data = try? JSONEncoder().encode(draft) else { return }
        defaults.set(data, forKey: AccountDefaults.composerDraftKey(pubky))
    }

    func remove(pubky: String) {
        defaults.removeObject(forKey: AccountDefaults.composerDraftKey(pubky))
    }
}
