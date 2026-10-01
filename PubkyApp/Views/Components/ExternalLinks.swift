import Foundation

extension URL {
    /// A link the app may hand to the browser: `http`/`https` with a host. Every other scheme
    /// (`pubkyauth:`, `pubkyring:`, `tel:`, `sms:`, `mailto:`, `javascript:`, other apps' deep links)
    /// can act on the device with a single tap, so author-written text never gets to open them.
    var isWebURL: Bool {
        guard let scheme = scheme?.lowercased(), scheme == "http" || scheme == "https" else { return false }
        return host?.isEmpty == false
    }
}

/// What the app-wide `openURL` action does with a URL: the last line of defence behind the parsers,
/// so a link that slips into any `Text`, `Link` or `Button` still cannot reach another app. One place opens more, on
/// purpose: the profile's Links section opens its `mailto:` and `tel:` links itself, as the web's
/// `shouldBypassLinkConfirmation` does.
enum ExternalLinkPolicy {
    enum Decision: Equatable {
        /// Ask "Leave Pubky?" first (the privacy setting is on).
        case confirm(URL)
        /// Straight to the browser (the privacy setting is off).
        case openInBrowser
        /// An in-app destination carried as a `pubkyapp://` URL.
        case route(PostLink)
        /// Not ours to open.
        case discard
    }

    static func decision(for url: URL, showConfirm: Bool) -> Decision {
        if url.isWebURL {
            return showConfirm ? .confirm(url) : .openInBrowser
        }
        // Only the routes `PostLinkHandler` serves; `PostLink(url:)` already refuses anything else.
        guard url.scheme?.lowercased() == PostLink.scheme, let link = PostLink(url: url) else { return .discard }
        return .route(link)
    }
}
