import SwiftUI

/// What a support sheet is for. Entry points never present the sheet themselves; they hand a context to `\.support`
/// and `MainView` presents it (the composer's pattern, `ComposeContext`).
enum SupportContext: Identifiable, Hashable {
    /// `postURL` is `PostMenuActions.link`, the web's `postUrl`.
    case reportPost(postURL: String)
    /// Web `DialogFeedback`, from the discovery drawer's Feedback card and Settings ▸ FAQ.
    case feedback

    /// Stable for one target, so `.sheet(item:)` keeps its identity while a presentation lives and a new one (after
    /// dismissal) gets a fresh form.
    var id: String {
        switch self {
        case .reportPost(let postURL): return "report:\(postURL)"
        case .feedback: return "feedback"
        }
    }
}

/// The one place that says which support sheet is on screen. `MainView` owns it, presents the sheet from `context`, and
/// hands entry points a `SupportAction` over it.
@MainActor
@Observable
final class SupportPresenter {
    var context: SupportContext?
    /// A page to open once the sheet is gone (Copyright Infringement). Opening it while the sheet is dismissing would
    /// race the "Leave Pubky?" dialog.
    @ObservationIgnored var pendingURL: URL?

    func close(opening url: URL) {
        pendingURL = url
        context = nil
    }
}

/// Opens a support sheet, like `ComposeAction` opens the composer. Wraps the presenter instead of a closure so the
/// environment value compares by identity and readers are not invalidated every time `MainView` re-evaluates. The
/// default does nothing, so previews and hosts without a presenter keep working.
struct SupportAction: Equatable {
    private let presenter: SupportPresenter?

    init(presenter: SupportPresenter? = nil) {
        self.presenter = presenter
    }

    @MainActor
    func callAsFunction(_ context: SupportContext) {
        presenter?.context = context
    }

    nonisolated static func == (lhs: SupportAction, rhs: SupportAction) -> Bool { lhs.presenter === rhs.presenter }
}

extension EnvironmentValues {
    @Entry var support = SupportAction()
}

/// The viewer as the support forms show and send them (web `useCurrentUserProfile`).
struct SupportViewer: Sendable {
    let pubky: String
    /// The name saved this session (`LocalProfileModel.entry?.name`), else the signed-in profile's (`ProfileState.loaded`).
    let knownName: String?
    let avatarURL: URL?
    /// One Nexus read for when no name is known yet: `nexus.fetchUserDetails([pubky], viewer: pubky)[pubky]?.name`.
    let loadName: @Sendable () async -> String?
}

/// The viewer's profile name for a support form (web `useCurrentUserProfile`): the one already known, else one Nexus read.
/// The forms send the name with every report or message, and send nothing without one.
@MainActor
@Observable
final class ViewerNameLookup {
    /// Nil until a name that is not blank is known.
    private(set) var name: String?

    @ObservationIgnored private let loadName: @Sendable () async -> String?
    /// The Nexus read while it runs: a send during the sheet's own lookup waits for it instead of asking again.
    @ObservationIgnored private var inFlight: Task<String?, Never>?

    init(viewer: SupportViewer) {
        loadName = viewer.loadName
        name = Self.usable(viewer.knownName)
    }

    /// The name to send, or nil when the viewer has none. A name that was found is kept; a failed read is asked again
    /// by the next call.
    func resolve() async -> String? {
        if let name { return name }
        let loadName = self.loadName
        let lookup = inFlight ?? Task<String?, Never> { await loadName() }
        inFlight = lookup
        let found = await lookup.value
        inFlight = nil
        if name == nil { name = Self.usable(found) }
        return name
    }

    private static func usable(_ name: String?) -> String? {
        guard let name, !name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return nil }
        return name
    }
}

/// The sheet with the support forms. Reads which one is on screen, so opening and closing it does not re-evaluate the
/// shell. It sits inside `ExternalLinkGate`, so the page a sheet hands over to open (Copyright Infringement) goes through
/// the "Leave Pubky?" question when the privacy setting is on.
@MainActor
struct SupportPresentation: ViewModifier {
    @Bindable var presenter: SupportPresenter
    let viewer: String
    let profile: ProfileState
    let localProfile: LocalProfileModel
    let nexus: NexusRepository

    @Environment(\.supportService) private var service
    @Environment(\.openURL) private var openURL

    func body(content: Content) -> some View {
        content.sheet(item: $presenter.context, onDismiss: { openPending() }) { context in
            if let service {
                SupportSheet(context: context, viewer: supportViewer, service: service) { url in
                    presenter.close(opening: url)
                }
            }
        }
    }

    private var supportViewer: SupportViewer {
        var known: UserProfile?
        if case .loaded(let loaded) = profile { known = loaded }
        let nexus = self.nexus
        let viewer = self.viewer
        return SupportViewer(
            pubky: viewer,
            knownName: localProfile.entry?.name ?? known?.name,
            avatarURL: known?.avatarURL,
            loadName: { try? await nexus.fetchUserDetails([viewer], viewer: viewer)[viewer]?.name }
        )
    }

    /// After the sheet is gone: the page it asked for, if any.
    private func openPending() {
        guard let url = presenter.pendingURL else { return }
        presenter.pendingURL = nil
        openURL(url)
    }
}

/// Switches on the context and gives each form its own model, made when the sheet first draws.
private struct SupportSheet: View {
    let context: SupportContext
    let viewer: SupportViewer
    let service: SupportService
    let onRedirect: @MainActor (URL) -> Void

    var body: some View {
        switch context {
        case .reportPost(let postURL):
            ReportPostScreen(postURL: postURL, viewer: viewer, service: service, onRedirect: onRedirect)
        case .feedback:
            FeedbackScreen(viewer: viewer, service: service)
        }
    }
}
