import SwiftUI

/// Routes taps on links inside post text: in-app destinations to the navigation stack, everything
/// else to the system (Safari). Installed by `MainView` so every card and reply shares it. It wraps the router
/// instead of a closure, so it compares by identity: the environment value is the same every time `MainView`
/// re-evaluates, and the cards that read it are not invalidated with it.
struct PostLinkHandler: Equatable {
    private let router: Router?

    init(router: Router? = nil) {
        self.router = router
    }

    /// Does nothing: previews and hosts without a stack.
    static let none = PostLinkHandler()

    @MainActor
    func open(_ link: PostLink) {
        router?.open(link)
    }

    nonisolated static func == (lhs: PostLinkHandler, rhs: PostLinkHandler) -> Bool { lhs.router === rhs.router }
}

extension EnvironmentValues {
    @Entry var postLinkHandler: PostLinkHandler = .none
    /// The cache post text is parsed through; tests give a view its own so that its counts are not shared.
    @Entry var postRenderCache: PostRenderCache = .shared
}

/// Post body with tappable links, hashtags and mentions (see `PostContentParser`).
struct PostTextView: View {
    let content: String
    var font: Font = PostTextView.compactFont
    var lineLimit: Int? = 12

    @Environment(\.postLinkHandler) private var linkHandler
    @Environment(\.postRenderCache) private var renderCache
    @Environment(\.openURL) private var openURL
    @Environment(\.mentionNames) private var mentionNames
    @Environment(LocalProfileModel.self) private var localProfile: LocalProfileModel?

    /// `text-base/medium` in `base/secondary-foreground`, per the Figma post card.
    static let compactFont = Font.custom(PubkyFont.Family.medium, size: 16, relativeTo: .body)

    var body: some View {
        let parsed = renderCache.attributedText(content)
        let mentioned = PostContentParser.mentionedPubkys(in: parsed)
        Text(MentionNames.display(parsed, mentioned: mentioned, store: mentionNames, localProfile: localProfile))
            .font(font)
            .foregroundStyle(Color.baseSecondaryForeground)
            .tint(Color.baseBrand)
            .lineLimit(lineLimit)
            .fixedSize(horizontal: false, vertical: true)
            .textSelection(.enabled)
            .environment(\.openURL, OpenURLAction { url in
                guard let link = PostLink(url: url) else { return .discarded }
                switch link {
                case .external(let external):
                    openURL(external)
                case .profile, .tag, .post:
                    linkHandler.open(link)
                }
                return .handled
            })
            .task(id: mentioned) { mentionNames?.request(mentioned) }
    }
}
