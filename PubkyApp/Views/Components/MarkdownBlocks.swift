import Foundation
import SwiftUI

/// Block-level markdown for article bodies, derived from Foundation's markdown parser
/// (`presentationIntent`) so SwiftUI can lay out headings, lists, quotes, code and images that a
/// single `Text` cannot.
enum MarkdownBlock: Equatable {
    case heading(level: Int, AttributedString)
    case paragraph(AttributedString)
    case listItem(ordinal: Int?, depth: Int, AttributedString)
    case quote(AttributedString)
    case code(String)
    case image(destination: URL, alt: String)
    case rule

    /// What the block looks like, cut short: equal blocks share it (every rule, a short paragraph said
    /// twice, one picture used twice), so it is not an identity. `MarkdownBlockItem.id` adds the occurrence.
    var id: String {
        switch self {
        case .heading(let level, let text): return "h\(level):\(text.characters.count):\(String(text.characters.prefix(24)))"
        case .paragraph(let text): return "p:\(text.characters.count):\(String(text.characters.prefix(24)))"
        case .listItem(let ordinal, let depth, let text): return "li:\(ordinal ?? 0):\(depth):\(String(text.characters.prefix(24)))"
        case .quote(let text): return "q:\(String(text.characters.prefix(24)))"
        case .code(let code): return "code:\(code.hashValue)"
        case .image(let destination, _): return "img:\(destination.absoluteString)"
        case .rule: return "hr"
        }
    }
}

/// A block with the identity `ForEach` needs: unique within its article and stable while the article's
/// text is the same.
struct MarkdownBlockItem: Identifiable, Equatable {
    let id: String
    let block: MarkdownBlock
}

enum MarkdownBlockParser {
    /// The blocks of `markdown` with unique ids: the block's own `id` plus how many equal-looking blocks
    /// came before it, so two `---` rules, or a picture used twice, never collide.
    static func items(from markdown: String, resolver: InAppLinkResolver = .production) -> [MarkdownBlockItem] {
        identify(blocks(from: markdown, resolver: resolver))
    }

    static func identify(_ blocks: [MarkdownBlock]) -> [MarkdownBlockItem] {
        var seen: [String: Int] = [:]
        return blocks.map { block in
            let base = block.id
            let occurrence = seen[base, default: 0]
            seen[base] = occurrence + 1
            return MarkdownBlockItem(id: "\(base)#\(occurrence)", block: block)
        }
    }

    /// Parses `markdown` into blocks. Inline text is enriched by `PostContentParser` (links,
    /// hashtags, mentions, in-app routing); markdown links are honoured because articles allow them.
    static func blocks(from markdown: String, resolver: InAppLinkResolver = .production) -> [MarkdownBlock] {
        let options = AttributedString.MarkdownParsingOptions(interpretedSyntax: .full, failurePolicy: .returnPartiallyParsedIfPossible)
        guard let parsed = try? AttributedString(markdown: markdown, options: options) else {
            return [.paragraph(PostContentParser.attributedString(for: markdown, resolver: resolver))]
        }

        var blocks: [MarkdownBlock] = []
        var currentKey: Int?
        var currentIntent: PresentationIntent?
        var buffer = AttributedString()

        func flush() {
            defer { buffer = AttributedString(); currentKey = nil; currentIntent = nil }
            guard let intent = currentIntent else { return }
            let text = PostContentParser.enrich(buffer, resolver: resolver, allowMarkdownLinks: true)
            let isBlank = text.characters.allSatisfy(\.isWhitespace)
            for component in intent.components {
                switch component.kind {
                case .header(let level):
                    if !isBlank { blocks.append(.heading(level: level, text)) }
                    return
                case .codeBlock:
                    blocks.append(.code(String(buffer.characters).trimmingCharacters(in: .newlines)))
                    return
                case .thematicBreak:
                    blocks.append(.rule)
                    return
                default:
                    continue
                }
            }
            if isBlank { return }
            if let item = intent.components.first(where: { if case .listItem = $0.kind { return true } else { return false } }),
               case .listItem(let ordinal) = item.kind {
                let ordered = intent.components.contains { if case .orderedList = $0.kind { return true } else { return false } }
                let depth = intent.components.filter { if case .listItem = $0.kind { return true } else { return false } }.count
                blocks.append(.listItem(ordinal: ordered ? ordinal : nil, depth: depth, text))
            } else if intent.components.contains(where: { if case .blockQuote = $0.kind { return true } else { return false } }) {
                blocks.append(.quote(text))
            } else {
                blocks.append(.paragraph(text))
            }
        }

        for run in parsed.runs {
            if let image = run.imageURL {
                flush()
                blocks.append(.image(destination: image, alt: String(parsed[run.range].characters)))
                continue
            }
            let intent = run.presentationIntent
            let key = intent?.components.first?.identity
            if key != currentKey {
                flush()
                currentKey = key
                currentIntent = intent ?? PresentationIntent(.paragraph, identity: -1)
            }
            var slice = AttributedString(parsed[run.range])
            slice.presentationIntent = nil
            buffer.append(slice)
        }
        flush()
        return blocks
    }
}

/// Renders article blocks with the design typography. Inline images resolve `attachment:n` against
/// the post's attachments (CDN `main` variant); other image URLs load directly.
struct MarkdownBlocksView: View {
    let items: [MarkdownBlockItem]
    let attachments: [NexusFileDetails]
    /// Raw stored `post.details.attachments` URIs in slot order, so inline `attachment:n` never shifts when a 0.x file
    /// fails to hydrate or a URI repeats (web `PostArticleDetail`).
    var attachmentURIs: [String]? = nil
    let endpoints: NexusEndpoints

    @Environment(LocalPostsModel.self) private var localPosts: LocalPostsModel?

    var body: some View {
        VStack(alignment: .leading, spacing: Spacing.s3) {
            ForEach(items) { item in
                view(for: item.block)
            }
        }
    }

    @ViewBuilder
    private func view(for block: MarkdownBlock) -> some View {
        switch block {
        case .heading(let level, let text):
            InlineText(text: text, font: headingFont(level), color: .baseForeground)
                .padding(.top, Spacing.s2)
        case .paragraph(let text):
            InlineText(text: text, font: PostTextView.compactFont, color: .baseSecondaryForeground)
        case .listItem(let ordinal, let depth, let text):
            HStack(alignment: .firstTextBaseline, spacing: Spacing.s2) {
                Text(ordinal.map { "\($0)." } ?? "•")
                    .font(PostTextView.compactFont)
                    .foregroundStyle(Color.baseMutedForeground)
                    .frame(minWidth: 16, alignment: .trailing)
                InlineText(text: text, font: PostTextView.compactFont, color: .baseSecondaryForeground)
            }
            .padding(.leading, CGFloat(max(0, depth - 1)) * Spacing.s4)
        case .quote(let text):
            HStack(alignment: .top, spacing: Spacing.s3) {
                Rectangle().fill(Color.baseBrand).frame(width: 2)
                InlineText(text: text, font: PostTextView.compactFont, color: .baseMutedForeground)
            }
        case .code(let code):
            ScrollView(.horizontal, showsIndicators: false) {
                Text(code)
                    .font(.system(.footnote, design: .monospaced))
                    .foregroundStyle(Color.baseSecondaryForeground)
                    .padding(Spacing.s3)
            }
            .background(Color.baseSecondary.opacity(0.5), in: RoundedRectangle(cornerRadius: 8))
        case .image(let destination, let alt):
            if let url = imageURL(for: destination) {
                Color.baseSecondary
                    .aspectRatio(16 / 10, contentMode: .fit)
                    .overlay {
                        CachedAsyncImage(url: url) { phase in
                            switch phase {
                            case .success(let image): image.resizable().scaledToFill()
                            case .empty: ProgressView().tint(Color.baseMutedForeground)
                            case .failure: Image(.iconPicture).resizable().frame(width: 24, height: 24).foregroundStyle(Color.baseMutedForeground)
                            @unknown default: EmptyView()
                            }
                        }
                    }
                    .clipShape(RoundedRectangle(cornerRadius: 8))
                    .accessibilityLabel(alt.isEmpty ? "Image" : alt)
            }
        case .rule:
            Rectangle().fill(Color.baseBorder).frame(height: 1).padding(.vertical, Spacing.s2)
        }
    }

    private func headingFont(_ level: Int) -> Font {
        switch level {
        case 1: return .custom(PubkyFont.Family.bold, size: 30, relativeTo: .title)
        case 2: return .custom(PubkyFont.Family.bold, size: 24, relativeTo: .title2)
        case 3: return .custom(PubkyFont.Family.bold, size: 20, relativeTo: .title3)
        default: return .custom(PubkyFont.Family.bold, size: 18, relativeTo: .headline)
        }
    }

    /// `attachment:n` → resolves slot `n` per stored URI in `attachmentURIs` (falling back to `attachments[n]`);
    /// anything else as-is (http(s) only).
    private func imageURL(for destination: URL) -> URL? {
        Self.resolveImageURL(
            for: destination,
            attachments: attachments,
            attachmentURIs: attachmentURIs,
            endpoints: endpoints,
            localFile: { localPosts?.localFileURL(for: $0) }
        )
    }

    nonisolated static func resolveImageURL(
        for destination: URL,
        attachments: [NexusFileDetails],
        attachmentURIs: [String]? = nil,
        endpoints: NexusEndpoints,
        localFile: (String) -> URL? = { _ in nil }
    ) -> URL? {
        if destination.scheme == "attachment" {
            guard let slot = ArticleContent.attachmentSlot(of: destination) else { return nil }
            if let uris = attachmentURIs {
                guard uris.indices.contains(slot) else { return nil }
                let uri = uris[slot]
                if let local = localFile(uri) { return local }
                if let file = NexusFileDetails.v1Media(uri: uri) {
                    return file.isImage ? endpoints.fileURL(relativePath: file.urls.main) : nil
                }
                if let file = attachments.first(where: { $0.uri == uri }), file.isImage {
                    return endpoints.fileURL(relativePath: file.urls.main)
                }
                return nil
            }
            guard attachments.indices.contains(slot), attachments[slot].isImage else { return nil }
            return localFile(attachments[slot].uri) ?? endpoints.fileURL(relativePath: attachments[slot].urls.main)
        }
        guard let scheme = destination.scheme?.lowercased(), scheme == "http" || scheme == "https" else { return nil }
        return destination
    }
}

/// `Text` with the app's link routing, for one enriched block.
private struct InlineText: View {
    let text: AttributedString
    let font: Font
    let color: Color

    @Environment(\.postLinkHandler) private var linkHandler
    @Environment(\.openURL) private var openURL
    @Environment(\.mentionNames) private var mentionNames
    @Environment(LocalProfileModel.self) private var localProfile: LocalProfileModel?

    var body: some View {
        let mentioned = PostContentParser.mentionedPubkys(in: text)
        Text(MentionNames.display(text, mentioned: mentioned, store: mentionNames, localProfile: localProfile))
            .font(font)
            .foregroundStyle(color)
            .tint(Color.baseBrand)
            .fixedSize(horizontal: false, vertical: true)
            .textSelection(.enabled)
            .environment(\.openURL, OpenURLAction { url in
                guard let link = PostLink(url: url) else { return .discarded }
                switch link {
                case .external(let external): openURL(external)
                case .profile, .tag, .post: linkHandler.open(link)
                }
                return .handled
            })
            .task(id: mentioned) { mentionNames?.request(mentioned) }
    }
}
