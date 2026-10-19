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
    /// The viewer's profile name: `viewer.knownName`, else what Nexus said when it was asked.
    private(set) var viewerName: String?
    private(set) var step: Step = .issue
    var selectedIssue: ReportIssue?
    private(set) var reason = ""
    private(set) var isSubmitting = false
    /// The web's error toast, shown under the field.
    private(set) var errorMessage: String?
    /// Set when Copyright Infringement is continued: the sheet closes and this page opens. Nothing is sent.
    private(set) var redirect: URL?

    @ObservationIgnored private let service: SupportService
    /// The one Nexus read for a name, while it runs: a submit during the sheet's own lookup waits for it.
    @ObservationIgnored private var nameLookup: Task<String?, Never>?

    init(postURL: String, viewer: SupportViewer, service: SupportService) {
        self.postURL = postURL
        self.viewer = viewer
        self.service = service
        viewerName = viewer.knownName
    }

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
        _ = await resolveName()
    }

    /// Web `submit`: nothing unless there is a reason and an issue and no send is under way; no name, no send.
    func submit() async {
        let trimmed = reason.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, let issue = selectedIssue, !isSubmitting else { return }
        errorMessage = nil
        isSubmitting = true
        defer { isSubmitting = false }
        guard let name = await resolveName() else {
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

    /// The name to send: the one known, else one Nexus read (shared by callers that overlap). Nil when still blank.
    private func resolveName() async -> String? {
        if let name = Self.usable(viewerName) { return name }
        let viewer = viewer
        let lookup = nameLookup ?? Task<String?, Never> { await viewer.loadName() }
        nameLookup = lookup
        let found = await lookup.value
        nameLookup = nil
        if let name = Self.usable(found) { viewerName = name }
        return Self.usable(viewerName)
    }

    private static func usable(_ name: String?) -> String? {
        guard let name, !name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return nil }
        return name
    }
}
