import Foundation
import os

/// What the web app's og-metadata proxy knows about a link (`OgMetadata` in the web client).
struct LinkPreview: Equatable, Sendable {
    /// The web's `OgMetadata.type`: media URLs come back with only a type, pages with title and image.
    enum Kind: String, Sendable {
        case website, image, video, audio
    }

    /// The link as the author wrote it: what a tap opens, not the proxy's normalised echo.
    let url: URL
    let title: String?
    /// The page's social image; loaded straight from its host, like the web's `<img src>`.
    let imageURL: URL?
    let kind: Kind
}

/// A finished lookup: a preview, or nothing to show (the card falls back to a compact link).
enum LinkPreviewOutcome: Equatable, Sendable {
    case preview(LinkPreview)
    case unavailable
}

/// Link previews through the web app's own proxy, `GET <web>/api/og-metadata?url=<encodeURIComponent>`
/// (web `useOgMetadata`). The proxy fetches the page with its SSRF guards, so this device never
/// contacts the linked site: an author who links a unique URL cannot learn who scrolled past it.
/// There is deliberately no fallback that fetches the page from here when the proxy fails.
///
/// Results are cached in memory (bounded, least recently used first out) so scrolling back does not
/// refetch, and concurrent lookups of one URL share a request. Failures are remembered only briefly.
final class LinkPreviewService: Sendable {
    /// The web's `CACHE_TTL`.
    static let successLifetime: TimeInterval = 3600
    static let failureLifetime: TimeInterval = 60
    static let requestTimeout: TimeInterval = 10

    private struct Entry {
        let outcome: LinkPreviewOutcome
        let expires: Date
    }

    private struct State {
        var entries: [URL: Entry] = [:]
        /// Least recently used first.
        var recency: [URL] = []
        var inFlight: [URL: Task<LinkPreviewOutcome, Never>] = [:]

        mutating func lookup(_ url: URL, now: Date) -> LinkPreviewOutcome? {
            guard let entry = entries[url] else { return nil }
            guard entry.expires > now else {
                entries[url] = nil
                recency.removeAll { $0 == url }
                return nil
            }
            touch(url)
            return entry.outcome
        }

        mutating func store(_ outcome: LinkPreviewOutcome, for url: URL, until expires: Date, capacity: Int) {
            entries[url] = Entry(outcome: outcome, expires: expires)
            touch(url)
            while recency.count > capacity {
                entries[recency.removeFirst()] = nil
            }
        }

        private mutating func touch(_ url: URL) {
            recency.removeAll { $0 == url }
            recency.append(url)
        }
    }

    private let http: any HTTPClient
    private let endpoint: URL
    private let capacity: Int
    private let now: @Sendable () -> Date
    private let state = OSAllocatedUnfairLock(initialState: State())

    /// - Parameter webURL: the web app's origin (`AppConfiguration.webURL`).
    init(http: any HTTPClient, webURL: URL, capacity: Int = 200, now: @escaping @Sendable () -> Date = { Date() }) {
        self.http = http
        self.endpoint = webURL.appending(path: "api/og-metadata")
        self.capacity = max(1, capacity)
        self.now = now
    }

    /// The remembered outcome for `url`, if any: lets a card that scrolls back render at once instead of
    /// flashing its placeholder.
    func cachedOutcome(for url: URL) -> LinkPreviewOutcome? {
        let current = now()
        return state.withLock { $0.lookup(url, now: current) }
    }

    func load(_ url: URL) async -> LinkPreviewOutcome {
        enum Step {
            case cached(LinkPreviewOutcome)
            case wait(Task<LinkPreviewOutcome, Never>)
        }
        let step: Step = state.withLock { state in
            if let cached = state.lookup(url, now: self.now()) { return .cached(cached) }
            if let running = state.inFlight[url] { return .wait(running) }
            let task = Task { [self] in
                let outcome = await fetch(url)
                finish(url, outcome)
                return outcome
            }
            state.inFlight[url] = task
            return .wait(task)
        }
        switch step {
        case .cached(let outcome): return outcome
        case .wait(let task): return await task.value
        }
    }

    private func finish(_ url: URL, _ outcome: LinkPreviewOutcome) {
        let current = now()
        let lifetime: TimeInterval
        switch outcome {
        case .preview: lifetime = Self.successLifetime
        case .unavailable: lifetime = Self.failureLifetime
        }
        state.withLock { state in
            state.inFlight[url] = nil
            state.store(outcome, for: url, until: current.addingTimeInterval(lifetime), capacity: capacity)
        }
    }

    private func fetch(_ url: URL) async -> LinkPreviewOutcome {
        Self.withVideoCover(await fetchFromProxy(url), for: url)
    }

    private func fetchFromProxy(_ url: URL) async -> LinkPreviewOutcome {
        guard let request = Self.request(for: url, endpoint: endpoint) else { return .unavailable }
        guard let (data, response) = try? await http.data(for: request), response.statusCode == 200 else { return .unavailable }
        return Self.decode(data, for: url).map(LinkPreviewOutcome.preview) ?? .unavailable
    }

    // MARK: YouTube

    /// For some videos YouTube answers the proxy's server-side fetch with a placeholder page ("- YouTube", no
    /// image), and the web never asks it (it embeds the player), so a YouTube link takes its cover from the
    /// video id when the proxy has none: `i.ytimg.com`, the host the proxy's own YouTube images point at.
    /// `hqdefault` exists for every video; its letterbox bars fall outside the card's 16:9 crop. A placeholder
    /// title is dropped so the card shows the host instead.
    static func withVideoCover(_ outcome: LinkPreviewOutcome, for url: URL) -> LinkPreviewOutcome {
        guard let id = ComposeRules.youTubeVideoID(url.absoluteString),
              let cover = URL(string: "https://i.ytimg.com/vi/\(id)/hqdefault.jpg")
        else { return outcome }
        switch outcome {
        case .preview(let preview):
            let title = isPlaceholderTitle(preview.title) ? nil : preview.title
            return .preview(LinkPreview(url: preview.url, title: title, imageURL: preview.imageURL ?? cover, kind: preview.kind))
        case .unavailable:
            return .preview(LinkPreview(url: url, title: nil, imageURL: cover, kind: .website))
        }
    }

    /// YouTube's title for a page it did not describe: "YouTube" with only separators around it.
    static func isPlaceholderTitle(_ title: String?) -> Bool {
        guard let title else { return true }
        let core = title.trimmingCharacters(in: CharacterSet(charactersIn: "-–—|·").union(.whitespacesAndNewlines))
        return core.isEmpty || core.caseInsensitiveCompare("YouTube") == .orderedSame
    }

    // MARK: Wire format

    /// `<endpoint>?url=<encodeURIComponent(url)>`; only web URLs are ever sent.
    static func request(for url: URL, endpoint: URL) -> URLRequest? {
        guard url.isWebURL, var components = URLComponents(url: endpoint, resolvingAgainstBaseURL: false) else { return nil }
        components.percentEncodedQuery = "url=" + encodeURIComponent(url.absoluteString)
        guard let requestURL = components.url else { return nil }
        var request = URLRequest(url: requestURL)
        request.httpMethod = "GET"
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        request.timeoutInterval = requestTimeout
        return request
    }

    /// JavaScript's `encodeURIComponent`: everything but letters, digits and `-_.!~*'()` is escaped
    /// (`urlQueryAllowed` would leave `&`, `=`, `/` and `?` alone and split the value).
    static func encodeURIComponent(_ text: String) -> String {
        text.addingPercentEncoding(withAllowedCharacters: unreserved) ?? text
    }

    private static let unreserved = CharacterSet(charactersIn: "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_.!~*'()")

    /// The proxy's JSON, or `nil` when it is not an object. Fields of the wrong type read as absent.
    static func decode(_ data: Data, for url: URL) -> LinkPreview? {
        guard let payload = try? JSONDecoder().decode(Payload.self, from: data) else { return nil }
        let title = payload.title.map { HTMLEntities.decode($0).trimmingCharacters(in: .whitespacesAndNewlines) }
        // The proxy hands over raw HTML attribute text: `&amp;` in an image URL must be `&` to load.
        let image = payload.image.flatMap { URL(string: HTMLEntities.decode($0).trimmingCharacters(in: .whitespacesAndNewlines)) }
        return LinkPreview(
            url: url,
            title: title?.isEmpty == false ? title : nil,
            imageURL: image?.isWebURL == true ? image : nil,
            kind: payload.type.flatMap(LinkPreview.Kind.init(rawValue:)) ?? .website
        )
    }

    private struct Payload: Decodable {
        let title: String?
        let image: String?
        let type: String?

        enum CodingKeys: String, CodingKey { case title, image, type }

        init(from decoder: any Decoder) throws {
            let container = try decoder.container(keyedBy: CodingKeys.self)
            title = try? container.decodeIfPresent(String.self, forKey: .title)
            image = try? container.decodeIfPresent(String.self, forKey: .image)
            type = try? container.decodeIfPresent(String.self, forKey: .type)
        }
    }
}

/// Decodes the HTML entities left in scraped titles and attribute values, in one pass so `&amp;lt;`
/// becomes `&lt;` and not `<`.
enum HTMLEntities {
    private static let named: [String: String] = [
        "amp": "&", "lt": "<", "gt": ">", "quot": "\"", "apos": "'", "nbsp": "\u{00A0}",
        "ndash": "\u{2013}", "mdash": "\u{2014}", "hellip": "\u{2026}", "bull": "\u{2022}", "middot": "\u{00B7}",
        "lsquo": "\u{2018}", "rsquo": "\u{2019}", "ldquo": "\u{201C}", "rdquo": "\u{201D}",
        "copy": "\u{00A9}", "reg": "\u{00AE}", "trade": "\u{2122}",
    ]

    static func decode(_ text: String) -> String {
        guard text.contains("&") else { return text }
        var result = ""
        var index = text.startIndex
        while index < text.endIndex {
            let character = text[index]
            guard character == "&", let end = text[index...].prefix(12).firstIndex(of: ";"),
                  let decoded = entity(String(text[text.index(after: index)..<end]))
            else {
                result.append(character)
                index = text.index(after: index)
                continue
            }
            result.append(decoded)
            index = text.index(after: end)
        }
        return result
    }

    /// The text of one entity without `&` and `;`: `amp`, `#39`, `#x27`.
    private static func entity(_ name: String) -> String? {
        if name.hasPrefix("#") {
            let digits = name.dropFirst()
            let value: UInt32?
            if let first = digits.first, first == "x" || first == "X" {
                value = UInt32(digits.dropFirst(), radix: 16)
            } else {
                value = UInt32(digits, radix: 10)
            }
            return value.flatMap { $0 > 0 ? Unicode.Scalar($0) : nil }.map { String(Character($0)) }
        }
        return named[name]
    }
}
