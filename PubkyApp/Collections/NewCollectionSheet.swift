import PhotosUI
import SwiftUI
import UIKit

/// The New Collection flow as a sheet: the first-time intro, then the form (web `DialogCollectionsIntro` and
/// `DialogCollectionForm`). Owns its `NewCollectionModel`, made when the sheet first draws (the `LazyModel` pattern: a
/// sheet's content closure runs again whenever the screen under it updates). `onCreated` gets the new collection; the
/// screen that presented the sheet closes it and opens the collection.
struct NewCollectionSheet: View {
    let needsIntro: Bool
    let collections: LocalCollectionsModel
    let onCreated: (TimelinePost) -> Void

    @State private var lazyModel = LazyModel<NewCollectionModel>()

    var body: some View {
        NewCollectionFlow(model: lazyModel { NewCollectionModel(needsIntro: needsIntro, collections: collections) }, onCreated: onCreated)
    }
}

private struct NewCollectionFlow: View {
    @Bindable var model: NewCollectionModel
    let onCreated: (TimelinePost) -> Void

    @Environment(\.dismiss) private var dismiss
    @State private var showsPhotoPicker = false
    /// What the picker hands over; cleared once passed to the model, so the next pick arrives even if it is the same.
    @State private var pickedPhoto: PhotosPickerItem?

    var body: some View {
        ScrollView {
            switch model.step {
            case .intro: intro
            case .form: form
            }
        }
        // The step's buttons stay at the bottom of the screen, above the keyboard while a field has it; the fields scroll.
        .safeAreaInset(edge: .bottom, spacing: 0) {
            Group {
                switch model.step {
                case .intro: introActions
                case .form: formActions
                }
            }
            .padding(.horizontal, Spacing.s6)
            .padding(.vertical, Spacing.s4)
            .background(Color.baseBackground)
        }
        .scrollBounceBehavior(.basedOnSize)
        .scrollDismissesKeyboard(.interactively)
        .background(Color.baseBackground)
        .presentationDetents([.large])
        .presentationBackground(Color.baseBackground)
        .interactiveDismissDisabled(model.isSaving)
        .preferredColorScheme(.dark)
        .tint(Color.baseBrand)
        .onChange(of: model.name) { model.capFields() }
        .onChange(of: model.description) { model.capFields() }
        // The system picker: one image, HEIC handed over as JPEG (as the composer's and Edit profile's).
        .photosPicker(isPresented: $showsPhotoPicker, selection: $pickedPhoto, matching: .images, preferredItemEncoding: .compatible)
        .onChange(of: pickedPhoto) { _, item in
            guard let item else { return }
            pickedPhoto = nil
            Task { await model.pickCover { try? await item.loadTransferable(type: PickedImageFile.self)?.url } }
        }
        // A picked original can carry GPS: it goes when the sheet does.
        .onDisappear { model.discard() }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(AccessibilityID.newCollectionSheet)
    }

    // MARK: Intro

    private var intro: some View {
        VStack(alignment: .leading, spacing: Spacing.s6) {
            title("Welcome to Collections")
            Text("Save posts worth keeping. Collect the best content from your network. Curate ideas, filter signal from noise, and share what matters.")
                .font(.custom(PubkyFont.Family.regular, size: 16, relativeTo: .body))
                .foregroundStyle(Color.baseSecondaryForeground)
                .fixedSize(horizontal: false, vertical: true)
            if let illustration = Self.illustration {
                Image(uiImage: illustration)
                    .resizable()
                    .scaledToFit()
                    .frame(width: 192, height: 192)
                    .frame(maxWidth: .infinity)
                    .accessibilityLabel("Collections")
            }
            Text("Please note: collections are public and discoverable.")
                .font(.custom(PubkyFont.Family.regular, size: 14, relativeTo: .subheadline))
                .foregroundStyle(Color.baseMutedForeground)
                .fixedSize(horizontal: false, vertical: true)
        }
        .padding(Spacing.s6)
    }

    private var introActions: some View {
        VStack(spacing: Spacing.s3) {
            Button("Continue") { model.continueToForm() }
                .buttonStyle(.pubky(.action, size: .large))
                .accessibilityIdentifier(AccessibilityID.collectionsIntroContinue)
            Button("Cancel") { dismiss() }
                .buttonStyle(.pubky(.outline, size: .large))
                .accessibilityIdentifier(AccessibilityID.collectionsIntroCancel)
        }
    }

    /// The web's `public/images/collections-onboarding.webp`; the system decodes WebP. Nil when it cannot be read.
    private static let illustration: UIImage? = {
        guard let url = Bundle.main.url(forResource: "collections-onboarding", withExtension: "webp") else { return nil }
        return UIImage(contentsOfFile: url.path(percentEncoded: false))
    }()

    // MARK: Form

    private var form: some View {
        VStack(alignment: .leading, spacing: Spacing.s6) {
            title("New Collection")
            FormField(label: "TITLE", error: model.titleError, height: 56) {
                TextField("Name your collection", text: $model.name)
                    .autocorrectionDisabled()
                    .submitLabel(.done)
                    .disabled(model.isSaving)
                    .accessibilityLabel("Title")
                    .accessibilityIdentifier(AccessibilityID.collectionFormName)
            }
            FormField(label: "DESCRIPTION", error: nil, height: 56) {
                TextField("What will people find here?", text: $model.description)
                    .submitLabel(.done)
                    .disabled(model.isSaving)
                    .accessibilityLabel("Description")
                    .accessibilityIdentifier(AccessibilityID.collectionFormDescription)
            }
            layoutPicker
            background
            if let message = model.errorMessage {
                FormError(text: message)
                    .accessibilityIdentifier(AccessibilityID.collectionFormError)
            }
        }
        .padding(Spacing.s6)
    }

    private var formActions: some View {
        HStack(spacing: Spacing.s4) {
            Button("Cancel") { dismiss() }
                .buttonStyle(.pubky(.outline, size: .large))
                .disabled(model.isSaving)
                .accessibilityIdentifier(AccessibilityID.collectionFormCancel)
            Button(action: save) {
                HStack(spacing: Spacing.s2) {
                    if model.isSaving { ProgressView().tint(Color.basePrimaryForeground) }
                    Text(model.submitTitle)
                }
            }
            .buttonStyle(.pubky(.action, size: .large))
            .disabled(!model.canSave)
            .accessibilityIdentifier(AccessibilityID.collectionFormSave)
        }
    }

    /// Web `radiogroup` of Cards, List and Visual: icons over a hairline, the chosen one underlined.
    private var layoutPicker: some View {
        VStack(alignment: .leading, spacing: Spacing.s2) {
            Text("LAYOUT")
                .font(PubkyFont.label)
                .tracking(1.2)
                .foregroundStyle(Color.baseMutedForeground)
                .accessibilityHidden(true)
            HStack(spacing: 0) {
                ForEach(CollectionRules.Layout.allCases, id: \.self) { layout in
                    let isSelected = model.layout == layout
                    Button {
                        model.layout = layout
                    } label: {
                        Image(Self.icon(for: layout))
                            .resizable()
                            .frame(width: 20, height: 20)
                            .foregroundStyle(isSelected ? Color.baseForeground : Color.baseMutedForeground)
                            .frame(maxWidth: .infinity, minHeight: 48)
                            .overlay(alignment: .bottom) {
                                Rectangle().fill(isSelected ? Color.baseForeground : Color.clear).frame(height: 1)
                            }
                            .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .disabled(model.isSaving)
                    .accessibilityLabel(layout.title)
                    .accessibilityAddTraits(isSelected ? .isSelected : [])
                    .accessibilityIdentifier(AccessibilityID.collectionFormLayout(layout.rawValue))
                }
            }
            .overlay(alignment: .bottom) { Rectangle().fill(Color.baseBorder).frame(height: 1) }
            .accessibilityElement(children: .contain)
        }
    }

    private static func icon(for layout: CollectionRules.Layout) -> ImageResource {
        switch layout {
        case .grid: return .iconLayoutDashboard
        case .list: return .iconRows4
        case .visual: return .iconGrid2X2
        }
    }

    /// "Background": a 128pt card, with "Add image" or, over the preview, "Remove image".
    private var background: some View {
        VStack(alignment: .leading, spacing: Spacing.s2) {
            Text("BACKGROUND")
                .font(PubkyFont.label)
                .tracking(1.2)
                .foregroundStyle(Color.baseMutedForeground)
                .accessibilityHidden(true)
            ZStack {
                Color.baseCard
                if let cover = model.cover {
                    CachedAsyncImage(url: cover, points: 400) { phase in
                        if case .success(let image) = phase { image.resizable().scaledToFill() } else { Color.clear }
                    }
                }
                if model.isPreparingCover {
                    ProgressView().tint(Color.baseBrand)
                } else if model.cover != nil {
                    Button {
                        model.removeCover()
                    } label: {
                        Label { Text("Remove image") } icon: { Image(.iconTrash2).resizable() }
                    }
                    .buttonStyle(.pubky(.secondary, size: .small, fullWidth: false))
                    .disabled(model.isSaving)
                    .accessibilityIdentifier(AccessibilityID.collectionFormRemoveImage)
                } else {
                    Button {
                        showsPhotoPicker = true
                    } label: {
                        Label { Text("Add image") } icon: { Image(.iconPicture).resizable() }
                    }
                    .buttonStyle(.pubky(.secondary, size: .small, fullWidth: false))
                    .disabled(model.isSaving)
                    .accessibilityIdentifier(AccessibilityID.collectionFormAddImage)
                }
            }
            .frame(maxWidth: .infinity)
            .frame(height: 128)
            .clipShape(RoundedRectangle(cornerRadius: 8))
            if let message = model.coverError {
                FormError(text: message)
                    .accessibilityIdentifier(AccessibilityID.collectionFormCoverError)
            }
        }
    }

    private func title(_ text: String) -> some View {
        Text(text)
            .font(.custom(PubkyFont.Family.bold, size: 24, relativeTo: .title2))
            .foregroundStyle(Color.baseForeground)
            .accessibilityAddTraits(.isHeader)
    }

    private func save() {
        Task {
            guard let post = await model.save() else { return }
            onCreated(post)
        }
    }
}
