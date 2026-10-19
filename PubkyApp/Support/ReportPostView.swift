import SwiftUI

/// Owns one report per presentation: `MainView` presents this from `.sheet(item:)`, so every time the sheet opens it
/// gets a fresh model, and dismissing throws it away.
struct ReportPostScreen: View {
    /// Called when Copyright Infringement is continued: the sheet closes and the page opens.
    let onRedirect: @MainActor (URL) -> Void

    @State private var model: ReportPostModel

    init(postURL: String, viewer: SupportViewer, service: SupportService, onRedirect: @escaping @MainActor (URL) -> Void) {
        self.onRedirect = onRedirect
        _model = State(initialValue: ReportPostModel(postURL: postURL, viewer: viewer, service: service))
    }

    var body: some View {
        ReportPostView(model: model, onRedirect: onRedirect)
    }
}

/// The report sheet (web `DialogReportPost`): the issue, the reason, then "Report Sent". Renders `ReportPostModel`;
/// every decision is the model's.
struct ReportPostView: View {
    @Bindable var model: ReportPostModel
    let onRedirect: @MainActor (URL) -> Void

    @Environment(\.dismiss) private var dismiss
    /// Changes whenever the field is typed in, so a keystroke the model refuses (past the limit) still has the field
    /// show the model's text again.
    @State private var edits = 0

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: Spacing.s4) {
                    switch model.step {
                    case .issue: issueStep
                    case .reason: reasonStep
                    case .sent: sentStep
                    }
                }
                .padding(Spacing.s4)
                .frame(maxWidth: .infinity, alignment: .leading)
            }
            .scrollDismissesKeyboard(.interactively)
            .background(Color.baseBackground)
            .safeAreaInset(edge: .bottom, spacing: 0) { footer }
            .navigationTitle(model.step == .sent ? "Report Sent" : "Report Post")
            .navigationBarTitleDisplayMode(.inline)
            .toolbarBackground(Color.baseBackground, for: .navigationBar)
        }
        .presentationDetents([.large])
        .presentationBackground(Color.baseBackground)
        // The web has no discard prompt; a send under way is the only thing a swipe would cut short.
        .interactiveDismissDisabled(model.isSubmitting)
        .sensoryFeedback(.success, trigger: model.step == .sent)
        .onChange(of: model.redirect) { _, url in
            if let url { onRedirect(url) }
        }
        .onChange(of: model.errorMessage) { _, message in
            if let message { AccessibilityNotification.Announcement(message).post() }
        }
        .task { await model.loadViewerName() }
        .preferredColorScheme(.dark)
        .tint(Color.baseBrand)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(AccessibilityID.reportPostScreen)
    }

    // MARK: Issue step

    @ViewBuilder
    private var issueStep: some View {
        SettingsParagraph(text: "What sort of issue are you reporting?")
        VStack(spacing: Spacing.s1) {
            ForEach(ReportIssue.allCases) { issue in
                issueRow(issue)
            }
        }
        .accessibilityElement(children: .contain)
        .accessibilityLabel("Issue types")
    }

    private func issueRow(_ issue: ReportIssue) -> some View {
        let isSelected = model.selectedIssue == issue
        return Button {
            model.selectedIssue = issue
        } label: {
            HStack(spacing: Spacing.s3) {
                Image(issue.icon).resizable().frame(width: 16, height: 16)
                Text(issue.label)
                    .font(PubkyFont.body)
                    .multilineTextAlignment(.leading)
                    .frame(maxWidth: .infinity, alignment: .leading)
                if isSelected {
                    Image(.iconCheck).resizable().frame(width: 20, height: 20)
                }
            }
            .foregroundStyle(isSelected ? Color.baseForeground : Color.baseMutedForeground)
            .padding(.vertical, Spacing.s2)
            .frame(maxWidth: .infinity, minHeight: 44, alignment: .leading)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityAddTraits(isSelected ? .isSelected : [])
        .accessibilityIdentifier(AccessibilityID.reportIssue(issue))
    }

    // MARK: Reason step

    @ViewBuilder
    private var reasonStep: some View {
        // Read here, so a keystroke the model refused (past the limit) still draws the field again.
        let _ = edits
        SettingsParagraph(text: "Please describe the reason why you're reporting this post.")
        VStack(alignment: .leading, spacing: Spacing.s3) {
            HStack(spacing: Spacing.s3) {
                AvatarView(url: model.viewer.avatarURL, name: model.viewerName, size: 40, pubky: model.viewer.pubky)
                Text(viewerName)
                    .font(.custom(PubkyFont.Family.bold, size: 16, relativeTo: .body))
                    .foregroundStyle(Color.baseForeground)
                    .lineLimit(1)
                Spacer(minLength: Spacing.s2)
                Text(verbatim: "\(model.characterCount)/\(SupportRules.maxLength)")
                    .font(PubkyFont.label)
                    .tracking(1.2)
                    .monospacedDigit()
                    .foregroundStyle(Color.baseMutedForeground)
                    .accessibilityIdentifier(AccessibilityID.reportCounter)
            }
            TextField("Why are you reporting?", text: reasonBinding, axis: .vertical)
                .font(PubkyFont.body)
                .foregroundStyle(Color.baseForeground)
                .lineLimit(4...12)
                .disabled(model.isSubmitting)
                .accessibilityIdentifier(AccessibilityID.reportReason)
        }
        .padding(Spacing.s4)
        .overlay(RoundedRectangle(cornerRadius: 8).strokeBorder(Color.baseInput, style: StrokeStyle(lineWidth: 1, dash: [4])))
        if let message = model.errorMessage {
            Text(message)
                .font(PubkyFont.caption)
                .foregroundStyle(Color.baseDestructive)
                .fixedSize(horizontal: false, vertical: true)
                .frame(maxWidth: .infinity, alignment: .leading)
                .accessibilityIdentifier(AccessibilityID.reportError)
        }
    }

    private var reasonBinding: Binding<String> {
        Binding(
            get: { model.reason },
            set: { text in
                model.updateReason(text)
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

    @ViewBuilder
    private var sentStep: some View {
        SettingsParagraph(text: "Your report will be reviewed soon. Thank you.")
    }

    // MARK: Footer

    private var footer: some View {
        ReportFooter {
            switch model.step {
            case .issue:
                Button("Cancel") { dismiss() }
                    .buttonStyle(.pubky(.outline))
                    .accessibilityIdentifier(AccessibilityID.reportCancel)
                Button("Continue") { model.continueFromIssue() }
                    .buttonStyle(.pubky(.action))
                    .disabled(!model.canContinue)
                    .accessibilityIdentifier(AccessibilityID.reportContinue)
            case .reason:
                Button("Cancel") { dismiss() }
                    .buttonStyle(.pubky(.secondary))
                    .disabled(model.isSubmitting)
                    .accessibilityLabel("Cancel report")
                    .accessibilityIdentifier(AccessibilityID.reportCancel)
                Button {
                    Task { await model.submit() }
                } label: {
                    Text("Report Post")
                        .opacity(model.isSubmitting ? 0 : 1)
                        .overlay {
                            if model.isSubmitting { ProgressView().tint(Color.baseForeground) }
                        }
                }
                .buttonStyle(.pubky(.outline))
                .disabled(!model.canSubmit)
                .accessibilityLabel(model.isSubmitting ? "Submitting report" : "Submit report")
                .accessibilityIdentifier(AccessibilityID.reportSubmit)
            case .sent:
                Button {
                    dismiss()
                } label: {
                    Label { Text("You're welcome!") } icon: { Image(.iconCheck).resizable() }
                }
                .buttonStyle(.pubky(.outline))
                .accessibilityIdentifier(AccessibilityID.reportDone)
            }
        }
    }
}

/// The buttons under the form: side by side, or stacked when the text is large enough to wrap them.
private struct ReportFooter<Content: View>: View {
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    private let content: Content

    init(@ViewBuilder content: () -> Content) {
        self.content = content()
    }

    var body: some View {
        let layout = dynamicTypeSize.isAccessibilitySize ? AnyLayout(VStackLayout(spacing: Spacing.s3)) : AnyLayout(HStackLayout(spacing: Spacing.s3))
        layout { content }
            .padding(Spacing.s4)
            .frame(maxWidth: .infinity)
            .background(Color.baseBackground)
    }
}

extension ReportIssue {
    /// The web's icon for the issue (`DialogReportPostIssueStep.constants.ts`).
    var icon: ImageResource {
        switch self {
        case .personalInfo: return .iconSquareUserRound
        case .hateSpeech: return .iconFaceSlightlyFrowning
        case .harassment: return .iconHand
        case .childAbuse: return .iconPersonStanding
        case .terrorism: return .iconMegaphone
        case .violence: return .iconShieldAlert
        case .illegalSales: return .iconShoppingBasket
        case .sexualContent: return .iconFlame
        case .copyright: return .iconCopyright
        }
    }
}

extension AccessibilityID {
    static let reportPostScreen = "screen.reportPost"
    static func reportIssue(_ issue: ReportIssue) -> String { "report.issue.\(issue.rawValue)" }
    static let reportContinue = "report.continue"
    static let reportCancel = "report.cancel"
    static let reportReason = "report.reason"
    static let reportCounter = "report.counter"
    static let reportSubmit = "report.submit"
    static let reportError = "report.error"
    static let reportDone = "report.done"
}
