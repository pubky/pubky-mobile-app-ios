import Foundation

/// Recognises links that point back into Pubky and maps them to app screens, like the web app's
/// `InApp` embed provider and route matchers (`matchPostRoute`, `matchSingleCollectionRoute`).
///
/// Handled:
/// - `https://pubky.app/profile/<pubky>` → profile
/// - `https://pubky.app/post/<pubky>/<id>` and `/collections/<pubky>/<id>` → post
/// - `https://pubky.app/search?tags=a,b` → the first tag's feed
/// - `pubky://<pubky>`, `pubky://<pubky>/pub/pubky.app/profile.json` and `…/pub/social/v1/profile.json` → profile
/// - `pubky://<pubky>/pub/pubky.app/posts/<id>`, `…/pub/social/v1/posts/<id>` and a v1 version
///   `…/posts/<id>/<editId>.json` → post
struct InAppLinkResolver: Hashable, Sendable {
    let appHosts: Set<String>

    static let production = InAppLinkResolver(appHosts: AppConfiguration.production.appHosts)

    /// `pubky://` URIs are not URLs to `NSDataDetector`; matched separately in post text.
    static let pubkyURIPattern = try! NSRegularExpression(pattern: "pubky://[a-z0-9]{52}(?:/[^\\s]*)?", options: [])

    func resolve(_ url: URL) -> PostLink? {
        if url.scheme?.lowercased() == "pubky" {
            return resolvePubkyURI(url)
        }
        guard let scheme = url.scheme?.lowercased(), scheme == "http" || scheme == "https",
              let host = url.host?.lowercased(), appHosts.contains(host)
        else { return nil }

        let segments = url.path.split(separator: "/").map(String.init)
        switch segments.first {
        case "profile":
            guard segments.count >= 2, Self.isPubky(segments[1]) else { return nil }
            return .profile(pubky: segments[1])
        case "post", "collections":
            guard segments.count == 3, Self.isPubky(segments[1]), !segments[2].isEmpty else { return nil }
            return .post(author: segments[1], id: segments[2])
        case "search":
            let items = URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems ?? []
            guard let tags = items.first(where: { $0.name == "tags" })?.value,
                  let first = tags.split(separator: ",").first.map(String.init), !first.isEmpty
            else { return nil }
            return .tag(label: first)
        default:
            return nil
        }
    }

    /// Short display text for an in-app link (the web shows the host; we show the destination).
    func label(for link: PostLink, original: URL) -> String {
        switch link {
        case .profile(let pubky): return "@" + pubky.shortPubky
        case .post(let author, _): return "post by @" + author.shortPubky
        case .tag(let label): return "#" + label
        case .external: return PostContentParser.compactLabel(for: original)
        }
    }

    private func resolvePubkyURI(_ url: URL) -> PostLink? {
        // `pubky://<pubky>/...`: Foundation parses the pubky as the host.
        guard let pubky = url.host?.lowercased(), Self.isPubky(pubky) else { return nil }
        let segments = url.path.split(separator: "/").map(String.init)
        if segments.isEmpty || SocialURI.isProfilePath("/" + segments.joined(separator: "/")) {
            return .profile(pubky: pubky)
        }
        if segments.count == 4, segments[..<3] == ["pub", "pubky.app", "posts"], !segments[3].isEmpty {
            return .post(author: pubky, id: segments[3])
        }
        if segments.count == 5 || segments.count == 6, segments[..<4] == ["pub", "social", "v1", "posts"], !segments[4].isEmpty {
            return .post(author: pubky, id: segments[4])
        }
        return nil
    }

    static func isPubky(_ text: String) -> Bool {
        text.count == 52 && text.allSatisfy { $0.isASCII && ($0.isLowercase || $0.isNumber) }
    }
}
