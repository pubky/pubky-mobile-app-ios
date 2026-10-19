import CropViewController
import PhotosUI
import SwiftUI
import TOCropViewController

/// The onboarding's profile step around the form (web `/onboarding/profile`, `CreateProfileForm`): "Create your
/// profile." instead of "Edit your profile.", Back instead of Cancel, and the submit button calls `submit` (the
/// onboarding decides between a save and moving on).
struct OnboardingProfileNavigation {
    /// Nil shows Back disabled: the first visit (web `backButtonDisabled={!isRevisit}`).
    let back: (() -> Void)?
    let submit: () -> Void
}

/// Web `/settings/edit` (`EditProfileHeader` and `EditProfileForm`) in its narrow layout: one column with the header,
/// a card with "Profile", "Links" and "Avatar", then Cancel and the submit button. Renders `EditProfileModel`; every
/// decision is the model's. A save goes on when the screen goes and reports through the model's `onFinish`, so nothing
/// happens on disappear.
///
/// With `onboarding` it is the onboarding's profile step: the same form with the create header, Back, and the
/// onboarding's submit. That step has no navigation bar and no floating bottom bar.
struct EditProfileView: View {
    @Bindable var model: EditProfileModel
    var onboarding: OnboardingProfileNavigation? = nil

    @Environment(\.dismiss) private var dismiss
    @State private var showsAddLink = false
    /// The "Add link" dialog's fields, kept while it is closed without saving (the web's dialog keeps its state).
    @State private var linkDraft = AddLinkDraft()
    /// "Save link" added the draft: it is emptied once the sheet is gone.
    @State private var linkAdded = false
    @State private var showsPhotoPicker = false
    /// What the picker hands over; cleared once passed to the model, so the next pick arrives even if it is the same.
    @State private var pickedPhoto: PhotosPickerItem?

    #if DEBUG
    /// The UI tests' hook on the avatar preview, which makes it a VoiceOver element. Release keeps it hidden under the
    /// "Choose avatar image" button laid over it.
    private static let avatarAccessibilityID: String? = AccessibilityID.editProfileAvatar
    #else
    private static let avatarAccessibilityID: String? = nil
    #endif

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: Spacing.s6) {
                if onboarding == nil {
                    EditProfileHeader(viewer: model.viewer)
                } else {
                    EditProfileHeader(viewer: model.viewer, lead: "Create your ", subtitle: "Add your name, bio, links, and avatar.")
                }
                switch model.phase {
                case .loaded:
                    form
                case .failed(let error):
                    failure(error)
                case .idle, .loading:
                    HStack { Spacer(); ProgressView().tint(Color.baseBrand); Spacer() }
                        .frame(height: 120)
                }
            }
            .padding(.horizontal, Spacing.s4)
            .padding(.vertical, Spacing.s6)
            // Cancel and Save end the form: keep them clear of the floating bottom bar when scrolled to the end.
            .clearsBottomBar(unless: onboarding != nil)
        }
        .scrollDismissesKeyboard(.interactively)
        .background(Color.baseBackground)
        .navigationTitle(onboarding == nil ? "Edit profile" : "")
        .navigationBarTitleDisplayMode(.inline)
        .toolbarBackground(Color.baseBackground, for: .navigationBar)
        // Seeds once; a `.task` that runs again (after the crop's cover) does not seed over the edits.
        .task { await model.load() }
        // Emptied after the sheet is gone: while it is still on screen, its fields' change handlers would check the
        // emptied fields and leave "Label is required" and "Invalid URL" for the next time.
        .sheet(isPresented: $showsAddLink, onDismiss: {
            if linkAdded {
                linkDraft = AddLinkDraft()
                linkAdded = false
            }
        }) {
            AddLinkSheet(draft: $linkDraft) {
                linkAdded = model.addLink(label: linkDraft.label, url: linkDraft.url)
                showsAddLink = false
            }
        }
        // The system picker, one image, HEIC handed over as JPEG (as the composer's).
        .photosPicker(isPresented: $showsPhotoPicker, selection: $pickedPhoto, matching: .images, preferredItemEncoding: .compatible)
        .onChange(of: pickedPhoto) { _, item in
            guard let item else { return }
            pickedPhoto = nil
            Task { await model.pickAvatar { try? await item.loadTransferable(type: PickedImageFile.self)?.url } }
        }
        .fullScreenCover(item: cropCover) { crop in
            AvatarCropView(image: crop.source.image) { rect in
                Task { await model.cropFinished(rect: rect) }
            } onCancel: {
                model.cropCancelled()
            }
            .ignoresSafeArea()
            // What TOCrop asks of a presenting controller, which a representable cannot pass on: it lays out as if the
            // status bar were hidden, and keeps the system's edge gestures off its crop box.
            .statusBarHidden()
            .defersSystemGestures(on: .all)
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(AccessibilityID.editProfileScreen)
    }

    // MARK: Form

    private var form: some View {
        VStack(alignment: .leading, spacing: Spacing.s6) {
            VStack(alignment: .leading, spacing: Spacing.s6) {
                profileSection
                linksSection
                avatarSection
            }
            .padding(Spacing.s6)
            .background(Color.baseCard, in: RoundedRectangle(cornerRadius: 8))

            HStack(spacing: Spacing.s4) {
                if let onboarding {
                    Button("Back") { onboarding.back?() }
                        .buttonStyle(.pubky(.outline, size: .large, fullWidth: false))
                        .disabled(model.isSaving || onboarding.back == nil)
                        .accessibilityIdentifier(AccessibilityID.onboardingBack)
                } else {
                    Button("Cancel") { dismiss() }
                        .buttonStyle(.pubky(.outline, size: .large, fullWidth: false))
                        .disabled(model.isSaving)
                        .accessibilityIdentifier(AccessibilityID.editProfileCancel)
                }
                Spacer(minLength: 0)
                Button {
                    if let onboarding {
                        onboarding.submit()
                    } else {
                        _ = model.save()
                    }
                } label: {
                    HStack(spacing: Spacing.s2) {
                        if model.isSaving { ProgressView().tint(Color.basePrimaryForeground) }
                        Text(model.submitText.rawValue)
                    }
                }
                .buttonStyle(.pubky(.action, size: .large, fullWidth: false))
                .disabled(!model.canSubmit)
                .accessibilityIdentifier(AccessibilityID.editProfileSave)
            }
        }
    }

    private var profileSection: some View {
        VStack(alignment: .leading, spacing: Spacing.s6) {
            FormSectionTitle(text: "Profile")
            FormField(label: "NAME*", error: model.nameError) {
                TextField("Enter your name", text: $model.name)
                    .autocorrectionDisabled()
                    .accessibilityLabel("Name")
                    .accessibilityIdentifier(AccessibilityID.editProfileName)
            }
            FormField(label: "BIO", error: model.bioError) {
                TextField("Tell a bit about yourself.", text: $model.bio, axis: .vertical)
                    .lineLimit(3...8)
                    .accessibilityLabel("Bio")
                    .accessibilityIdentifier(AccessibilityID.editProfileBio)
            }
        }
    }

    private var linksSection: some View {
        VStack(alignment: .leading, spacing: Spacing.s6) {
            FormSectionTitle(text: "Links")
            // Keyed by each row's own id, so deleting a row above the one being typed in leaves the typing on its own
            // row (the web keys rows by label and index). The model edits by index.
            ForEach(Array(model.links.enumerated()), id: \.element.id) { index, link in
                FormField(label: link.label.uppercased(), error: model.linkErrors[index]) {
                    HStack(spacing: Spacing.s2) {
                        TextField(ProfileFormRules.isXLabel(link.label) ? "@user" : "https://", text: Binding(
                            get: { link.url },
                            set: { model.setLinkURL($0, at: index) }
                        ))
                        .keyboardType(.URL)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                        .accessibilityLabel(link.label.uppercased())
                        .accessibilityIdentifier(AccessibilityID.editProfileLink(index))
                        Button {
                            model.removeLink(at: index)
                        } label: {
                            Image(.iconTrash2).resizable().frame(width: 16, height: 16)
                                .foregroundStyle(Color.baseMutedForeground)
                                .frame(width: 32, height: 32)
                                .contentShape(Rectangle())
                        }
                        .buttonStyle(.plain)
                        .accessibilityLabel("Remove \(link.label.uppercased()) link")
                        .accessibilityIdentifier(AccessibilityID.editProfileRemoveLink(index))
                    }
                }
            }
            if model.canAddLink {
                Button {
                    showsAddLink = true
                } label: {
                    Label { Text("Add link") } icon: { Image(.iconLink).resizable() }
                }
                .buttonStyle(.pubky(.secondary, size: .small, fullWidth: false))
                .accessibilityIdentifier(AccessibilityID.editProfileAddLink)
            }
        }
    }

    private var avatarSection: some View {
        VStack(alignment: .leading, spacing: Spacing.s6) {
            FormSectionTitle(text: "Avatar")
            VStack(spacing: Spacing.s6) {
                avatarPreview
                    // In the UI tests the picture is an element of its own (its identifier says what it shows); the tap
                    // target is laid over it.
                    .overlay {
                        Button(action: chooseAvatar) {
                            Circle().fill(Color.clear).contentShape(Circle())
                        }
                        .buttonStyle(.plain)
                        .accessibilityLabel("Choose avatar image")
                        .accessibilityIdentifier(AccessibilityID.editProfileChooseAvatar)
                    }
                VStack(spacing: Spacing.s2) {
                    Button {
                        if model.hasAvatarPreview { model.deleteAvatar() } else { chooseAvatar() }
                    } label: {
                        if model.hasAvatarPreview {
                            Label { Text("Delete") } icon: { Image(.iconTrash2).resizable() }
                        } else {
                            Label { Text("Choose file") } icon: { Image(.iconFile).resizable() }
                        }
                    }
                    .buttonStyle(.pubky(.secondary, size: .small, fullWidth: false))
                    .accessibilityLabel(model.hasAvatarPreview ? "Delete" : "Choose file")
                    .accessibilityIdentifier(AccessibilityID.editProfileAvatarAction)
                    if let error = model.avatarError {
                        FormError(text: error)
                    }
                }
            }
            .frame(maxWidth: .infinity)
        }
    }

    /// 192pt (web `h-48 w-48`): the saved picture (the viewer's local copy after a save this session), the new crop, or
    /// the initial of the name being typed.
    @ViewBuilder
    private var avatarPreview: some View {
        let size: CGFloat = 192
        switch model.avatar {
        case .unchanged(let url?):
            AvatarView(url: url, name: model.name, size: size, pubky: model.viewer, accessibilityID: Self.avatarAccessibilityID)
        case .picked(let file):
            AvatarView(url: file, name: model.name, size: size, accessibilityID: Self.avatarAccessibilityID)
        case .unchanged(nil), .deleted:
            AvatarView(url: nil, name: model.name, size: size, accessibilityID: Self.avatarAccessibilityID)
        }
    }

    private func failure(_ error: NexusError) -> some View {
        VStack(spacing: Spacing.s3) {
            Text(PostListView.message(for: error))
                .font(PubkyFont.caption)
                .foregroundStyle(Color.baseMutedForeground)
                .multilineTextAlignment(.center)
            Button("Retry") { Task { await model.retry() } }
                .buttonStyle(.pubky(.outline, size: .small, fullWidth: false))
                .accessibilityIdentifier(AccessibilityID.editProfileRetry)
        }
        .frame(maxWidth: .infinity)
        .padding(.top, Spacing.s8)
    }

    // MARK: Avatar

    /// The circle and "Choose file" both open the picker (web `handleChooseFileClick`).
    private func chooseAvatar() {
        #if DEBUG
        if DebugFixture.picksSampleAvatar {
            Task { await DebugFixture.pickSampleAvatar(model) }
            return
        }
        #endif
        showsPhotoPicker = true
    }

    /// The crop's cover, shown while the model has a picked picture waiting. Done and Cancel end the pending crop,
    /// which takes the cover down; were it taken down any other way, that is a Cancel.
    private var cropCover: Binding<PendingCrop?> {
        Binding(
            get: { model.pendingCrop.map(PendingCrop.init) },
            set: { if $0 == nil, model.pendingCrop != nil { model.cropCancelled() } }
        )
    }
}

/// A picked picture waiting for its crop, as the cover's item: one per downsampled image.
private struct PendingCrop: Identifiable {
    let source: AvatarCrop.Source
    var id: ObjectIdentifier { ObjectIdentifier(source.image) }
}

/// Web `EditProfileHeader`: "Edit your profile." with "profile." in the brand colour, the subtitle, and the viewer's
/// pubky as the profile header's copy pill (the web's public-key info popover is left out). The onboarding's
/// `CreateProfileHeader` is this view with "Create your profile." and its own subtitle.
private struct EditProfileHeader: View {
    let viewer: String
    var lead = "Edit your "
    var subtitle = "Update your name, bio, links, and avatar."

    @State private var copiedPubky = false

    var body: some View {
        VStack(alignment: .leading, spacing: Spacing.s4) {
            Text("\(Text(lead).foregroundStyle(Color.baseForeground))\(Text("profile.").foregroundStyle(Color.baseBrand))")
                .font(.custom(PubkyFont.Family.bold, size: 48, relativeTo: .largeTitle))
                .fixedSize(horizontal: false, vertical: true)
                .accessibilityAddTraits(.isHeader)
            Text(subtitle)
                .font(PubkyFont.lead)
                .foregroundStyle(Color.baseMutedForeground)
                .fixedSize(horizontal: false, vertical: true)
            HeaderPill(icon: .iconKeyRound, title: copiedPubky ? "Copied" : viewer.shortPubky.uppercased()) {
                UIPasteboard.general.string = viewer.prefixedPubky
                copiedPubky = true
                Task { try? await Task.sleep(for: .seconds(1.5)); copiedPubky = false }
            }
            .fixedSize(horizontal: true, vertical: false)
            .accessibilityLabel("Copy pubky")
        }
    }
}

private extension View {
    /// `clearsBottomBar()`, except in the onboarding, which has no bottom bar.
    @ViewBuilder
    func clearsBottomBar(unless onboarding: Bool) -> some View {
        if onboarding {
            self
        } else {
            clearsBottomBar()
        }
    }
}

extension AccessibilityID {
    /// "Back" on the onboarding's steps.
    static let onboardingBack = "onboarding.back"
}

// MARK: - "Add link"

/// The "Add link" dialog's fields (web `DialogAddLink`): each cut to its input's `maxLength` as it is typed, with no
/// trimming, then checked; kept when the dialog closes without saving. Pure, so it can be tested without a view.
struct AddLinkDraft: Equatable {
    var label = ""
    var url = ""
    private(set) var labelError: String?
    private(set) var urlError: String?

    /// The label changed: cut to 100 UTF-16 units, then checked (web `validateLabel` on change).
    mutating func labelChanged() {
        let capped = ProfileFormRules.capped(label, to: ProfileFormRules.linkLabelMaxLength)
        if capped != label { label = capped }
        labelError = ProfileFormRules.newLinkLabelError(label)
    }

    /// The URL changed: cut to 300 UTF-16 units, then checked (web `validateUrl` on change).
    mutating func urlChanged() {
        let capped = ProfileFormRules.capped(url, to: ProfileFormRules.linkURLMaxLength)
        if capped != url { url = capped }
        urlError = ProfileFormRules.newLinkURLError(url)
    }

    /// Web `isValid`: both fields pass the dialog's rules ("Save link" is disabled until then).
    var canSave: Bool {
        ProfileFormRules.newLinkLabelError(label) == nil && ProfileFormRules.newLinkURLError(url) == nil
    }
}

/// Web `DialogAddLink`'s content: "Add link", the `LABEL` and `URL` fields (the URL with the web's copy button), then
/// Cancel and "Save link".
private struct AddLinkSheet: View {
    @Binding var draft: AddLinkDraft
    let save: () -> Void

    @Environment(\.dismiss) private var dismiss

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: Spacing.s6) {
                Text("Add link")
                    .font(.custom(PubkyFont.Family.bold, size: 24, relativeTo: .title2))
                    .foregroundStyle(Color.baseForeground)
                    .accessibilityAddTraits(.isHeader)
                FormField(label: "LABEL", error: draft.labelError, height: 56) {
                    TextField("Twitter", text: $draft.label)
                        .autocorrectionDisabled()
                        .accessibilityLabel("Label")
                        .accessibilityIdentifier(AccessibilityID.editProfileNewLinkLabel)
                }
                FormField(label: "URL", error: draft.urlError, height: 56) {
                    HStack(spacing: Spacing.s2) {
                        TextField("https://twitter.com/satoshi", text: $draft.url)
                            .keyboardType(.URL)
                            .textInputAutocapitalization(.never)
                            .autocorrectionDisabled()
                            .accessibilityLabel("URL")
                            .accessibilityIdentifier(AccessibilityID.editProfileNewLinkURL)
                        Button {
                            UIPasteboard.general.string = draft.url
                        } label: {
                            Image(systemName: "clipboard")
                                .font(.system(size: 14))
                                .foregroundStyle(Color.baseMutedForeground)
                                .frame(width: 32, height: 32)
                                .contentShape(Rectangle())
                        }
                        .buttonStyle(.plain)
                        .accessibilityLabel("Copy URL")
                        .accessibilityIdentifier(AccessibilityID.editProfileCopyLinkURL)
                    }
                }
                HStack(spacing: Spacing.s4) {
                    Button("Cancel") { dismiss() }
                        .buttonStyle(.pubky(.outline, size: .large))
                    Button("Save link", action: save)
                        .buttonStyle(.pubky(.action, size: .large))
                        .disabled(!draft.canSave)
                        .accessibilityIdentifier(AccessibilityID.editProfileSaveLink)
                }
            }
            .padding(Spacing.s6)
        }
        .scrollBounceBehavior(.basedOnSize)
        .background(Color.baseBackground)
        .onChange(of: draft.label) { draft.labelChanged() }
        .onChange(of: draft.url) { draft.urlChanged() }
        .presentationDetents([.large])
        .presentationBackground(Color.baseBackground)
        .preferredColorScheme(.dark)
        .tint(Color.baseBrand)
    }
}

// MARK: - Form pieces

/// Web `Heading level={3} size="xl"`: the card's section titles.
private struct FormSectionTitle: View {
    let text: String

    var body: some View {
        Text(text)
            .font(.custom(PubkyFont.Family.bold, size: 24, relativeTo: .title2))
            .foregroundStyle(Color.baseForeground)
            .accessibilityAddTraits(.isHeader)
    }
}

/// Web `Label` over a dashed `InputField` (red when it has an error), and the error under it. The label is drawn
/// only: each field says it to VoiceOver itself. 48pt as the web's form inputs; the dialog's are 56.
private struct FormField<Field: View>: View {
    let label: String
    let error: String?
    var height: CGFloat = 48
    @ViewBuilder let field: Field

    var body: some View {
        VStack(alignment: .leading, spacing: Spacing.s2) {
            Text(label)
                .font(PubkyFont.label)
                .tracking(1.2)
                .foregroundStyle(Color.baseMutedForeground)
                .accessibilityHidden(true)
            field
                .font(PubkyFont.body)
                .foregroundStyle(Color.baseForeground)
                .padding(.horizontal, Spacing.s3)
                .padding(.vertical, Spacing.s2)
                .frame(minHeight: height)
                .overlay(
                    RoundedRectangle(cornerRadius: 8)
                        .strokeBorder(error == nil ? Color.baseInput : Color.baseDestructive, style: StrokeStyle(lineWidth: 1, dash: [4]))
                )
            if let error {
                FormError(text: error)
            }
        }
    }
}

/// An inline error, in red under what it is about.
private struct FormError: View {
    let text: String

    var body: some View {
        Text(text)
            .font(PubkyFont.caption)
            .foregroundStyle(Color.baseDestructive)
            .fixedSize(horizontal: false, vertical: true)
    }
}

// MARK: - Crop

/// The avatar crop (web `DialogCropImage`): TOCropViewController's circular style, which locks the box to a square and
/// hides the aspect controls, without rotation or reset (the web has neither), and pinch zoom up to 3× (the web's 1–3
/// slider is left out). It only reports where the square is, in the picture's pixels (the picture is at scale 1): the
/// model cuts it (`AvatarCrop.square`), so TOCrop renders nothing. Done and Cancel end the model's pending crop, and
/// with it the cover; with a delegate, TOCrop does not dismiss itself.
private struct AvatarCropView: UIViewControllerRepresentable {
    let image: CGImage
    let onCrop: @MainActor (CGRect) -> Void
    let onCancel: @MainActor () -> Void

    func makeCoordinator() -> Coordinator {
        Coordinator(onCrop: onCrop, onCancel: onCancel)
    }

    func makeUIViewController(context: Context) -> CropViewController {
        let controller = CropViewController(croppingStyle: .circular, image: UIImage(cgImage: image))
        // Weak: the coordinator lives as long as this view.
        controller.delegate = context.coordinator
        controller.rotateButtonsHidden = true
        controller.resetButtonHidden = true
        controller.cropView.maximumZoomScale = 3
        return controller
    }

    func updateUIViewController(_ controller: CropViewController, context: Context) {
        context.coordinator.onCrop = onCrop
        context.coordinator.onCancel = onCancel
    }

    /// Only the two callbacks that render nothing: `didCropToImage` and `didCropToCircularImage` would make TOCrop draw
    /// the crop on the main thread, and with the rect callback alone Done is enabled again at once.
    @MainActor
    final class Coordinator: NSObject, CropViewControllerDelegate {
        var onCrop: @MainActor (CGRect) -> Void
        var onCancel: @MainActor () -> Void

        init(onCrop: @escaping @MainActor (CGRect) -> Void, onCancel: @escaping @MainActor () -> Void) {
            self.onCrop = onCrop
            self.onCancel = onCancel
        }

        func cropViewController(_ cropViewController: CropViewController, didCropImageToRect cropRect: CGRect, angle: Int) {
            onCrop(cropRect)
        }

        func cropViewController(_ cropViewController: CropViewController, didFinishCancelled cancelled: Bool) {
            onCancel()
        }
    }
}
