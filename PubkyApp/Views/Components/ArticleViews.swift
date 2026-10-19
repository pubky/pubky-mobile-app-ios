import SwiftUI

/// Feed rendering of a `kind: long` post (web `PostArticle`): newspaper icon + title, the first
/// paragraph clamped to three lines, and the cover image (`attachments[0]`, `feed` variant) unless
/// the body uses slot 0 inline.
struct ArticleCardView: View {
    let article: ArticleContent
    let attachments: [NexusFileDetails]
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
        Self.coverURL(attachments: attachments, article: article, path: { $0.feedOrMain }, endpoints: endpoints, localFile: { localPosts?.localFileURL(for: $0) })
    }

    /// The cover: the first attachment when it is an image and the body does not use slot 0 inline, at the CDN
    /// rendition `path` picks. A file the viewer just uploaded is read from the local copy `localFile` keeps while it
    /// keeps it (as `RemoteImage` does for photos), because the CDN may not have it yet.
    static func coverURL(attachments: [NexusFileDetails], article: ArticleContent, path: (NexusFileURLs) -> String, endpoints: NexusEndpoints, localFile: (String) -> URL?) -> URL? {
        guard let first = attachments.first, first.isImage, !article.referencesSlotZero else { return nil }
        return localFile(first.uri) ?? endpoints.fileURL(relativePath: path(first.urls))
    }
}

/// Detail rendering (web `PostArticleDetail`): title as the headline, cover, then the full body.
struct ArticleDetailView: View {
    let article: ArticleContent
    let attachments: [NexusFileDetails]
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

            MarkdownBlocksView(items: PostRenderCache.shared.blockItems(fromMarkdown: article.body), attachments: attachments, endpoints: endpoints)
        }
    }

    private var coverURL: URL? {
        ArticleCardView.coverURL(attachments: attachments, article: article, path: { $0.main }, endpoints: endpoints, localFile: { localPosts?.localFileURL(for: $0) })
    }
}
