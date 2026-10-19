import SwiftUI

/// Owns one message per presentation: `MainView` presents this from `.sheet(item:)`, so every time the sheet opens it
/// gets a fresh model, and dismissing throws it away.
struct FeedbackScreen: View {
    @State private var model: FeedbackModel

    init(viewer: SupportViewer, service: SupportService) {
        _model = State(initialValue: FeedbackModel(viewer: viewer, service: service))
    }

    var body: some View {
        FeedbackView(model: model)
    }
}

/// The feedback sheet (web `DialogFeedback`): the viewer's name, a text field, Send, then "Feedback Received". Renders
/// `FeedbackModel`; every decision is the model's.
struct FeedbackView: View {
    @Bindable var model: FeedbackModel

    @Environment(\.dismiss) private var dismiss
    @State private var showsDiscard = false
    /// Changes whenever the field is typed in, so a keystroke the model refuses (past the limit) still has the field
    /// show the model's text again.
    @State private var edits = 0
    @FocusState private var isFocused: Bool

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: Spacing.s4) {
                    if model.isSent {
                        SettingsParagraph(text: "Thank you for helping us improve Pubky.")
                    } else {
                        form
                    }
                }
                .padding(Spacing.s4)
                .frame(maxWidth: .infinity, alignment: .leading)
            }
            .scrollDismissesKeyboard(.interactively)
            .background(Color.baseBackground)
            .safeAreaInset(edge: .bottom, spacing: 0) {
                if model.isSent { doneBar }
            }
            .navigationTitle(model.isSent ? "Feedback Received" : "Provide Feedback")
            .navigationBarTitleDisplayMode(.inline)
            .toolbarBackground(Color.baseBackground, for: .navigationBar)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Cancel", action: cancel)
                        .disabled(model.isSubmitting)
                        .accessibilityIdentifier(AccessibilityID.feedbackCancel)
                }
            }
            .confirmationDialog("Do you want to close it?", isPresented: $showsDiscard, titleVisibility: .visible) {
                Button("Discard", role: .destructive) { dismiss() }
                    .accessibilityIdentifier(AccessibilityID.feedbackDiscard)
                // iOS 26 shows this dialog as a popover, which leaves out cancel-role buttons (as in the post menu's delete
                // dialog): a plain button keeps "Cancel" on screen there, the role keeps it apart before.
                if #available(iOS 26, *) {
                    Button("Cancel") {}
                } else {
                    Button("Cancel", role: .cancel) {}
                }
            } message: {
                Text("If you do, you will lose the content.")
            }
        }
        .presentationDetents([.large])
        .presentationBackground(Color.baseBackground)
        .interactiveDismissDisabled(model.asksBeforeClosing || model.isSubmitting)
        .sensoryFeedback(.success, trigger: model.isSent)
        .onChange(of: model.errorMessage) { _, message in
            if let message { AccessibilityNotification.Announcement(message).post() }
        }
        .task {
            isFocused = true
            await model.loadViewerName()
        }
        .preferredColorScheme(.dark)
        .tint(Color.baseBrand)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(AccessibilityID.feedbackScreen)
    }

    // MARK: Form

    @ViewBuilder
    private var form: some View {
        // Read here, so a keystroke the model refused (past the limit) still draws the field again.
        let _ = edits
        VStack(alignment: .leading, spacing: Spacing.s3) {
            HStack(spacing: Spacing.s3) {
                AvatarView(url: model.viewer.avatarURL, name: model.viewerName, size: 40, pubky: model.viewer.pubky)
                Text(viewerName)
                    .font(.custom(PubkyFont.Family.bold, size: 16, relativeTo: .body))
                    .foregroundStyle(Color.baseForeground)
                    .lineLimit(1)
                Spacer(minLength: Spacing.s2)
                if let count = model.characterCount {
                    Text(verbatim: "\(count)/\(SupportRules.maxLength)")
                        .font(PubkyFont.label)
                        .tracking(1.2)
                        .monospacedDigit()
                        .foregroundStyle(Color.baseMutedForeground)
                        .accessibilityIdentifier(AccessibilityID.feedbackCounter)
                }
            }
            TextField("What do you think about Pubky? Any suggestions?", text: textBinding, axis: .vertical)
                .font(PubkyFont.body)
                .foregroundStyle(Color.baseForeground)
                .lineLimit(3...12)
                .focused($isFocused)
                .disabled(model.isSubmitting)
                .accessibilityIdentifier(AccessibilityID.feedbackText)
            HStack {
                Spacer(minLength: 0)
                sendButton
            }
        }
        .padding(Spacing.s4)
        .overlay(RoundedRectangle(cornerRadius: 8).strokeBorder(Color.baseInput, style: StrokeStyle(lineWidth: 1, dash: [4])))
        if let message = model.errorMessage {
            Text(message)
                .font(PubkyFont.caption)
                .foregroundStyle(Color.baseDestructive)
                .fixedSize(horizontal: false, vertical: true)
                .frame(maxWidth: .infinity, alignment: .leading)
                .accessibilityIdentifier(AccessibilityID.feedbackError)
        }
    }

    /// Web: the button fades in once the trimmed text is not empty.
    private var sendButton: some View {
        Button {
            Task { await model.submit() }
        } label: {
            Label { Text("Send") } icon: { Image(.iconSend).resizable() }
                .opacity(model.isSubmitting ? 0 : 1)
                .overlay {
                    if model.isSubmitting { ProgressView().tint(Color.baseSecondaryForeground) }
                }
        }
        .buttonStyle(.pubky(.secondary, size: .small, fullWidth: false))
        .opacity(model.hasContent ? 1 : 0)
        .disabled(!model.canSubmit)
        .accessibilityHidden(!model.hasContent)
        .accessibilityIdentifier(AccessibilityID.feedbackSend)
        .animation(.easeOut(duration: 0.15), value: model.hasContent)
    }

    private var textBinding: Binding<String> {
        Binding(
            get: { model.text },
            set: { text in
                model.updateText(text)
                edits += 1
            }
        )
    }

    /// The name beside the avatar; the web's `PostHeader` shows "Unnamed" for none.
    private var viewerName: String {
        let name = model.viewerName?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        return name.isEmpty ? "Unnamed" : name
    }

    // MARK: Sent

    private var doneBar: some View {
        Button {
            dismiss()
        } label: {
            Label { Text("You're welcome!") } icon: { Image(.iconCheck).resizable() }
        }
        .buttonStyle(.pubky(.outline))
        .padding(Spacing.s4)
        .frame(maxWidth: .infinity)
        .background(Color.baseBackground)
        .accessibilityIdentifier(AccessibilityID.feedbackDone)
    }

    // MARK: Actions

    /// Nothing to lose closes at once; otherwise ask first.
    private func cancel() {
        if model.asksBeforeClosing {
            showsDiscard = true
        } else {
            dismiss()
        }
    }
}

extension AccessibilityID {
    static let feedbackScreen = "screen.feedback"
    static let feedbackText = "feedback.text"
    static let feedbackCounter = "feedback.counter"
    static let feedbackSend = "feedback.send"
    static let feedbackError = "feedback.error"
    static let feedbackCancel = "feedback.cancel"
    static let feedbackDiscard = "feedback.discard"
    static let feedbackDone = "feedback.done"
    /// Settings ▸ FAQ's "Send feedback" button.
    static let settingsSendFeedback = "settings.sendFeedback"
    /// The discovery drawer's Feedback card.
    static let drawerFeedback = "drawer.feedback"
}
