import SwiftUI

/// Routes taps on links inside post text: in-app destinations to the navigation stack, everything
/// else to the system (Safari). Installed by `MainView` so every card and reply shares it.
struct PostLinkHandler {
    var open: @MainActor (PostLink) -> Void

    static let none = PostLinkHandler { _ in }
}

extension EnvironmentValues {
    @Entry var postLinkHandler: PostLinkHandler = .none
}

/// Post body with tappable links, hashtags and mentions (see `PostContentParser`).
struct PostTextView: View {
    let content: String
    var font: Font = PostTextView.compactFont
    var lineLimit: Int? = 12

    @Environment(\.postLinkHandler) private var linkHandler
    @Environment(\.openURL) private var openURL

    /// `text-base/medium` in `base/secondary-foreground`, per the Figma post card.
    static let compactFont = Font.custom(PubkyFont.Family.medium, size: 16, relativeTo: .body)

    var body: some View {
        Text(PostContentParser.attributedString(for: content))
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
    }
}
