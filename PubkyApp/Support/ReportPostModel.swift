import Foundation
import Observation

/// Web `useReportPost` and `DialogReportPost`: an issue, then a reason, then sent. One report per sheet.
@MainActor
@Observable
final class ReportPostModel {
    enum Step: Equatable, Sendable {
        case issue
        case reason
        case sent
    }

    /// `PostMenuActions.link`, the web's `postUrl`.
    let postURL: String
    let viewer: SupportViewer
    private(set) var step: Step = .issue
    var selectedIssue: ReportIssue?
    private(set) var reason = ""
    private(set) var isSubmitting = false
    /// The web's error toast, shown under the field.
    private(set) var errorMessage: String?
    /// Set when Copyright Infringement is continued: the sheet closes and this page opens. Nothing is sent.
    private(set) var redirect: URL?

    @ObservationIgnored private let service: SupportService
    private let names: ViewerNameLookup

    init(postURL: String, viewer: SupportViewer, service: SupportService) {
        self.postURL = postURL
        self.viewer = viewer
        self.service = service
        names = ViewerNameLookup(viewer: viewer)
    }

    /// The viewer's profile name: the one known, else what Nexus said when it was asked. Nil when there is none.
    var viewerName: String? { names.name }

    var canContinue: Bool { selectedIssue != nil }

    /// Web: the trimmed reason is not empty.
    var hasContent: Bool { !reason.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }

    var canSubmit: Bool { hasContent && !isSubmitting }

    /// Web `getCharacterCount`, the counter beside the field.
    var characterCount: Int { SupportRules.characterCount(reason) }

    /// What the field holds, stopped at the web's `maxLength`.
    func updateReason(_ text: String) {
        reason = SupportRules.clamped(text, editing: reason)
    }

    /// "Continue" on the issue step. Copyright Infringement sends nothing: it hands over to the web's own form.
    func continueFromIssue() {
        guard let issue = selectedIssue else { return }
        if issue == .copyright {
            redirect = SupportRules.copyrightURL(webURL: service.webURL)
        } else {
            step = .reason
        }
    }

    /// Asks Nexus for the name when none is known yet, so the sheet shows it and a submit does not have to.
    func loadViewerName() async {
        _ = await names.resolve()
    }

    /// Web `submit`: nothing unless there is a reason and an issue and no send is under way; no name, no send.
    func submit() async {
        let trimmed = reason.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, let issue = selectedIssue, !isSubmitting else { return }
        errorMessage = nil
        isSubmitting = true
        defer { isSubmitting = false }
        guard let name = await names.resolve() else {
            errorMessage = SupportRules.profileMissing
            return
        }
        let outcome = await service.submit(PostReport(pubky: viewer.pubky, postURL: postURL, issue: issue, reason: trimmed, name: name))
        switch outcome {
        case .sent:
            step = .sent
        case .failed(let message):
            errorMessage = message
        }
    }
}
