import SwiftUI

extension EnvironmentValues {
    /// The preview loader, installed by the app. `nil` (SwiftUI previews) leaves cards as compact links
    /// and fetches nothing.
    @Entry var linkPreviews: LinkPreviewService?
}

/// What a card shows for a finished lookup, following the web's `GenericPreview` by `type`.
enum LinkPreviewContent: Equatable {
    /// A page: title, host and social image, the design's card.
    case page(title: String?, image: URL?)
    /// The link is itself an image (`type: 'image'`); the web shows it inline, straight from its host.
    case image(URL)
    /// Host and link icon: failures, pages that told us nothing, and audio and video, which the web
    /// plays inline from the linked host and which we never fetch from here.
    case compact

    init(_ outcome: LinkPreviewOutcome) {
        guard case .preview(let preview) = outcome else {
            self = .compact
            return
        }
        switch preview.kind {
        case .image:
            self = .image(preview.url)
        case .website:
            self = preview.title == nil && preview.imageURL == nil ? .compact : .page(title: preview.title, image: preview.imageURL)
        case .video, .audio:
            self = .compact
        }
    }
}

/// Rich preview for the first external link in a post, the native counterpart of the web app's
/// `PostLinkEmbeds` generic card. Metadata comes from pubky.app's proxy (`LinkPreviewService`), so
/// the linked site never sees the reader; the card is a `Button` over the environment `openURL`, so
/// the "Leave Pubky?" confirmation applies and a tap does not also open the post behind it.
struct LinkPreviewView: View {
    enum Style {
        /// The feed's card: a 16:9 page image over the title and host.
        case card
        /// For a quoted post (the reply composer): a thumbnail beside the title and host, the linked image
        /// capped at a small height. Same lookup and same "Leave Pubky?" tap; only the layout is smaller.
        case compact
    }

    let url: URL
    var style: Style = .card

    @Environment(\.linkPreviews) private var previews
    @Environment(\.openURL) private var openURL
    @State private var loaded: LinkPreviewOutcome?
    /// Set when the page's image (or the linked image itself) cannot be loaded; the web hides it.
    @State private var imageFailed = false

    private static let shape = RoundedRectangle(cornerRadius: 8)
    private static let thumbnailSide: CGFloat = 56
    private static let compactImageHeight: CGFloat = 120

    var body: some View {
        content
            .task(id: url) {
                imageFailed = false
                guard let previews else { return }
                loaded = nil
                let outcome = await previews.load(url)
                guard !Task.isCancelled else { return }
                loaded = outcome
            }
    }

    /// `nil` while loading. A remembered outcome shows from the first frame, so a card that scrolls
    /// back does not flash its placeholder and shift the list.
    private var outcome: LinkPreviewOutcome? {
        guard let previews else { return .unavailable }
        return loaded ?? previews.cachedOutcome(for: url)
    }

    @ViewBuilder
    private var content: some View {
        switch outcome.map(LinkPreviewContent.init) {
        case nil:
            Self.shape
                .fill(Color.baseSecondary)
                .frame(height: style == .compact ? Self.thumbnailSide + Spacing.s4 : 80)
                .overlay(ProgressView().tint(Color.baseMutedForeground))
                .accessibilityLabel("Loading link preview")
        case .page(let title, let image)?:
            if style == .compact {
                compactPageCard(title: title, image: imageFailed ? nil : image)
            } else {
                pageCard(title: title, image: imageFailed ? nil : image)
            }
        case .image(let source)?:
            if imageFailed { compactLink } else { imageCard(source) }
        case .compact?:
            compactLink
        }
    }

    // MARK: Cards

    private func pageCard(title: String?, image: URL?) -> some View {
        Button {
            Self.open(url, using: openURL)
        } label: {
            VStack(alignment: .leading, spacing: 0) {
                if let image {
                    Color.baseSecondary
                        .aspectRatio(16 / 9, contentMode: .fit)
                        .overlay {
                            CachedAsyncImage(url: image) { phase in
                                switch phase {
                                case .success(let loaded): loaded.resizable().scaledToFill()
                                case .failure: Color.clear.onAppear { imageFailed = true }
                                default: ProgressView().tint(Color.baseMutedForeground)
                                }
                            }
                        }
                        .clipped()
                }
                VStack(alignment: .leading, spacing: Spacing.s1) {
                    if let title {
                        Text(title)
                            .font(.custom(PubkyFont.Family.medium, size: 18, relativeTo: .body))
                            .foregroundStyle(Color.baseForeground)
                            .lineLimit(2)
                            .multilineTextAlignment(.leading)
                    }
                    Text(PostContentParser.compactLabel(for: url))
                        .font(PubkyFont.caption)
                        .foregroundStyle(Color.baseMutedForeground)
                        .lineLimit(1)
                }
                .padding(Spacing.s3)
                .frame(maxWidth: .infinity, alignment: .leading)
            }
            .background(Color.baseSecondary, in: Self.shape)
            .clipShape(Self.shape)
            .contentShape(Self.shape)
        }
        .buttonStyle(.plain)
        .accessibilityLabel("Link preview: \([title, PostContentParser.compactLabel(for: url)].compactMap { $0 }.joined(separator: ", "))")
        .accessibilityHint("Opens the link")
        .accessibilityAddTraits(.isLink)
        .accessibilityIdentifier(AccessibilityID.linkPreview)
    }

    /// The card for a quoted post: the page image as a square thumbnail, then title (two lines) and host.
    private func compactPageCard(title: String?, image: URL?) -> some View {
        Button {
            Self.open(url, using: openURL)
        } label: {
            HStack(spacing: Spacing.s3) {
                if let image {
                    Color.baseBackground
                        .frame(width: Self.thumbnailSide, height: Self.thumbnailSide)
                        .overlay {
                            CachedAsyncImage(url: image, points: Self.thumbnailSide) { phase in
                                switch phase {
                                case .success(let loaded): loaded.resizable().scaledToFill()
                                case .failure: Color.clear.onAppear { imageFailed = true }
                                default: ProgressView().tint(Color.baseMutedForeground)
                                }
                            }
                        }
                        .clipShape(RoundedRectangle(cornerRadius: 6))
                        .accessibilityHidden(true)
                }
                VStack(alignment: .leading, spacing: 2) {
                    if let title {
                        Text(title)
                            .font(.custom(PubkyFont.Family.medium, size: 14, relativeTo: .subheadline))
                            .foregroundStyle(Color.baseForeground)
                            .lineLimit(2)
                            .multilineTextAlignment(.leading)
                    }
                    Text(PostContentParser.compactLabel(for: url))
                        .font(PubkyFont.label)
                        .foregroundStyle(Color.baseMutedForeground)
                        .lineLimit(1)
                }
                Spacer(minLength: 0)
            }
            .padding(Spacing.s2)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(Color.baseSecondary, in: Self.shape)
            .contentShape(Self.shape)
        }
        .buttonStyle(.plain)
        .accessibilityLabel("Link preview: \([title, PostContentParser.compactLabel(for: url)].compactMap { $0 }.joined(separator: ", "))")
        .accessibilityHint("Opens the link")
        .accessibilityAddTraits(.isLink)
        .accessibilityIdentifier(AccessibilityID.linkPreview)
    }

    private func imageCard(_ source: URL) -> some View {
        Button {
            Self.open(url, using: openURL)
        } label: {
            CachedAsyncImage(url: source) { phase in
                switch phase {
                case .success(let image): image.resizable().scaledToFit().frame(maxWidth: .infinity)
                case .failure: Color.clear.frame(height: 1).onAppear { imageFailed = true }
                default: ProgressView().tint(Color.baseMutedForeground).frame(maxWidth: .infinity).frame(height: 80)
                }
            }
            .frame(maxHeight: style == .compact ? Self.compactImageHeight : 360)
            .clipShape(Self.shape)
            .contentShape(Self.shape)
        }
        .buttonStyle(.plain)
        .accessibilityLabel("Image link: \(PostContentParser.compactLabel(for: url))")
        .accessibilityHint("Opens the link")
        .accessibilityAddTraits(.isLink)
        .accessibilityIdentifier(AccessibilityID.linkPreview)
    }

    /// Host and icons, the design's fallback when there is nothing richer to show.
    private var compactLink: some View {
        Button {
            Self.open(url, using: openURL)
        } label: {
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
            .background(Color.baseSecondary, in: Self.shape)
            .contentShape(Self.shape)
        }
        .buttonStyle(.plain)
        .accessibilityLabel("Link: \(PostContentParser.compactLabel(for: url))")
        .accessibilityHint("Opens the link")
        .accessibilityAddTraits(.isLink)
        .accessibilityIdentifier(AccessibilityID.linkPreview)
    }

    /// A tap hands the link as the author wrote it to `openURL`: the app's action asks "Leave Pubky?"
    /// first when the privacy setting is on, and no other path (no UIKit view) can open it.
    static func open(_ url: URL, using openURL: OpenURLAction) {
        openURL(url)
    }
}
