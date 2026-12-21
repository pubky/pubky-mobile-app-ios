import SwiftUI

/// The parts of the article editor, shown one at a time like the web's phone tabs (`ArticleComposerTabs`).
enum ArticleSection: String, CaseIterable, Identifiable {
    case content, title, header, preview

    var id: String { rawValue }

    var label: String {
        switch self {
        case .content: return "Content"
        case .title: return "Title"
        case .header: return "Header"
        case .preview: return "Preview"
        }
    }
}

/// The web's icon-only tabs as a segmented control with text labels.
struct ArticleSectionPicker: View {
    @Binding var selection: ArticleSection
    let sections: [ArticleSection]

    var body: some View {
        Picker("Article sections", selection: $selection) {
            ForEach(sections) { section in
                Text(section.label).tag(section)
            }
        }
        .pickerStyle(.segmented)
        .accessibilityLabel("Article sections")
        .accessibilityIdentifier(AccessibilityID.composerArticleSections)
    }
}

/// The markdown body (web `InitializedMDXEditor` in markdown mode), with the warning under it when the limit is near.
struct ArticleBodySection: View {
    @Bindable var model: ComposerModel

    var body: some View {
        VStack(alignment: .leading, spacing: Spacing.s2) {
            ComposerTextView(
                text: $model.text,
                selection: $model.selection,
                isFocused: $model.isFocused,
                placeholder: "Start writing your masterpiece",
                isEditable: model.isEditable,
                maxLength: model.textMaxLength,
                accessibilityIdentifier: AccessibilityID.composerArticleBody
            )
            if let warning = model.articleLengthWarning {
                Text(warning.message)
                    .font(PubkyFont.caption)
                    .foregroundStyle(warning == .reached ? Color.baseDestructive : Color.baseMutedForeground)
                    .fixedSize(horizontal: false, vertical: true)
                    .accessibilityIdentifier(AccessibilityID.composerArticleLengthWarning)
            }
        }
    }
}

/// The title (web `text-2xl font-bold` input). The model refuses what goes past its limit; the field keeps its own copy
/// of the text and takes the model's answer back, because a `TextField` whose binding quietly keeps the old value would
/// go on showing the refused character.
struct ArticleTitleField: View {
    let model: ComposerModel

    @State private var text: String
    @FocusState private var isFieldFocused: Bool

    init(model: ComposerModel) {
        self.model = model
        _text = State(initialValue: model.articleTitle)
    }

    var body: some View {
        TextField("Title", text: $text)
            .font(.custom(PubkyFont.Family.bold, size: 24, relativeTo: .title2))
            .foregroundStyle(Color.baseForeground)
            .disabled(!model.isEditable)
            .focused($isFieldFocused)
            // The body's text view and this field would both ask for the keyboard.
            .onChange(of: isFieldFocused) { _, focused in
                if focused { model.isFocused = false }
            }
            .onChange(of: text) { _, typed in
                guard typed != model.articleTitle else { return }
                model.articleTitle = typed
                if model.articleTitle != typed { text = model.articleTitle }
            }
            .onChange(of: model.articleTitle) { _, current in
                if current != text { text = current }
            }
            .accessibilityIdentifier(AccessibilityID.composerArticleTitle)
    }
}

/// The cover (web `PostInputAttachments` with `ARTICLE_COVER_MAX_FILES = 1`): a card with Add image while there is
/// none, then a 16:9 picture with Remove image.
struct ArticleCoverSlot: View {
    let model: ComposerModel
    let pickCover: () -> Void

    var body: some View {
        if let cover = model.attachments.first {
            filled(cover)
        } else {
            empty
        }
    }

    private var empty: some View {
        RoundedRectangle(cornerRadius: 8)
            .fill(Color.baseCard)
            .frame(height: 128)
            .overlay {
                Button(action: addCover) {
                    Label { Text("Add image") } icon: { Image(.iconPicture).resizable() }
                }
                .buttonStyle(.pubky(.secondary, size: .small, fullWidth: false))
                .disabled(!model.canAddAttachments)
                .accessibilityIdentifier(AccessibilityID.composerCoverAdd)
            }
    }

    private func filled(_ cover: ComposerModel.Attachment) -> some View {
        Color.baseSecondary
            .aspectRatio(16 / 9, contentMode: .fit)
            .overlay {
                if let url = cover.fileURL {
                    CachedAsyncImage(url: url, points: 360) { phase in
                        switch phase {
                        case .success(let image): image.resizable().scaledToFill()
                        case .empty: ProgressView().tint(Color.baseMutedForeground)
                        case .failure: Image(.iconPicture).resizable().frame(width: 24, height: 24).foregroundStyle(Color.baseMutedForeground)
                        @unknown default: EmptyView()
                        }
                    }
                } else {
                    ProgressView().tint(Color.baseMutedForeground)
                }
            }
            .clipShape(RoundedRectangle(cornerRadius: 8))
            .accessibilityElement(children: .ignore)
            .accessibilityLabel(cover.isLoading ? "Loading cover image" : "Cover image")
            .accessibilityIdentifier(AccessibilityID.composerCover)
            .overlay {
                Button {
                    model.removeAttachment(cover.id)
                } label: {
                    Label { Text("Remove image") } icon: { Image(.iconTrash2).resizable() }
                }
                .buttonStyle(.pubky(.secondary, size: .small, fullWidth: false))
                .disabled(!model.isEditable)
                .accessibilityIdentifier(AccessibilityID.composerCoverRemove)
            }
    }

    private func addCover() {
        #if DEBUG
        // `-uiArticleSampleCover`: a photo as if picked (the system picker cannot be driven from a UI test).
        if DebugFixture.addsArticleSampleCover {
            model.addAttachments([{ DebugFixture.sampleImage() }])
            return
        }
        #endif
        pickCover()
    }
}

/// What the article will look like once published (web `ArticleComposerPreview`): the title, the cover and the body
/// through the reader's own renderer. Links in it do nothing.
struct ArticleComposerPreview: View {
    let title: String
    /// The markdown body.
    let text: String
    let coverURL: URL?
    let attachments: [NexusFileDetails]
    let endpoints: NexusEndpoints

    var body: some View {
        let trimmedTitle = title.trimmingCharacters(in: .whitespacesAndNewlines)
        let hasBody = !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        VStack(alignment: .leading, spacing: Spacing.s4) {
            if trimmedTitle.isEmpty {
                Text("Untitled article")
                    .font(.custom(PubkyFont.Family.bold, size: 30, relativeTo: .title))
                    .foregroundStyle(Color.baseMutedForeground)
                    .fixedSize(horizontal: false, vertical: true)
                    .accessibilityAddTraits(.isHeader)
            } else {
                Text(trimmedTitle)
                    .font(.custom(PubkyFont.Family.bold, size: 30, relativeTo: .title))
                    .foregroundStyle(Color.baseForeground)
                    .fixedSize(horizontal: false, vertical: true)
                    .accessibilityAddTraits(.isHeader)
            }
            if let coverURL {
                Color.baseSecondary
                    .aspectRatio(16 / 9, contentMode: .fit)
                    .overlay {
                        CachedAsyncImage(url: coverURL, points: 360) { phase in
                            switch phase {
                            case .success(let image): image.resizable().scaledToFill()
                            case .empty: ProgressView().tint(Color.baseMutedForeground)
                            case .failure: Image(.iconPicture).resizable().frame(width: 24, height: 24).foregroundStyle(Color.baseMutedForeground)
                            @unknown default: EmptyView()
                            }
                        }
                    }
                    .clipShape(RoundedRectangle(cornerRadius: 8))
                    .accessibilityLabel("Cover image")
            }
            if hasBody {
                MarkdownBlocksView(items: PostRenderCache.shared.blockItems(fromMarkdown: text), attachments: attachments, endpoints: endpoints)
            } else {
                Text("Nothing to preview yet.")
                    .font(PostTextView.compactFont)
                    .foregroundStyle(Color.baseMutedForeground)
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        // The published renderer routes links in the app; here they must not leave the composer.
        .environment(\.postLinkHandler, .none)
        .environment(\.openURL, OpenURLAction { _ in .handled })
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(AccessibilityID.composerArticlePreview)
    }
}
