import PhotosUI
import SwiftUI

/// Owns one composer per presentation: `MainView` presents this from `.sheet(item:)`, so every time the
/// sheet opens it gets a fresh model, and dismissing throws it away.
struct ComposerScreen: View {
    let endpoints: NexusEndpoints
    /// Called once when a publish succeeds, just before the sheet closes: the app shows its banner.
    let onPublished: (ComposerModel.Published) -> Void

    @State private var model: ComposerModel

    init(
        context: ComposeContext,
        nexus: NexusRepository,
        writes: PostWriteService,
        mediaWrites: MediaWriteService,
        backgroundActivity: any BackgroundActivity,
        localPosts: LocalPostsModel,
        localProfile: LocalProfileModel,
        tagWrites: TagModel,
        editedPosts: EditedPostsModel,
        drafts: (any ComposerDraftStore)?,
        draft: ComposerDraft?,
        viewer: String,
        profile: ProfileState,
        onPublished: @escaping (ComposerModel.Published) -> Void
    ) {
        endpoints = nexus.endpoints
        self.onPublished = onPublished
        var known: NexusUserDetails?
        if case .loaded(let userProfile) = profile { known = NexusUserDetails(profile: userProfile) }
        _model = State(initialValue: ComposerModel(
            context: context,
            writes: writes,
            media: mediaWrites,
            backgroundActivity: backgroundActivity,
            localPosts: localPosts,
            mentions: MentionSearchModel(repository: nexus, viewer: viewer),
            localProfile: localProfile,
            tagWrites: tagWrites,
            editedPosts: editedPosts,
            drafts: drafts,
            draft: draft,
            author: known,
            loadAuthor: { try? await nexus.fetchUserDetails([viewer], viewer: viewer)[viewer] }
        ))
    }

    var body: some View {
        ComposerView(model: model, endpoints: endpoints, onPublished: onPublished)
            #if DEBUG
            .task {
                // `-uiAttachSampleImage`: a photo, as if picked, for the UI journey.
                if DebugFixture.attachesSampleImage, model.attachments.isEmpty {
                    model.addAttachments([{ DebugFixture.sampleImage() }])
                }
                // `-uiAttachSampleFiles`: a video as if from Photos, a WAV and a PDF as if from Files.
                if DebugFixture.attachesSampleFiles, model.attachments.isEmpty {
                    model.addPicks(DebugFixture.sampleFilePicks())
                }
            }
            #endif
    }
}

/// The composer sheet (web `PostInput` / `DialogReply`): a navigation bar with Cancel and Post, the parent
/// post for a reply, the viewer's avatar beside a growing text view, the draft's photos, the tags row, and above
/// the keyboard the mention suggestions or the toolbar. Renders `ComposerModel`; every decision is the model's.
struct ComposerView: View {
    @Bindable var model: ComposerModel
    let endpoints: NexusEndpoints
    var onPublished: (ComposerModel.Published) -> Void = { _ in }

    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var scenePhase
    @Environment(LocalPostsModel.self) private var localPosts: LocalPostsModel?
    @Environment(ModerationModel.self) private var moderation: ModerationModel?
    @State private var showsDiscard = false
    @State private var showsPhotoPicker = false
    @State private var showsFileImporter = false
    /// The part of the article being edited, while `model.isArticle`.
    @State private var articleSection: ArticleSection = .content
    /// What the picker hands over; emptied once passed to the model, so the next pick starts from nothing.
    @State private var pickedPhotos: [PhotosPickerItem] = []
    @FocusState private var isTagFieldFocused: Bool

    /// Avatar diameter, and so the text's leading offset for what hangs under it.
    private let avatarSize: CGFloat = 40

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 0) {
                    if let parent = model.parent {
                        ComposerParentPreview(post: parent, endpoints: endpoints).equatable()
                    }
                    if model.isArticle {
                        articleEditor
                    } else {
                        HStack(alignment: .top, spacing: Spacing.s3) {
                            AvatarView(url: authorAvatarURL, name: model.author?.name, size: avatarSize, pubky: model.author?.id)
                            ComposerTextView(
                                text: $model.text,
                                selection: $model.selection,
                                isFocused: $model.isFocused,
                                placeholder: model.placeholder,
                                isEditable: model.isEditable,
                                maxLength: model.textMaxLength,
                                accessibilityIdentifier: AccessibilityID.composerText
                            )
                            // Centre the first line on the avatar.
                            .padding(.top, 10)
                        }
                        if !model.attachments.isEmpty {
                            ComposerAttachmentsRow(model: model)
                                .padding(.top, Spacing.s4)
                                .padding(.leading, avatarSize + Spacing.s3)
                        }
                        // An edit leaves the post's files as they are: shown, not changeable. One element, so neither a
                        // tap nor VoiceOver plays or opens them.
                        if model.isEdit, !model.editFiles.isEmpty {
                            MediaAttachmentsView(files: model.editFiles, endpoints: endpoints, showsAll: true)
                                .allowsHitTesting(false)
                                .accessibilityElement(children: .ignore)
                                .accessibilityLabel("Attached: \(model.editFiles.map(\.name).formatted(.list(type: .and)))")
                                .accessibilityIdentifier(AccessibilityID.composerEditAttachments)
                                .padding(.top, Spacing.s4)
                                .padding(.leading, avatarSize + Spacing.s3)
                        }
                    }
                    // Web `PostInput` shows the post being reposted under the text. Read-only, like the reply's parent:
                    // one element, so neither a tap nor VoiceOver opens the card or its links behind the sheet.
                    if let original = model.original {
                        RepostPreviewCard(original: EmbeddedPost(original), endpoints: endpoints)
                            .allowsHitTesting(false)
                            .accessibilityElement(children: .ignore)
                            .accessibilityLabel(ComposerParentContent.spokenRepostLabel(for: original, moderated: moderation?.isBlurred(original) == true))
                            .accessibilityIdentifier(AccessibilityID.composerRepostPreview)
                            .padding(.top, Spacing.s4)
                            .padding(.leading, avatarSize + Spacing.s3)
                    }
                    if model.isTaggable {
                        // An article has no avatar beside its editor: its tags line up with the editor (web `PostInput`).
                        ComposerTagsRow(model: model, isFieldFocused: $isTagFieldFocused)
                            .padding(.top, Spacing.s4)
                            .padding(.leading, model.isArticle ? 0 : avatarSize + Spacing.s3)
                    }
                }
                .padding(.horizontal, Spacing.s4)
                .padding(.top, Spacing.s4)
                .padding(.bottom, Spacing.s6)
                .frame(maxWidth: .infinity, minHeight: 240, alignment: .topLeading)
                // Empty space below the text puts the caret back in it; behind the content, so the tag field
                // and chips keep their own taps.
                .background { Color.clear.contentShape(Rectangle()).onTapGesture { model.isFocused = true } }
            }
            .scrollDismissesKeyboard(.interactively)
            .background(Color.baseBackground)
            .safeAreaInset(edge: .top, spacing: 0) {
                if model.isArticle {
                    ArticleSectionPicker(selection: $articleSection, sections: articleSections)
                        .padding(.horizontal, Spacing.s4)
                        .padding(.vertical, Spacing.s2)
                        .background(Color.baseBackground)
                }
            }
            .safeAreaInset(edge: .bottom, spacing: 0) {
                ComposerAccessoryBar(model: model, endpoints: endpoints, pickFiles: { showsFileImporter = true }, pickPhotos: { showsPhotoPicker = true })
            }
            .navigationTitle(model.screenTitle)
            .navigationBarTitleDisplayMode(.inline)
            .toolbarBackground(Color.baseBackground, for: .navigationBar)
            .toolbar { toolbar }
        }
        .presentationDetents([.large])
        .presentationBackground(Color.baseBackground)
        .interactiveDismissDisabled(model.hasContent || model.isPublishing)
        .confirmationDialog(model.discardTitle, isPresented: $showsDiscard, titleVisibility: .visible) {
            Button("Discard", role: .destructive) {
                model.discardDraft()
                dismiss()
            }
            .accessibilityIdentifier(AccessibilityID.composerDiscardButton)
            // No `.cancel` role: iOS 26 shows this dialog as a popover, which leaves out cancel-role buttons.
            Button("Keep editing") {}
                .accessibilityIdentifier(AccessibilityID.composerKeepEditingButton)
        }
        .sensoryFeedback(.success, trigger: model.published)
        .onChange(of: model.published) { _, published in
            guard let published else { return }
            onPublished(published)
            dismiss()
        }
        // One search per keystroke: the text and the caret it moved to arrive together.
        .onChange(of: model.mentionInput) { _, _ in model.syncMentions() }
        // The draft is kept when the app leaves the foreground: inactive covers the app switcher, background the home
        // gesture and the lock. Not on every keystroke: the system ends apps in the background, and an article of 50 kB is
        // not worth encoding on each key.
        .onChange(of: scenePhase) { _, phase in
            if phase != .active { model.saveDraft() }
        }
        // Back on the body, the keyboard comes back with it.
        .onChange(of: articleSection) { _, section in
            if section == .content { model.isFocused = true }
        }
        .onChange(of: model.inlineMessage) { _, message in
            if let message { AccessibilityNotification.Announcement(message).post() }
        }
        // The system picker: images, and with `postFileAttachments` videos; HEIC and ProRAW handed over as JPEG (specs has
        // no HEIC or DNG type), and an HEVC video as H.264.
        .photosPicker(
            isPresented: $showsPhotoPicker,
            selection: $pickedPhotos,
            maxSelectionCount: model.remainingAttachmentSlots,
            matching: pickerFilter,
            preferredItemEncoding: .compatible
        )
        .onChange(of: pickedPhotos) { _, items in
            guard !items.isEmpty else { return }
            pickedPhotos = []
            model.addPicks(items.map { AttachmentPick.photosItem($0, acceptsVideos: model.photosAcceptVideos) })
        }
        // Files offers the types in the table (`AttachmentTypes`) and what conforms to them (Markdown is plain text); the
        // exact-type check on the picked file's name refuses what the table does not name.
        .fileImporter(isPresented: $showsFileImporter, allowedContentTypes: AttachmentTypes.importableTypes(), allowsMultipleSelection: true) { result in
            // A cancel or an error picks nothing, as closing the web's file chooser does.
            guard case .success(let urls) = result, !urls.isEmpty else { return }
            model.addPicks(urls.map { AttachmentPick.document($0) })
        }
        .task { await model.loadAuthor() }
        // Closed (or the session ended): no new publish step starts, and a draft's photos are deleted.
        .onDisappear {
            model.cancelPublish()
            model.discard()
        }
        .preferredColorScheme(.dark)
        .tint(Color.baseBrand)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(AccessibilityID.composerScreen)
    }

    // MARK: Toolbar

    @ToolbarContentBuilder
    private var toolbar: some ToolbarContent {
        // On iOS 26 toolbar items sit on a shared glass background; the outline and brand capsules bring their own.
        if #available(iOS 26, *) {
            ToolbarItem(placement: .cancellationAction) { cancelButton }
                .sharedBackgroundVisibility(.hidden)
            ToolbarItem(placement: .confirmationAction) { ComposerPostButton(model: model) }
                .sharedBackgroundVisibility(.hidden)
        } else {
            ToolbarItem(placement: .cancellationAction) { cancelButton }
            ToolbarItem(placement: .confirmationAction) { ComposerPostButton(model: model) }
        }
    }

    /// Cancel as the Figma outline button, not a bar button in the brand tint: the design system has no green text
    /// buttons.
    private var cancelButton: some View {
        Button(action: cancel) {
            Text("Cancel")
                // The toolbar proposes a narrow width; the label stays on one line.
                .fixedSize()
        }
        .buttonStyle(.pubky(.outline, size: .small, fullWidth: false))
        .disabled(model.isPublishing)
        .accessibilityIdentifier(AccessibilityID.composerCancelButton)
    }

    // MARK: Actions

    /// Nothing to lose closes at once; otherwise ask first.
    private func cancel() {
        if model.hasContent {
            showsDiscard = true
        } else {
            model.discardDraft()
            dismiss()
        }
    }

    /// What the Photo Library shows: photos, and with `postFileAttachments` videos too (not for an article's cover).
    private var pickerFilter: PHPickerFilter {
        model.photosAcceptVideos ? .any(of: [.images, .videos]) : .images
    }

    /// The article editor: one part at a time, chosen by the picker pinned above (web `ArticleComposerTabs`).
    @ViewBuilder
    private var articleEditor: some View {
        switch articleSection {
        case .content:
            ArticleBodySection(model: model)
        case .title:
            ArticleTitleField(model: model)
        case .header:
            ArticleCoverSlot(model: model) { showsPhotoPicker = true }
        case .preview:
            ArticleComposerPreview(title: model.articleTitle, text: model.text, coverURL: previewCoverURL, attachments: model.editFiles, endpoints: endpoints)
        }
    }

    /// Header is the cover's place: without photos there is none, and an edit does not change the cover.
    private var articleSections: [ArticleSection] {
        FeatureFlags.postAttachments && !model.isEdit ? ArticleSection.allCases : ArticleSection.allCases.filter { $0 != .header }
    }

    /// The cover the published article will show: its picture, unless the body uses that slot inline (the card's rule).
    /// An edit keeps the post's own cover, the first of its files.
    private var previewCoverURL: URL? {
        let article = ArticleContent(title: model.articleTitle, body: model.text)
        if model.isEdit {
            return ArticleCardView.coverURL(attachments: model.editFiles, article: article, path: { $0.main }, endpoints: endpoints, localFile: { localPosts?.localFileURL(for: $0) })
        }
        guard let url = model.attachments.first?.fileURL, !article.referencesSlotZero else { return nil }
        return url
    }

    private var authorAvatarURL: URL? {
        guard let author = model.author, author.image != nil else { return nil }
        return endpoints.avatarURL(pubky: author.id, indexedAt: author.indexedAt)
    }
}

/// Post, as the brand capsule of the Figma action button; a spinner replaces the label while publishing.
private struct ComposerPostButton: View {
    let model: ComposerModel

    var body: some View {
        Button {
            // Text still being composed by an input method is not in the model until it is committed.
            UIApplication.shared.sendAction(#selector(ComposerUITextView.commitComposition(_:)), to: nil, from: nil, for: nil)
            model.startPublish()
        } label: {
            Text(model.publishLabel)
                // The toolbar proposes the width of "Post": the longer label would truncate to "Rep…".
                .fixedSize()
                .opacity(model.isPublishing ? 0 : 1)
                .overlay {
                    if model.isPublishing { ProgressView().tint(Color.basePrimaryForeground) }
                }
        }
        .buttonStyle(.pubky(.action, size: .small, fullWidth: false))
        // While publishing the button keeps its full colour (the spinner says why it does nothing).
        .disabled(!model.canPublish && !model.isPublishing)
        .accessibilityLabel(model.postAccessibilityLabel)
        .accessibilityIdentifier(AccessibilityID.composerPostButton)
    }
}
