import SwiftUI

/// What a composer is for: a new root post, a reply to a post, a repost of one (web `DialogRepost`: with text it is a
/// quote), or an edit of one of the viewer's own posts. Entry points never present the sheet themselves; they hand a
/// context to `\.compose` and `MainView` presents it.
enum ComposeContext: Identifiable, Hashable {
    case post
    case reply(to: TimelinePost)
    case repost(of: TimelinePost)
    case edit(TimelinePost)

    /// Stable for one target, so `.sheet(item:)` keeps its identity while a presentation lives and a new
    /// one (after dismissal) gets a fresh composer.
    var id: String {
        switch self {
        case .post: return "post"
        case .reply(let parent): return "reply:\(parent.id)"
        case .repost(let original): return "repost:\(original.id)"
        case .edit(let post): return "edit:\(post.id)"
        }
    }

    /// The post being replied to.
    var parent: TimelinePost? {
        if case .reply(let parent) = self { return parent }
        return nil
    }

    var isReply: Bool { parent != nil }

    /// The post being reposted.
    var original: TimelinePost? {
        if case .repost(let original) = self { return original }
        return nil
    }

    var isRepost: Bool { original != nil }

    /// The post being edited. A reply or repost it is, is not shown: `parent` and `original` stay nil, as on the web.
    var editedPost: TimelinePost? {
        if case .edit(let post) = self { return post }
        return nil
    }

    var isEdit: Bool { editedPost != nil }

    /// A reply or repost is identified by its target: the snapshot's counts and text are not part of what makes two
    /// contexts the same presentation.
    static func == (lhs: ComposeContext, rhs: ComposeContext) -> Bool { lhs.id == rhs.id }

    func hash(into hasher: inout Hasher) { hasher.combine(id) }
}

/// The one place that says which composer is on screen. `MainView` owns it, presents the sheet from
/// `context`, and hands entry points a `ComposeAction` over it.
@MainActor
@Observable
final class ComposePresenter {
    var context: ComposeContext?
}

/// Opens the composer, like `PostLinkHandler` opens links: entry points (the Home button, the reply pill,
/// the reply bar) call it as a function. Wraps the presenter instead of a closure so the environment value
/// compares by identity and readers are not invalidated every time `MainView` re-evaluates. The default
/// does nothing, so previews and hosts without a composer keep working.
struct ComposeAction: Equatable {
    private let presenter: ComposePresenter?

    init(presenter: ComposePresenter? = nil) {
        self.presenter = presenter
    }

    @MainActor
    func callAsFunction(_ context: ComposeContext) {
        presenter?.context = context
    }

    nonisolated static func == (lhs: ComposeAction, rhs: ComposeAction) -> Bool { lhs.presenter === rhs.presenter }
}

extension EnvironmentValues {
    @Entry var compose = ComposeAction()
}
