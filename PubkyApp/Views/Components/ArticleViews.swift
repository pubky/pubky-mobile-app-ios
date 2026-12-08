import SwiftUI

/// Feed rendering of a `kind: long` post (web `PostArticle`): newspaper icon + title, the first
/// paragraph clamped to three lines, and the cover image (`attachments[0]`, `feed` variant) unless
/// the body uses slot 0 inline.
struct ArticleCardView: View {
    let article: ArticleContent
    let attachments: [NexusFileDetails]
    /// Raw stored `post.details.attachments` URIs in slot order so slot-0 cover checks never shift on missing details.
    var attachmentURIs: [String]? = nil
    let endpoints: NexusEndpoints

    @Environment(LocalPostsModel.self) private var localPosts: LocalPostsModel?

    var body: some View {
        VStack(alignment: .leading, spacing: Spacing.s3) {
            HStack(alignment: .top, spacing: Spacing.s2) {
                Image(.iconNewspaper)
                    .resizable()
                    .frame(width: 20, height: 20)
                    .foregroundStyle(Color.baseForeground)
                    .padding(.top, 2)
                Text(article.title)
                    .font(.custom(PubkyFont.Family.bold, size: 20, relativeTo: .title3))
                    .foregroundStyle(Color.baseForeground)
                    .fixedSize(horizontal: false, vertical: true)
            }
            .accessibilityAddTraits(.isHeader)

            if !article.excerpt.isEmpty {
                PostTextView(content: article.excerpt, lineLimit: 3)
            }

            if let cover = coverURL {
                Color.baseSecondary
                    .aspectRatio(16 / 9, contentMode: .fit)
                    .overlay {
                        CachedAsyncImage(url: cover) { phase in
                            switch phase {
                            case .success(let image): image.resizable().scaledToFill()
                            case .empty: ProgressView().tint(Color.baseMutedForeground)
                            case .failure: Image(.iconPicture).resizable().frame(width: 24, height: 24).foregroundStyle(Color.baseMutedForeground)
                            @unknown default: EmptyView()
                            }
                        }
                    }
                    .clipShape(RoundedRectangle(cornerRadius: 8))
                    .accessibilityLabel("Cover image")
            }
        }
    }

    private var coverURL: URL? {
        Self.coverURL(
            attachments: attachments,
            attachmentURIs: attachmentURIs,
            article: article,
            path: { $0.feedOrMain },
            endpoints: endpoints,
            localFile: { localPosts?.localFileURL(for: $0) }
        )
    }

    /// Resolves the article's cover image per web `resolveArticleCover` (after pubky/pubky-app#3253 removed rule A'):
    /// - Rule A: when the envelope carries a `cover_image` key (`hasCoverImageField`), use that URI if it resolves
    ///   to an image, or `nil` when `null`/empty (never falls back to slot 0).
    /// - Rule B: for 0.x articles without `cover_image`, slot 0 of raw `attachmentURIs` (or `attachments.first` when
    ///   raw URIs aren't supplied) unless the body references `attachment:0`.
    nonisolated static func coverURL(
        attachments: [NexusFileDetails],
        attachmentURIs: [String]? = nil,
        article: ArticleContent,
        path: (NexusFileURLs) -> String,
        endpoints: NexusEndpoints,
        localFile: (String) -> URL?
    ) -> URL? {
        func resolve(_ uri: String) -> URL? {
            if let local = localFile(uri) { return local }
            if let file = NexusFileDetails.v1Media(uri: uri) {
                return file.isImage ? endpoints.fileURL(relativePath: path(file.urls)) : nil
            }
            if let file = attachments.first(where: { $0.uri == uri }) {
                return file.isImage ? endpoints.fileURL(relativePath: path(file.urls)) : nil
            }
            return nil
        }

        if article.hasCoverImageField {
            guard let coverURI = article.coverImage else { return nil }
            return resolve(coverURI)
        }
        guard !article.referencesSlotZero else { return nil }
        if let rawFirst = attachmentURIs?.first {
            return resolve(rawFirst)
        }
        guard let first = attachments.first, first.isImage else { return nil }
        return localFile(first.uri) ?? endpoints.fileURL(relativePath: path(first.urls))
    }
}

/// Detail rendering (web `PostArticleDetail`): title as the headline, cover, then the full body.
struct ArticleDetailView: View {
    let article: ArticleContent
    let attachments: [NexusFileDetails]
    var attachmentURIs: [String]? = nil
    let endpoints: NexusEndpoints

    @Environment(LocalPostsModel.self) private var localPosts: LocalPostsModel?

    var body: some View {
        VStack(alignment: .leading, spacing: Spacing.s4) {
            Text(article.title)
                .font(.custom(PubkyFont.Family.bold, size: 30, relativeTo: .title))
                .foregroundStyle(Color.baseForeground)
                .fixedSize(horizontal: false, vertical: true)
                .accessibilityAddTraits(.isHeader)

            if let cover = coverURL {
                Color.baseSecondary
                    .aspectRatio(16 / 9, contentMode: .fit)
                    .overlay {
                        CachedAsyncImage(url: cover) { phase in
                            switch phase {
                            case .success(let image): image.resizable().scaledToFill()
                            case .empty: ProgressView().tint(Color.baseMutedForeground)
                            case .failure: Image(.iconPicture).resizable().frame(width: 24, height: 24).foregroundStyle(Color.baseMutedForeground)
                            @unknown default: EmptyView()
                            }
                        }
                    }
                    .clipShape(RoundedRectangle(cornerRadius: 8))
                    .accessibilityLabel("Cover image")
            }

            MarkdownBlocksView(
                items: PostRenderCache.shared.blockItems(fromMarkdown: article.body),
                attachments: attachments,
                attachmentURIs: attachmentURIs,
                endpoints: endpoints
            )
        }
    }

    private var coverURL: URL? {
        ArticleCardView.coverURL(
            attachments: attachments,
            attachmentURIs: attachmentURIs,
            article: article,
            path: { $0.main },
            endpoints: endpoints,
            localFile: { localPosts?.localFileURL(for: $0) }
        )
    }
}
