import LinkPresentation
import SwiftUI

/// `LPLinkMetadata` is an immutable value once fetched; it is never mutated after leaving the
/// provider, so sharing it across isolation domains is safe.
extension LPLinkMetadata: @unchecked @retroactive Sendable {}

/// Metadata cache so a URL is fetched once per process, like the web app's SWR-backed
/// `GenericPreview`.
actor LinkMetadataStore {
    static let shared = LinkMetadataStore()

    private var metadata: [URL: LPLinkMetadata] = [:]
    private var failures: Set<URL> = []
    private var inFlight: [URL: Task<LPLinkMetadata?, Never>] = [:]

    func metadata(for url: URL) async -> LPLinkMetadata? {
        if let cached = metadata[url] { return cached }
        if failures.contains(url) { return nil }
        if let task = inFlight[url] { return await task.value }
        let task = Task<LPLinkMetadata?, Never> {
            let provider = LPMetadataProvider()
            provider.timeout = 10
            return try? await provider.startFetchingMetadata(for: url)
        }
        inFlight[url] = task
        let result = await task.value
        inFlight[url] = nil
        if let result {
            metadata[url] = result
        } else {
            failures.insert(url)
        }
        return result
    }
}

/// Rich preview for the first external link in a post, the native counterpart of the web app's
/// `PostLinkEmbeds` (YouTube, Vimeo, X and generic pages all render through `LPLinkView`).
struct LinkPreviewView: View {
    let url: URL

    @State private var metadata: LPLinkMetadata?
    @State private var failed = false

    var body: some View {
        Group {
            if let metadata {
                LinkPresentationView(metadata: metadata)
                    .frame(maxWidth: .infinity)
                    .frame(minHeight: 80)
                    .clipShape(RoundedRectangle(cornerRadius: 8))
            } else if failed {
                Link(destination: url) {
                    HStack(spacing: Spacing.s2) {
                        Image(.iconLink).resizable().frame(width: 16, height: 16)
                        Text(PostContentParser.compactLabel(for: url))
                            .lineLimit(1)
                        Spacer()
                        Image(.iconExternalLink).resizable().frame(width: 16, height: 16)
                    }
                    .font(PubkyFont.caption)
                    .foregroundStyle(Color.baseSecondaryForeground)
                    .padding(Spacing.s3)
                    .background(Color.baseSecondary, in: RoundedRectangle(cornerRadius: 8))
                }
            } else {
                RoundedRectangle(cornerRadius: 8)
                    .fill(Color.baseSecondary)
                    .frame(height: 80)
                    .overlay(ProgressView().tint(Color.baseMutedForeground))
            }
        }
        .task(id: url) {
            metadata = nil
            failed = false
            if let fetched = await LinkMetadataStore.shared.metadata(for: url) {
                metadata = fetched
            } else {
                failed = true
            }
        }
        .accessibilityLabel("Link preview: \(PostContentParser.compactLabel(for: url))")
    }
}

private struct LinkPresentationView: UIViewRepresentable {
    let metadata: LPLinkMetadata

    func makeUIView(context: Context) -> LPLinkView {
        LPLinkView(metadata: metadata)
    }

    func updateUIView(_ view: LPLinkView, context: Context) {
        view.metadata = metadata
    }

    func sizeThatFits(_ proposal: ProposedViewSize, uiView: LPLinkView, context: Context) -> CGSize? {
        let width = proposal.width ?? 320
        let size = uiView.sizeThatFits(CGSize(width: width, height: .greatestFiniteMagnitude))
        return CGSize(width: width, height: min(size.height, 320))
    }
}
