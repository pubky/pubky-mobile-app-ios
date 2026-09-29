import Foundation
import Observation

/// One composer's state machine (web `usePostInput` for the post and reply variants): the text and caret,
/// the explicit tags, the mention search, and the publish flow with its retry rules. No views in here, so
/// everything a composer does can be tested by calling methods.
///
/// Publishing keeps the sheet open with the text read-only; the post only appears in the app once the
/// homeserver accepted it. A failure keeps the `PreparedPost`, so the next tap re-sends the *same* object
/// (same id and JSON: a PUT that landed but whose response was lost is overwritten, not duplicated). Any
/// edit to the text or tags drops it, and the next publish prepares a new one.
@MainActor
@Observable
final class ComposerModel {
    enum Phase: Equatable, Sendable {
        case editing
        case publishing
        /// The last publish failed; the text is intact and Post retries.
        case failed(SocialWriteError)
        /// Terminal: `published` is set and the sheet closes.
        case published
    }

    /// What a successful publish produced, for the sheet to hand to the app (banner, navigation).
    struct Published: Equatable, Sendable {
        let post: TimelinePost
        let tags: TagWriteOutcome

        /// Some tags did not land; the post itself did.
        var someTagsFailed: Bool { !tags.failed.isEmpty }
    }

    /// The caret and text as the mention search needs them, compared byte-exact (UTF-16, like the offsets):
    /// `String ==` would call two canonically equivalent texts equal and skip a search.
    struct MentionInput: Equatable {
        let text: String
        let caret: Int

        static func == (lhs: MentionInput, rhs: MentionInput) -> Bool {
            lhs.caret == rhs.caret && lhs.text.utf16.elementsEqual(rhs.text.utf16)
        }
    }

    /// The counter shows up when this many characters or fewer remain (web `useCharacterLimitWarning`).
    static let counterThreshold = 200

    let context: ComposeContext
    /// Mention autocomplete for this composer; the view reads `suggestions` from it.
    let mentions: MentionSearchModel

    /// The composer text. Editing it drops the prepared post and clears a failure.
    var text = "" {
        didSet { if !text.utf16.elementsEqual(oldValue.utf16) { contentDidChange() } }
    }
    /// The caret or selection in `text`, UTF-16 like `UITextView`.
    var selection = NSRange(location: 0, length: 0)
    /// Whether the text view is first responder. True from the start: the sheet opens on the keyboard.
    var isFocused = true
    /// What is typed in the tag field. Sanitized as it changes: no whitespace, `,` or `:` (specs rejects
    /// them), lower-case, at most `ComposeRules.tagMaxLength` characters.
    var tagDraft = "" {
        didSet {
            let cleaned = Self.sanitizedDraft(tagDraft)
            if cleaned != tagDraft { tagDraft = cleaned }
            if tagMessage != nil, tagDraft != oldValue { tagMessage = nil }
        }
    }

    /// Labels the user added, as specs stores them, in the order added.
    private(set) var explicitTags: [String] = [] {
        didSet { if explicitTags != oldValue { contentDidChange() } }
    }
    /// Hashtags in the text that will also become tags, minus the explicit ones and capped so that both
    /// together stay within `ComposeRules.maxTags`. Shown as muted chips.
    private(set) var derivedTags: [String] = []
    /// A short reason the last tag was not added, next to the field. Static copy.
    private(set) var tagMessage: String?
    private(set) var characterCount = 0
    private(set) var phase: Phase = .editing
    private(set) var published: Published?
    /// The viewer, for the avatar and for the local copy of what they publish. Nil until it loads (or when
    /// it cannot): publishing never waits on it.
    private(set) var author: NexusUserDetails?

    @ObservationIgnored private let writes: PostWriteService
    @ObservationIgnored private let localPosts: LocalPostsModel
    @ObservationIgnored private let authorLoader: (@Sendable () async -> NexusUserDetails?)?
    /// The object built for the current text and tags, kept so a retry re-sends it.
    @ObservationIgnored private var prepared: PreparedPost?

    /// `author` is what is known up front (the session profile); `loadAuthor` refines it best-effort when
    /// the composer opens (cached user, else the details batch).
    init(
        context: ComposeContext,
        writes: PostWriteService,
        localPosts: LocalPostsModel,
        mentions: MentionSearchModel,
        author: NexusUserDetails? = nil,
        loadAuthor: (@Sendable () async -> NexusUserDetails?)? = nil
    ) {
        self.context = context
        self.writes = writes
        self.localPosts = localPosts
        self.mentions = mentions
        self.author = author
        self.authorLoader = loadAuthor
    }

    // MARK: Derived state

    var isReply: Bool { context.isReply }
    var parent: TimelinePost? { context.parent }

    /// Characters left under the limit, negative once over it. Counted like specs: trimmed Unicode scalars.
    var remaining: Int { ComposeRules.postMaxLength - characterCount }
    var isOverLimit: Bool { remaining < 0 }
    var showsCounter: Bool { remaining <= Self.counterThreshold }

    var isPublishing: Bool { phase == .publishing }
    /// The text and tags can change: not while publishing, and not after it succeeded.
    var isEditable: Bool { phase != .publishing && phase != .published }
    /// Post is enabled: something to say, within the limit, and no publish under way.
    var canPublish: Bool { isEditable && characterCount > 0 && !isOverLimit }
    /// There is something to lose: the sheet asks before discarding and swipe-to-dismiss is off.
    var hasContent: Bool { characterCount > 0 || !explicitTags.isEmpty || !tagDraft.isEmpty }

    /// The id of the object a retry would re-send; nil when the next publish prepares a new one.
    var preparedPostID: String? { prepared?.id }

    var mentionInput: MentionInput { MentionInput(text: text, caret: selection.location) }

    /// Static copy for the last failure, never the SDK's own message.
    var errorMessage: String? {
        guard case .failed(let error) = phase else { return nil }
        return Self.message(for: error, isReply: isReply)
    }

    /// What VoiceOver says for the Post button, which is disabled and dimmed when it cannot be used: why not,
    /// when the limit is the reason.
    var postAccessibilityLabel: String {
        switch phase {
        case .publishing: return "Posting"
        case .published: return "Posted"
        case .editing, .failed:
            return isOverLimit ? "Post, \(-remaining) characters over the limit" : "Post"
        }
    }

    /// What VoiceOver says for the counter.
    var counterAccessibilityLabel: String {
        isOverLimit ? "\(-remaining) characters over the limit" : "\(remaining) characters remaining"
    }

    nonisolated static func message(for error: SocialWriteError, isReply: Bool = false) -> String {
        let noun = isReply ? "reply" : "post"
        switch error {
        case .notSignedIn: return "Your session has expired. Sign in again to \(isReply ? "reply" : "post")."
        case .invalid: return "This \(noun) can't be published. Check its length and try again."
        case .homeserver: return "Couldn't reach your homeserver. Your \(noun) is still here, try again."
        }
    }

    // MARK: Author

    /// Fills in the viewer's details when the composer opens. Best-effort: a failure leaves what is known.
    func loadAuthor() async {
        guard let authorLoader, let details = await authorLoader() else { return }
        author = details
    }

    // MARK: Tags

    /// Commits the tag field. Adds the label as specs will store it, ignoring a repeat (case-insensitive,
    /// the field just clears). Refuses beyond `ComposeRules.maxTags` explicit tags or a label specs rejects
    /// with a short message and keeps the draft. Returns whether the draft was consumed.
    @discardableResult
    func addTag() -> Bool {
        guard isEditable else { return false }
        let draft = tagDraft.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !draft.isEmpty else {
            tagDraft = ""
            return true
        }
        guard let label = SocialWriteService.sanitizedLabel(draft), !label.isEmpty else {
            tagMessage = "That tag can't be used. Use up to \(ComposeRules.tagMaxLength) characters, no spaces."
            return false
        }
        let canonical = ComposeRules.canonicalLabel(label)
        if explicitTags.contains(where: { ComposeRules.canonicalLabel($0) == canonical }) {
            tagDraft = ""
            return true
        }
        guard explicitTags.count < ComposeRules.maxTags else {
            tagMessage = "You can add up to \(ComposeRules.maxTags) tags."
            return false
        }
        explicitTags.append(label)
        tagDraft = ""
        tagMessage = nil
        return true
    }

    func removeTag(_ label: String) {
        guard isEditable else { return }
        explicitTags.removeAll { $0 == label }
        tagMessage = nil
    }

    // MARK: Mentions

    /// Forwards the text and caret to the mention search. The view calls it when `mentionInput` changes,
    /// once per transaction, so a keystroke's text and caret arrive as the pair they are.
    func syncMentions() {
        guard isEditable else {
            mentions.dismiss()
            return
        }
        mentions.update(text: text, caret: selection.location)
    }

    /// Writes `pubky<id> ` over the mention at the caret and puts the caret after it.
    func selectMention(_ user: NexusUserDetails) {
        guard isEditable else { return }
        let result = mentions.select(user, in: text, caret: selection.location)
        text = result.text
        selection = NSRange(location: result.caret, length: 0)
        isFocused = true
    }

    /// The toolbar's `@`: types an `@` at the caret (over a selection), after a space unless the caret is at
    /// the start or follows whitespace, so it starts a mention instead of joining a word.
    func insertAt() {
        guard isEditable else { return }
        let ns = text as NSString
        let range = Self.clamp(selection, toLength: ns.length)
        let needsSpace = range.location > 0 && !Self.isWhitespace(ns.character(at: range.location - 1))
        let inserted = needsSpace ? " @" : "@"
        text = ns.replacingCharacters(in: range, with: inserted)
        selection = NSRange(location: range.location + (inserted as NSString).length, length: 0)
        isFocused = true
    }

    // MARK: Publishing

    /// Prepares (unless a retry already has an object), publishes, writes the tags and records the post
    /// locally. Does nothing while a publish is under way or when Post is disabled. On failure the object is
    /// kept and the phase is `.failed`; on success `published` is set and the phase is `.published`.
    func publish() async {
        guard canPublish else { return }
        phase = .publishing
        mentions.dismiss()

        let post: PreparedPost
        if let prepared {
            post = prepared
        } else {
            do {
                post = try writes.prepare(content: text, replyingTo: parent.map { (author: $0.details.author, id: $0.details.id) }, explicitTags: explicitTags)
            } catch {
                phase = .failed(error)
                return
            }
            prepared = post
        }

        let outcome: TagWriteOutcome
        do {
            outcome = try await writes.publishAndTag(post)
        } catch {
            phase = .failed(error)
            return
        }

        let local = await localPosts.record(post, writtenTags: outcome.written, author: author, parentReplyCount: parent?.post.counts.replies)
        prepared = nil
        published = Published(post: local, tags: outcome)
        phase = .published
    }

    // MARK: Internals

    /// The text or the tags changed: what was prepared no longer matches, a failure no longer applies, and
    /// the hashtag chips follow. Ignored while publishing (the text is read-only then).
    private func contentDidChange() {
        guard isEditable else { return }
        prepared = nil
        if case .failed = phase { phase = .editing }
        characterCount = ComposeRules.characterCount(text)
        let merged = ComposeRules.mergeTagLabels(explicit: explicitTags, extracted: ComposeRules.hashtagLabels(in: text), max: ComposeRules.maxTags)
        let derived = Array(merged.dropFirst(explicitTags.count))
        if derived != derivedTags { derivedTags = derived }
    }

    private static func sanitizedDraft(_ draft: String) -> String {
        var cleaned = String.UnicodeScalarView()
        for scalar in draft.lowercased().unicodeScalars where !scalar.properties.isWhitespace && scalar != "," && scalar != ":" {
            guard cleaned.count < ComposeRules.tagMaxLength else { break }
            cleaned.append(scalar)
        }
        return String(cleaned)
    }

    /// `range` inside a text of `length` UTF-16 units; a missing location means the end.
    private static func clamp(_ range: NSRange, toLength length: Int) -> NSRange {
        guard range.location != NSNotFound else { return NSRange(location: length, length: 0) }
        let location = min(max(range.location, 0), length)
        let end = min(max(NSMaxRange(range), location), length)
        return NSRange(location: location, length: end - location)
    }

    private static func isWhitespace(_ unit: unichar) -> Bool {
        guard let scalar = Unicode.Scalar(unit) else { return false }
        return CharacterSet.whitespacesAndNewlines.contains(scalar)
    }
}

extension NexusUserDetails {
    /// The viewer as far as the session profile says, for the composer to show before Nexus details load:
    /// name and whether there is an avatar (the URL carries the cache-busting version).
    init(profile: UserProfile) {
        let version = profile.avatarURL
            .flatMap { URLComponents(url: $0, resolvingAgainstBaseURL: false)?.queryItems?.first { $0.name == "v" }?.value }
            .flatMap(Int64.init) ?? 0
        self.init(
            id: profile.pubky,
            name: profile.name ?? "",
            bio: "",
            image: profile.avatarURL == nil ? nil : "pubky://\(profile.pubky)/pub/pubky.app/files/avatar",
            links: nil,
            status: nil,
            indexedAt: version
        )
    }
}
