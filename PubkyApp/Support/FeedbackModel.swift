import Foundation
import Observation

/// Web `useFeedback` and `DialogFeedback`: some text, then sent. One message per sheet.
@MainActor
@Observable
final class FeedbackModel {
    let viewer: SupportViewer
    private(set) var text = ""
    private(set) var isSubmitting = false
    private(set) var isSent = false
    /// The web's error toast, shown under the field.
    private(set) var errorMessage: String?

    @ObservationIgnored private let service: SupportService
    private let names: ViewerNameLookup

    init(viewer: SupportViewer, service: SupportService) {
        self.viewer = viewer
        self.service = service
        names = ViewerNameLookup(viewer: viewer)
    }

    /// The viewer's profile name: the one known, else what Nexus said when it was asked. Nil when there is none.
    var viewerName: String? { names.name }

    /// Web: the trimmed text is not empty.
    var hasContent: Bool { !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }

    var canSubmit: Bool { hasContent && !isSubmitting }

    /// Web: the counter appears once something is typed (`feedback.length > 0`).
    var characterCount: Int? { text.isEmpty ? nil : SupportRules.characterCount(text) }

    /// Web `useConfirmableDialog`: closing asks first while unsent text is there.
    var asksBeforeClosing: Bool { hasContent && !isSent }

    /// What the field holds, stopped at the web's `maxLength`.
    func updateText(_ text: String) {
        self.text = SupportRules.clamped(text, editing: self.text)
    }

    /// Asks Nexus for the name when none is known yet, so the sheet shows it and a submit does not have to.
    func loadViewerName() async {
        _ = await names.resolve()
    }

    /// Web `submit`: nothing unless there is text and no send is under way; no name, no send.
    func submit() async {
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, !isSubmitting else { return }
        errorMessage = nil
        isSubmitting = true
        defer { isSubmitting = false }
        guard let name = await names.resolve() else {
            errorMessage = SupportRules.profileMissing
            return
        }
        let outcome = await service.submit(FeedbackMessage(pubky: viewer.pubky, comment: trimmed, name: name))
        switch outcome {
        case .sent:
            isSent = true
        case .failed(let message):
            errorMessage = message
        }
    }
}
