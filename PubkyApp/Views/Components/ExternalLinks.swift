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
/// purpose: the profile's Links section opens the links `bypassesConfirmation` allows itself, as the web's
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

    /// Web `shouldBypassLinkConfirmation`, which the profile's Links section applies: a `mailto:` or `tel:` link, or a
    /// web link on the web app's own domain (`webURL`'s host, ignoring `www.`, as `isSameDomain`), opens without
    /// "Leave Pubky?".
    static func bypassesConfirmation(_ url: URL, webURL: URL = AppConfiguration.production.webURL) -> Bool {
        switch url.scheme?.lowercased() {
        case "mailto", "tel":
            return true
        case "http", "https":
            guard let host = url.host?.lowercased(), !host.isEmpty, let own = webURL.host?.lowercased() else { return false }
            return withoutWWW(host) == withoutWWW(own)
        default:
            return false
        }
    }

    /// The app's own screen for a profile link to pubky.app (the domain `bypassesConfirmation` checks):
    /// `/profile/<pubky>` is that profile, the key with or without its `pubky` or `pk:` prefix as the web's route
    /// takes it (`stripPubkyPrefix`), and `/post/<author>/<id>` that post, the link `PostMenu` copies. Nil for any
    /// other link, another pubky.app page or a malformed key included.
    static func appScreen(for url: URL, webURL: URL = AppConfiguration.production.webURL) -> PostLink? {
        guard let scheme = url.scheme?.lowercased(), scheme == "http" || scheme == "https",
              bypassesConfirmation(url, webURL: webURL)
        else { return nil }
        let segments = url.path.split(separator: "/").map(String.init)
        if segments.count == 2, segments[0] == "profile", let pubky = profileKey(segments[1]) {
            return .profile(pubky: pubky)
        }
        if segments.count == 3, segments[0] == "post", InAppLinkResolver.isPubky(segments[1]) {
            return .post(author: segments[1], id: segments[2])
        }
        return nil
    }

    /// The key in a `/profile/` segment: a bare key as it is (one can start with "pubky"), else the key behind its
    /// display prefix.
    private static func profileKey(_ segment: String) -> String? {
        if InAppLinkResolver.isPubky(segment) { return segment }
        let key = String(segment.prefixedPubky.dropFirst("pubky".count))
        return InAppLinkResolver.isPubky(key) ? key : nil
    }

    private static func withoutWWW(_ host: String) -> String {
        host.hasPrefix("www.") ? String(host.dropFirst(4)) : host
    }
}
