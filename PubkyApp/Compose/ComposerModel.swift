import Foundation
import Observation

/// One composer's state machine (web `usePostInput` for the post and reply variants): the text and caret,
/// the explicit tags, the mention search, and the publish flow with its retry rules. No views in here, so
/// everything a composer does can be tested by calling methods.
///
/// Attachments (photos; with `postFileAttachments`, videos, audio and files; web `usePostInput` attachments): each
/// picked item is a slot that loads, then holds its file; the add-time checks (count, type, size) and failed loads are
/// reported in `attachmentMessage`. Removing an item or discarding the draft deletes its file.
///
/// Publishing keeps the sheet open with the text read-only; the post only appears in the app once the
/// homeserver accepted it. It runs in a task the model keeps (`cancelPublish()` stops it when the sheet goes away)
/// inside a background activity. A text-only failure keeps the `PreparedPost`, so the next tap re-sends the *same*
/// object (same id and JSON: a PUT that landed but whose response was lost is overwritten, not duplicated). With
/// photos (`MediaWriteService`; architecture.md, Binary uploads) each attempt prepares the post before it uploads: a
/// failed upload or a definite rejection drops it, so the next tap uploads again with new ids (reusing the sanitized
/// files); a post PUT with an unknown outcome keeps it and its uploads, and the next tap re-sends it without
/// uploading. Any edit to the text, tags or photos drops it, and the next publish prepares a new one.
@MainActor
@Observable
final class ComposerModel {
    enum Phase: Equatable, Sendable {
        case editing
        case publishing
        /// The last publish failed; the text is intact and Post retries.
        case failed(ComposeFailure)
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

    /// One picked item: a placeholder while it loads, then the file it is uploaded from.
    struct Attachment: Identifiable, Equatable, Sendable {
        let id: UUID
        /// Nil while the picked item loads. The picked original until a publish prepared it, then the sanitized
        /// file (the original is deleted then), which a retry uploads as it is. A video, audio or other file is
        /// `.prepared` from the start.
        var file: MediaAttachment?
        /// What the pick is while it loads: a photo, a Photos video, or (nil) a file from Files, unknown until it loads.
        var expected: AttachmentKind? = .image

        var isLoading: Bool { file == nil }

        /// What the tile shows: a photo until `ImagePreparer` has it, then by the file record's type; `expected`
        /// while loading.
        var kind: AttachmentKind? {
            switch file {
            case .original?: .image
            case .prepared(let prepared)?: AttachmentKind(contentType: prepared.contentType)
            case nil: expected
            }
        }

        /// The file record's name, for anything but a photo not yet prepared.
        var name: String? {
            if case .prepared(let prepared)? = file { prepared.fileName } else { nil }
        }

        /// The file on disk now.
        var fileURL: URL? {
            switch file {
            case .original(let url)?: url
            case .prepared(let image)?: image.fileURL
            case nil: nil
            }
        }
    }

    /// Loads one picked item into a file of the scratch directory; nil when it could not be loaded.
    typealias AttachmentLoad = @Sendable () async -> URL?

    /// Why a picked item was not added (web `AttachmentRejectionReason`, plus a load that failed).
    enum AttachmentRejection: Error, Equatable, Sendable {
        case maxFiles
        case unsupportedType
        case imageTooLarge
        /// A video, audio or other file over `AttachmentTypes.maxFileBytes`.
        case fileTooLarge
        /// A photo that could not be loaded.
        case loadFailed
        /// A video or other file that could not be loaded (or remuxed).
        case fileLoadFailed
    }

    let context: ComposeContext
    /// Mention autocomplete for this composer; the view reads `suggestions` from it.
    let mentions: MentionSearchModel

    /// The composer text. Editing it drops the prepared post and clears a failure. It holds at most `textMaxLength`
    /// UTF-16 units, as the web's field does: a value that grows past it is refused and the text stays as it was. Text
    /// that opened over the limit (an edit, a restored draft) is kept whole and only shrinks: a deletion lands, an
    /// addition does not (web's markdown field rule, `InitializedMDXEditor.handleMarkdownTextChange`).
    var text = "" {
        didSet {
            guard !skipsLengthCheck, !text.utf16.elementsEqual(oldValue.utf16) else { return }
            let length = ComposeRules.length(text)
            if length > textMaxLength, length >= ComposeRules.length(oldValue) {
                skipsLengthCheck = true
                text = oldValue
                skipsLengthCheck = false
            } else {
                contentDidChange()
            }
        }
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
    /// The picked items, in the order added; at most `ComposeRules.maxAttachments`.
    private(set) var attachments: [Attachment] = []
    /// What was not added from the last picks, one line per reason with counts (web `formatAttachmentRejection`).
    /// Cleared on the next pick, a removal or a publish. Not a publish failure.
    private(set) var attachmentMessage: String?
    /// The counter's number (web `getEnforcedCharacterCount`): UTF-16 units of the text as typed, untrimmed.
    private(set) var characterCount = 0
    /// The text has something to say once trimmed, as specs trims it: Post needs it (web `canSubmitPost`).
    private var hasText = false
    /// The composer writes an article (web `isArticle`): `text` is its markdown body. Set once by `startArticle()`;
    /// there is no way back to a post, as on the web.
    private(set) var isArticle = false
    /// The article's title, at most `ArticleRules.titleMaxLength` UTF-16 units: a longer value is refused, as the web
    /// refuses the keystroke, unless it is shorter than the title it replaces (another client may have written a longer
    /// one, which must be possible to cut down). Read-only while publishing, like `text`, so a retry never sends the old
    /// title under a new one.
    var articleTitle = "" {
        didSet {
            guard !skipsTitleCheck, !articleTitle.utf16.elementsEqual(oldValue.utf16) else { return }
            let growsPastTheLimit = ArticleRules.length(articleTitle) > ArticleRules.titleMaxLength && ArticleRules.length(articleTitle) >= ArticleRules.length(oldValue)
            if !isEditable || growsPastTheLimit {
                skipsTitleCheck = true
                articleTitle = oldValue
                skipsTitleCheck = false
            } else {
                contentDidChange()
            }
        }
    }

    /// Why the last Publish Article did nothing (an `ArticleRules.Blocker`'s message). Cleared by the next edit.
    private(set) var articleMessage: String?
    private(set) var phase: Phase = .editing
    private(set) var published: Published?
    /// The viewer, for the avatar and for the local copy of what they publish. Nil until it loads (or when
    /// it cannot): publishing never waits on it.
    private(set) var author: NexusUserDetails?

    @ObservationIgnored private let writes: PostWriteService
    @ObservationIgnored private let media: MediaWriteService
    @ObservationIgnored private let backgroundActivity: any BackgroundActivity
    @ObservationIgnored private let localPosts: LocalPostsModel
    @ObservationIgnored private let authorLoader: (@Sendable () async -> NexusUserDetails?)?
    @ObservationIgnored private let localProfile: LocalProfileModel?
    /// Shows an accepted edit on every card until Nexus catches up.
    @ObservationIgnored private let editedPosts: EditedPostsModel?
    /// Where the draft is kept for the next launch (nil: not kept).
    @ObservationIgnored private let drafts: (any ComposerDraftStore)?
    /// Shows a plain repost's tags on the post they were written on.
    @ObservationIgnored private let tagWrites: TagModel?
    /// Checks and prepares a pick once its file is loaded.
    @ObservationIgnored private let intake: AttachmentIntake
    /// `articleTitle` is being put back, or seeded with a title another client wrote: its observer ignores that assignment.
    @ObservationIgnored private var skipsTitleCheck = false
    /// `text` is being put back, or seeded with text that may be over the limit: its observer ignores that assignment.
    @ObservationIgnored private var skipsLengthCheck = false
    /// The object built for the current text and tags, kept so a retry re-sends it.
    @ObservationIgnored private var prepared: PreparedPost?
    /// The uploads `prepared` points at when it has photos: a retry re-sends the post without uploading them again.
    @ObservationIgnored private var preparedUploads: [UploadedAttachment] = []
    /// The publish under way.
    @ObservationIgnored private var publishTask: Task<Void, Never>?
    @ObservationIgnored private var backgroundToken: BackgroundActivityToken?
    /// The sheet went away: files left by a publish that was under way are deleted when it ends.
    @ObservationIgnored private var isDiscarded = false
    /// The homeserver accepted the post and its draft is removed: nothing saves it again while the publish finishes.
    @ObservationIgnored private var postAccepted = false
    /// The loads of the slots still loading.
    @ObservationIgnored private var loadTasks: [UUID: Task<Void, Never>] = [:]
    /// Rejections since `attachmentMessage` was last cleared, in the order first seen.
    @ObservationIgnored private var rejections: [(reason: AttachmentRejection, count: Int)] = []

    /// `author` is what is known up front (the session profile); `loadAuthor` refines it best-effort when
    /// the composer opens (cached user, else the details batch). Both go through `localProfile`, so a profile saved this
    /// session names a new post's local card.
    init(
        context: ComposeContext,
        writes: PostWriteService,
        media: MediaWriteService,
        backgroundActivity: any BackgroundActivity,
        localPosts: LocalPostsModel,
        mentions: MentionSearchModel,
        localProfile: LocalProfileModel? = nil,
        tagWrites: TagModel? = nil,
        editedPosts: EditedPostsModel? = nil,
        drafts: (any ComposerDraftStore)? = nil,
        draft: ComposerDraft? = nil,
        author: NexusUserDetails? = nil,
        loadAuthor: (@Sendable () async -> NexusUserDetails?)? = nil,
        intake: AttachmentIntake = AttachmentIntake()
    ) {
        self.context = context
        self.writes = writes
        self.media = media
        self.backgroundActivity = backgroundActivity
        self.localPosts = localPosts
        self.mentions = mentions
        self.localProfile = localProfile
        self.tagWrites = tagWrites
        self.editedPosts = editedPosts
        self.drafts = drafts
        self.author = author.map { localProfile?.details($0) ?? $0 }
        self.authorLoader = loadAuthor
        self.intake = intake
        if case .edit(let post) = context {
            seedEdit(from: post)
        } else if let draft {
            seedDraft(draft)
        }
    }

    // MARK: Derived state

    var isReply: Bool { context.isReply }
    var parent: TimelinePost? { context.parent }
    var isRepost: Bool { context.isRepost }
    var original: TimelinePost? { context.original }

    /// The most `text` holds, in UTF-16 units as the web counts: a post's limit, or an article body's.
    var textMaxLength: Int { isArticle ? ArticleRules.bodyMaxLength : ComposeRules.postMaxLength }
    /// Characters left under the limit, negative once over it. Counted as the web does: UTF-16 units, untrimmed.
    var remaining: Int { ComposeRules.postMaxLength - characterCount }
    /// Past the limit of the post, or of the article's body (counted in UTF-16, as the web does). Only text the composer
    /// opened with can be: typing stops at the limit.
    var isOverLimit: Bool { isArticle ? ArticleRules.length(text) > ArticleRules.bodyMaxLength : remaining < 0 }
    /// The counter shows the destructive colour: at the limit, where typing stops, or past it (web `count >= max`).
    var isCounterAtLimit: Bool { remaining <= 0 }
    /// How far past the limit, for VoiceOver; only meaningful while `isOverLimit`.
    private var overLimitBy: Int { isArticle ? ArticleRules.length(text) - ArticleRules.bodyMaxLength : -remaining }
    /// A post always shows its count against the limit, "21/2000" (Figma "New Post"); an article shows a warning under its
    /// body instead.
    var showsCounter: Bool { !isArticle }
    /// What the counter reads: the characters typed, out of the limit.
    var counterText: String { "\(characterCount)/\(ComposeRules.postMaxLength)" }

    var isPublishing: Bool { phase == .publishing }
    /// The text and tags can change: not while publishing, and not after it succeeded.
    var isEditable: Bool { phase != .publishing && phase != .published }
    /// Post is enabled: something to say or show (a repost needs neither: web `usePostInput`), within the limit, no
    /// photo still loading, and no publish under way.
    /// An article needs a title and a body instead (web `canSubmitPost`).
    var canPublish: Bool {
        guard isEditable, !isLoadingAttachments else { return false }
        if isArticle { return ArticleRules.canPublish(title: articleTitle, body: text) }
        // An edit needs text or files the post keeps; it need not differ from the post (web `canSubmitPost`).
        if let edited = context.editedPost { return (hasText || !(edited.details.attachments ?? []).isEmpty) && !isOverLimit }
        return (hasText || !attachments.isEmpty || isRepost) && !isOverLimit
    }

    /// There is something to lose: the sheet asks before discarding and swipe-to-dismiss is off.
    var hasContent: Bool {
        let typed = hasText || !explicitTags.isEmpty || !tagDraft.isEmpty || !attachments.isEmpty
        let hasTitle = !articleTitle.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        // The files an edited post keeps count as the web's `existingAttachments` do: clearing the caption of a photo post
        // still has something to lose.
        let keepsFiles = !(context.editedPost?.details.attachments ?? []).isEmpty
        return typed || hasTitle || keepsFiles
    }

    /// A picked photo is still loading: Post waits for it.
    var isLoadingAttachments: Bool { attachments.contains(where: \.isLoading) }
    /// How many photos the composer holds: ten, or one cover for an article.
    var attachmentLimit: Int { isArticle ? 1 : ComposeRules.maxAttachments }
    /// How many more photos fit. The picker's limit: 0 there would mean no limit, so the button is disabled instead.
    var remainingAttachmentSlots: Int { max(0, attachmentLimit - attachments.count) }
    /// The photo button works: not while publishing, and not when the post is full.
    var canAddAttachments: Bool { isEditable && !isEdit && remainingAttachmentSlots > 0 }

    /// The id of the object a retry would re-send; nil when the next publish prepares a new one.
    var preparedPostID: String? { prepared?.id }

    var mentionInput: MentionInput { MentionInput(text: text, caret: selection.location) }

    /// Static copy for the last failure, never the SDK's own message: the one table, `ComposeFailure`'s (the web's).
    var errorMessage: String? {
        guard case .failed(let failure) = phase else { return nil }
        return isEdit ? failure.editMessage : failure.message(isReply: isReply, isRepost: isRepost)
    }

    /// The composer's one inline line: the publish failure, else what stopped an article, else what was not added.
    var inlineMessage: String? { errorMessage ?? articleMessage ?? attachmentMessage }

    /// The lines of `attachmentMessage` (web `formatAttachmentRejection`); a failed load is iOS's own.
    nonisolated static func rejectionLine(_ reason: AttachmentRejection, count: Int, limit: Int = ComposeRules.maxAttachments, acceptsFiles: Bool = FeatureFlags.postFileAttachments) -> String {
        switch reason {
        case .maxFiles:
            return "Maximum \(limit) files allowed. Some files were not added."
        case .unsupportedType:
            return count == 1 ? ComposeFailure.unsupportedTypeMessage(acceptsFiles: acceptsFiles) : "\(count) files have an unsupported type. Supported: \(AttachmentTypes.supportedList(acceptsFiles: acceptsFiles))."
        case .imageTooLarge:
            let limit = "\(ImagePreparer.maxRawBytes / (1024 * 1024))MB"
            return count == 1 ? "Image exceeds the \(limit) limit." : "\(count) images exceed the \(limit) limit."
        case .fileTooLarge:
            let limit = AttachmentTypes.maxFileSizeLabel
            return count == 1 ? "File exceeds the \(limit) limit." : "\(count) files exceed the \(limit) limit."
        case .loadFailed:
            return count == 1 ? "An image could not be loaded." : "\(count) images could not be loaded."
        case .fileLoadFailed:
            return count == 1 ? "A file could not be loaded." : "\(count) files could not be loaded."
        }
    }

    // MARK: Labels

    /// The sheet's title.
    var screenTitle: String {
        if isEdit { return isArticle ? "Edit Article" : "Edit Post" }
        if isArticle { return "New Article" }
        if isRepost { return "Repost" }
        return isReply ? "Reply" : "New post"
    }

    /// The text view's placeholder: web `POST_INPUT_PLACEHOLDER`, but the reply's, which keeps iOS's own.
    var placeholder: String {
        if isEdit { return "Edit post" }
        if isRepost { return "Optional comment" }
        return isReply ? "Post your reply" : "What's on your mind?"
    }

    /// The toolbar button that publishes.
    var publishLabel: String {
        if isArticle { return "Publish Article" }
        if isEdit { return "Edit" }
        return isRepost ? "Repost" : "Post"
    }

    /// The title of the confirmation that closing with something typed asks.
    var discardTitle: String {
        if isEdit { return "Discard changes?" }
        if isArticle { return "Discard article?" }
        if isRepost { return "Discard repost?" }
        return isReply ? "Discard reply?" : "Discard post?"
    }

    /// What VoiceOver says for the publish button, which is disabled and dimmed when it cannot be used: why not,
    /// when the limit is the reason.
    var postAccessibilityLabel: String {
        switch phase {
        case .publishing: return isEdit ? "Saving" : isRepost ? "Reposting" : isArticle ? "Publishing" : "Posting"
        case .published: return isEdit ? "Saved" : isRepost ? "Reposted" : isArticle ? "Published" : "Posted"
        case .editing, .failed:
            return isOverLimit ? "\(publishLabel), \(overLimitBy) characters over the limit" : publishLabel
        }
    }

    /// What VoiceOver says for the counter.
    var counterAccessibilityLabel: String {
        isOverLimit ? "\(-remaining) characters over the limit" : "\(remaining) characters remaining"
    }

    // MARK: Author

    /// Fills in the viewer's details when the composer opens. Best-effort: a failure leaves what is known.
    func loadAuthor() async {
        guard let authorLoader, let details = await authorLoader() else { return }
        author = localProfile?.details(details) ?? details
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
        guard isEditable, !isArticle else {
            mentions.dismiss()
            return
        }
        mentions.update(text: text, caret: selection.location)
    }

    /// Writes `pubky<id> ` over the mention at the caret and puts the caret after it.
    func selectMention(_ user: NexusUserDetails) {
        guard isEditable else { return }
        let result = mentions.select(user, in: text, caret: selection.location)
        // Web `handleMentionSelect`: a mention that would run past the limit leaves the text alone.
        guard ComposeRules.length(result.text) <= textMaxLength else {
            isFocused = true
            return
        }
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
        // Lands whole or not at all, like a mention: half of " @" starts nothing.
        guard ComposeRules.fittingReplacement(inserted, for: range, in: text, limit: textMaxLength) == inserted else { return }
        text = ns.replacingCharacters(in: range, with: inserted)
        selection = NSRange(location: range.location + (inserted as NSString).length, length: 0)
        isFocused = true
    }

    // MARK: Article

    /// "Add article" is offered to a new post only, and once (web `hideArticleButton`).
    var canStartArticle: Bool { context == .post && !isArticle && isEditable }

    /// The photo button is hidden in an article, whose one image is the cover picked in the Header section, and in an edit,
    /// which leaves the post's files as they are.
    var showsPhotoButton: Bool { !isArticle && !isEdit }

    /// The warning under the article's body when it nears or passes its limit.
    var articleLengthWarning: ArticleRules.LengthWarning? { isArticle ? ArticleRules.lengthWarning(body: text) : nil }

    /// The Photo Library offers videos with `postFileAttachments`, but not to an article: its one picture is the cover, an
    /// image (web `ARTICLE_SUPPORTED_ATTACHMENT_MIME_TYPES`).
    var photosAcceptVideos: Bool { FeatureFlags.postFileAttachments && !isArticle }

    /// Turns the composer into an article editor (web `setIsArticle(true)`). What was typed stays, as the body. Photos
    /// are dropped, with the web's notice: an article has one cover image.
    func startArticle() {
        guard canStartArticle else { return }
        if !attachments.isEmpty {
            for task in loadTasks.values { task.cancel() }
            loadTasks = [:]
            let files = attachments.compactMap(\.fileURL)
            attachments = []
            files.forEach(Self.deleteFile)
            clearAttachmentMessage()
            attachmentMessage = "Articles support one cover image"
            attachmentsDidChange()
        }
        isArticle = true
        mentions.dismiss()
        isFocused = true
        contentDidChange()
    }

    /// How many of the post's own attachment slots an article body may keep referencing (an edit keeps its own).
    private var keptAttachmentSlots: Int { context.editedPost?.details.attachments?.count ?? 0 }

    // MARK: Edit

    /// The composer edits one of the viewer's own posts (web `DialogEditPost`).
    var isEdit: Bool { context.isEdit }

    /// An edit writes no tags (web: the tags input is disabled), so the tag row and button are not offered.
    var isTaggable: Bool { !isEdit }

    /// The files of the post being edited, shown read-only under its text: the local copy while `LocalPostsModel` keeps
    /// one (a post edited before Nexus has its file records shows them, as its card does), else Nexus's. Empty for any
    /// other composer.
    var editFiles: [NexusFileDetails] {
        guard let original = context.editedPost else { return [] }
        return localPosts.shownAttachments(for: original)
    }

    /// Opens on the post's text, or on an article's title and body, with the caret at the end.
    private func seedEdit(from post: TimelinePost) {
        if PostKind(wireValue: post.details.kind) == .article, let article = ArticleContent.parse(post.details.content) {
            isArticle = true
            skipsTitleCheck = true
            articleTitle = article.title
            skipsTitleCheck = false
            seedText(article.body)
        } else {
            seedText(post.details.content)
        }
        selection = NSRange(location: text.utf16.count, length: 0)
        // `text` may equal its default (a photo post with no caption), and then its observer did not run.
        contentDidChange()
    }

    /// The edit: prepare (unless a retry already has the object), PUT its new v1 version leaf, then show it
    /// everywhere. Never recorded as a new post and never tagged. A failure keeps the object, so a retry re-sends it.
    private func publishEdit(of original: TimelinePost) async {
        let post: PreparedPost
        if let prepared {
            post = prepared
        } else {
            do {
                if isArticle {
                    post = try await writes.prepareArticleEdit(of: original, title: articleTitle, body: text)
                } else {
                    post = try await writes.prepareEdit(of: original, content: text)
                }
            } catch {
                phase = .failed(.write(error))
                return
            }
            prepared = post
        }

        guard !Task.isCancelled else {
            phase = .failed(.cancelled)
            return
        }
        do {
            try await writes.publish(post)
        } catch {
            phase = .failed(.write(error))
            return
        }
        let shown = await editedPosts?.record(post, editing: original) ?? original.replacingContent(post.content)
        dropPrepared()
        published = Published(post: shown, tags: TagWriteOutcome())
        phase = .published
    }

    // MARK: Draft

    /// The viewer, whose draft this is.
    private var viewer: String { writes.service.pubky }

    /// What the composer holds now, or nil for an edit. Both decisions about the saved draft use its `hasContent`, not the
    /// model's, which counts photos.
    private var currentDraft: ComposerDraft? {
        ComposerDraft(context: context, text: text, isArticle: isArticle, articleTitle: articleTitle, tags: explicitTags, tagDraft: tagDraft)
    }

    /// Keeps what is typed for the next launch (web autosaves the open composer too), or forgets the saved one when nothing
    /// is worth keeping. The view calls it when the app leaves the foreground. Not for an edit, without a store, or once
    /// the homeserver has accepted the post.
    func saveDraft() {
        guard let drafts, !postAccepted, phase != .published, let draft = currentDraft else { return }
        if draft.hasContent {
            drafts.write(draft, pubky: viewer)
        } else {
            drafts.remove(pubky: viewer)
        }
    }

    /// The user chose to throw this composer away. An edit leaves the draft of a new post alone.
    func discardDraft() {
        guard !isEdit else { return }
        drafts?.remove(pubky: viewer)
    }

    /// Reopens on a saved draft: text, title, tags and the half-typed tag, with the caret at the end. An article draft
    /// becomes an article only in a new post's composer.
    private func seedDraft(_ draft: ComposerDraft) {
        isArticle = draft.isArticle && context == .post
        skipsTitleCheck = true
        articleTitle = draft.articleTitle
        skipsTitleCheck = false
        seedText(draft.text)
        explicitTags = draft.tags
        tagDraft = draft.tagDraft
        selection = NSRange(location: text.utf16.count, length: 0)
        // A field the draft leaves at its default did not run its observer.
        contentDidChange()
    }

    /// Opens on `value` whole, even past the limit (a post another client wrote, a draft kept before the limit
    /// stopped typing): nothing is cut, and the text then only shrinks. The caller runs `contentDidChange`.
    private func seedText(_ value: String) {
        skipsLengthCheck = true
        text = value
        skipsLengthCheck = false
    }

    // MARK: Attachments

    /// Adds picked photos (web `handleFilesAdded`): each a photo load of `PickedFile`s. The old entry point of the tests
    /// and the sample image; `addPicks` has the rules.
    func addAttachments(_ loads: [AttachmentLoad]) {
        addPicks(loads.map { load in
            AttachmentPick(expected: .image) { await load().map { PickedFile(url: $0, name: $0.lastPathComponent, origin: .photos) } }
        })
    }

    /// Adds picked items (web `handleFilesAdded`): as many as fit, each a loading slot until its file arrives; the rest
    /// are refused, and the rest of the pick is not examined. A pick the web refuses at once (`AttachmentPick.refusal`)
    /// takes no slot. One refused only once it loads (a type or size the intake finds, a failed load) is refused then.
    /// Clears the last `attachmentMessage`.
    func addPicks(_ picks: [AttachmentPick]) {
        guard isEditable, !picks.isEmpty else { return }
        clearAttachmentMessage()
        let free = remainingAttachmentSlots
        guard free > 0 else {
            // Web: the whole pick is refused with this line. An article's is its own (the web's goes on to offer an inline
            // image, which iOS cannot add yet).
            attachmentMessage = isArticle ? "Articles support one cover image. Remove it first." : "Maximum \(ComposeRules.maxAttachments) files allowed"
            return
        }
        let intake = self.intake
        var admitted = 0
        for pick in picks {
            guard admitted < free else {
                // Web: the rest of the pick is not examined.
                reject(.maxFiles)
                break
            }
            if let refusal = pick.refusal {
                reject(refusal)
                continue
            }
            admitted += 1
            let id = UUID()
            attachments.append(Attachment(id: id, file: nil, expected: pick.expected))
            loadTasks[id] = Task { [weak self] in
                let outcome = await intake.accept(await pick.load(), expected: pick.expected)
                guard let self else {
                    // The composer is gone: nothing holds the file.
                    if case .success(let file) = outcome { try? FileManager.default.removeItem(at: file.fileURL) }
                    return
                }
                self.finishLoading(id, outcome)
            }
        }
        if admitted > 0 {
            attachmentsDidChange()
        } else if case .failed = phase {
            // Nothing was added, so a kept post still matches the draft: only the refusal line replaces the failure's.
            phase = .editing
        }
    }

    /// Takes an item out of the draft (a loading one too) and deletes its file. Clears `attachmentMessage`.
    func removeAttachment(_ id: Attachment.ID) {
        guard isEditable, let index = attachments.firstIndex(where: { $0.id == id }) else { return }
        let removed = attachments.remove(at: index)
        loadTasks.removeValue(forKey: id)?.cancel()
        if let url = removed.fileURL { Self.deleteFile(url) }
        clearAttachmentMessage()
        attachmentsDidChange()
    }

    /// The sheet went away (the view calls `cancelPublish()` first): loads stop, and the draft's files are deleted, at
    /// once or when a publish under way ends. After a publish succeeded nothing is deleted: its files are
    /// `LocalPostsModel`'s.
    func discard() {
        isDiscarded = true
        for task in loadTasks.values { task.cancel() }
        loadTasks = [:]
        deleteDiscardedFiles()
        // An emptied or swiped-away composer leaves no stale draft; one with something in it keeps what was saved (the
        // session ended under it, say). Discard and Publish have removed it already. An edit has no draft to forget.
        if let current = currentDraft, !current.hasContent { drafts?.remove(pubky: viewer) }
    }

    /// While a publish runs its files are in use, and after one succeeded they are local display's: only a draft's go.
    private func deleteDiscardedFiles() {
        guard isDiscarded, isEditable else { return }
        let files = attachments.compactMap(\.fileURL)
        attachments = []
        files.forEach(Self.deleteFile)
    }

    /// A publish prepared a picked original: the draft item holds the sanitized file from now on, and the original
    /// (which can carry GPS) is deleted. An item that is gone has its new file deleted instead.
    private func didPrepare(_ id: Attachment.ID, _ image: PreparedImage) {
        guard let index = attachments.firstIndex(where: { $0.id == id }) else {
            Self.deleteFile(image.fileURL)
            return
        }
        if case .original(let url)? = attachments[index].file { Self.deleteFile(url) }
        attachments[index].file = .prepared(image)
    }

    /// A picked item's file arrived and the intake checked it, or its load failed. The slot may be gone (removed,
    /// discarded): then the file is deleted and nothing is reported (the intake already deleted a refused pick's files).
    private func finishLoading(_ id: Attachment.ID, _ outcome: Result<MediaAttachment, AttachmentRejection>) {
        loadTasks[id] = nil
        guard let index = attachments.firstIndex(where: { $0.id == id }) else {
            if case .success(let file) = outcome { Self.deleteFile(file.fileURL) }
            return
        }
        switch outcome {
        case .success(let file):
            attachments[index].file = file
        case .failure(let reason):
            attachments.remove(at: index)
            reject(reason)
        }
    }

    private func reject(_ reason: AttachmentRejection) {
        if let index = rejections.firstIndex(where: { $0.reason == reason }) {
            rejections[index].count += 1
        } else {
            rejections.append((reason: reason, count: 1))
        }
        // An article's cover is an image, so its line lists the image types only (web `ARTICLE_SUPPORTED_FILE_TYPES`).
        let acceptsFiles = intake.acceptsFiles && !isArticle
        attachmentMessage = rejections.map { Self.rejectionLine($0.reason, count: $0.count, limit: attachmentLimit, acceptsFiles: acceptsFiles) }.joined(separator: "\n")
    }

    private func clearAttachmentMessage() {
        rejections = []
        attachmentMessage = nil
    }

    private static func deleteFile(_ url: URL) {
        try? FileManager.default.removeItem(at: url)
    }

    // MARK: Publishing

    /// Post. Starts a publish in a task the model keeps, so `cancelPublish()` can stop it, and returns that task; does
    /// nothing (nil) while a publish is under way or when Post is disabled. On failure the phase is `.failed`, the
    /// draft stays and the `prepared` rules above apply; on success `published` is set and the phase is `.published`.
    @discardableResult
    func startPublish() -> Task<Void, Never>? {
        guard canPublish else { return nil }
        // The web toasts the blocker and writes nothing.
        if isArticle, let blocker = ArticleRules.blocker(inBody: text, author: writes.service.pubky, keptSlots: keptAttachmentSlots) {
            articleMessage = blocker.message
            return nil
        }
        phase = .publishing
        mentions.dismiss()
        clearAttachmentMessage()
        let task = Task { await run() }
        publishTask = task
        return task
    }

    /// `startPublish()`, then waits for it to end.
    func publish() async {
        await startPublish()?.value
    }

    /// Stops the publish under way (the sheet closed, the session ended): no new step starts. A call already handed
    /// to the SDK may still land, and what landed stays (nothing is rolled back on a cancel).
    func cancelPublish() {
        publishTask?.cancel()
    }

    /// One publish, inside a background activity. If the background time runs out, the publish is cancelled, then
    /// the activity ends, and the generic copy is shown.
    private func run() async {
        backgroundToken = backgroundActivity.begin(name: "app.pubky.mobile.publish") { [weak self] in
            self?.backgroundTimeExpired()
        }
        if case .edit(let original) = context {
            await publishEdit(of: original)
        } else if attachments.isEmpty {
            await publishText()
        } else {
            await publishWithPhotos()
        }
        endBackgroundActivity()
        publishTask = nil
        deleteDiscardedFiles()
    }

    /// Text only: prepare (unless a retry already has the object), publish, write the tags. A failure keeps the object.
    private func publishText() async {
        let post: PreparedPost
        if let prepared {
            post = prepared
        } else {
            do {
                if isArticle {
                    post = try writes.prepareArticle(title: articleTitle, body: text, explicitTags: explicitTags)
                } else {
                    post = try writes.prepare(content: text, replyingTo: parentReference, reposting: repostTarget, explicitTags: explicitTags)
                }
            } catch {
                phase = .failed(.write(error))
                return
            }
            prepared = post
        }

        guard !Task.isCancelled else {
            phase = .failed(.cancelled)
            return
        }
        do {
            try await writes.publish(post)
        } catch {
            phase = .failed(.write(error))
            return
        }
        // The homeserver accepted the post: the draft is spent before the tags, which a kill could cut short.
        postAccepted = true
        drafts?.remove(pubky: viewer)
        let outcome = await writes.writeTags(for: post)
        await finish(post, tags: outcome, uploads: [])
    }

    /// With photos: re-sends the kept post when the last attempt's outcome is unknown, else prepares and uploads every
    /// photo and the post (new ids; a photo prepared before is not re-encoded).
    private func publishWithPhotos() async {
        let result: MediaPublishResult
        do {
            if let prepared {
                result = try await media.resend(prepared, attachments: preparedUploads)
            } else {
                let ids = attachments.map(\.id)
                let files = attachments.compactMap(\.file)
                result = try await media.publish(content: text, replyingTo: parentReference, reposting: repostTarget, explicitTags: explicitTags, articleTitle: isArticle ? articleTitle : nil, attachments: files) { index, image in
                    await self.didPrepare(ids[index], image)
                }
            }
        } catch {
            switch error {
            case .failed(let failure):
                // An upload failed or the post was refused (and rolled back): the next tap starts over.
                dropPrepared()
                phase = .failed(failure)
            case .postOutcomeUnknown(let failure, let post, let uploads):
                // The post may have landed: the next tap re-sends this one, not a duplicate.
                prepared = post
                preparedUploads = uploads
                phase = .failed(failure)
            case .cancelled:
                phase = .failed(.cancelled)
            }
            return
        }
        await finish(result.post, tags: result.tags, uploads: result.attachments)
    }

    /// The post landed: it is recorded locally (with its photos' files, which are local display's from now on). A plain
    /// repost's tags went on the original, so they show there; any other post carries its own.
    private func finish(_ post: PreparedPost, tags: TagWriteOutcome, uploads: [UploadedAttachment]) async {
        // The homeserver accepted it: the draft is spent. (A text post removed it right after its PUT; one with photos
        // gets here when its uploads, post and tags are all done.)
        postAccepted = true
        drafts?.remove(pubky: viewer)
        if post.isPlainRepost { tagWrites?.showWritten(tags.written, on: post.tagTargetURI) }
        let local = await localPosts.record(post, writtenTags: tags.written, author: author, parentReplyCount: parent?.post.counts.replies, attachments: uploads, original: original.map { EmbeddedPost($0) })
        dropPrepared()
        published = Published(post: local, tags: tags)
        phase = .published
    }

    private func backgroundTimeExpired() {
        publishTask?.cancel()
        endBackgroundActivity()
    }

    private func endBackgroundActivity() {
        guard let token = backgroundToken else { return }
        backgroundToken = nil
        backgroundActivity.end(token)
    }

    private var parentReference: (author: String, id: String)? {
        parent.map { (author: $0.details.author, id: $0.details.id) }
    }

    private var repostTarget: RepostTarget? {
        original.map { RepostTarget(author: $0.details.author, id: $0.details.id, kind: $0.details.kind) }
    }

    // MARK: Internals

    /// The text or the tags changed: what was prepared no longer matches, a failure no longer applies, and
    /// the hashtag chips follow. Ignored while publishing (the text is read-only then).
    private func contentDidChange() {
        guard isEditable else { return }
        dropPrepared()
        if case .failed = phase { phase = .editing }
        articleMessage = nil
        characterCount = ComposeRules.length(text)
        hasText = ComposeRules.specsCharacterCount(text) > 0
        let extracted = isArticle ? ArticleRules.hashtagLabels(inBody: text) : ComposeRules.hashtagLabels(in: text)
        let merged = ComposeRules.mergeTagLabels(explicit: explicitTags, extracted: extracted, max: ComposeRules.maxTags)
        let derived = Array(merged.dropFirst(explicitTags.count))
        if derived != derivedTags { derivedTags = derived }
    }

    /// A photo was added or removed: what was prepared no longer matches, and a failure no longer applies.
    private func attachmentsDidChange() {
        dropPrepared()
        if case .failed = phase { phase = .editing }
    }

    /// The next publish prepares a new post (and uploads its photos again).
    private func dropPrepared() {
        prepared = nil
        preparedUploads = []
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
