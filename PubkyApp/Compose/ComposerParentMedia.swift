import SwiftUI

/// The parent's images and videos as a row of small squares (web `PostAttachments`, compact). Images load
/// the CDN's `small` rendition; a video is a still tile with a play glyph, because nothing plays or
/// downloads from the composer. More than `maxThumbnails` put a "+N" on the last tile.
struct ComposerParentThumbnails: View {
    let content: ComposerParentContent
    let endpoints: NexusEndpoints

    /// Largest side of a tile; they shrink together when the row is narrower than four of them.
    private static let maxSide: CGFloat = 72

    var body: some View {
        let tiles = content.thumbnails
        HStack(spacing: Spacing.s2) {
            ForEach(Array(tiles.enumerated()), id: \.element.uri) { index, file in
                tile(file, overflow: index == tiles.count - 1 ? content.hiddenThumbnailCount : 0)
            }
            Spacer(minLength: 0)
        }
    }

    private func tile(_ file: NexusFileDetails, overflow: Int) -> some View {
        Color.baseSecondary
            .aspectRatio(1, contentMode: .fit)
            .frame(maxWidth: Self.maxSide)
            .overlay {
                if file.isVideo {
                    Image(.iconPlay).resizable().frame(width: 24, height: 24).foregroundStyle(Color.baseForeground)
                } else {
                    RemoteImage(url: endpoints.fileURL(relativePath: file.urls.smallOrMain), fileURI: file.uri)
                }
            }
            .overlay {
                if overflow > 0 {
                    ZStack {
                        Color.baseBackground.opacity(0.7)
                        Text("+\(overflow)")
                            .font(.custom(PubkyFont.Family.bold, size: 16, relativeTo: .body))
                            .foregroundStyle(Color.baseForeground)
                    }
                }
            }
            .clipShape(RoundedRectangle(cornerRadius: 8))
    }
}

/// A file or audio attachment as a one-line chip: type icon, name, size. Not a link and not a player.
struct ComposerParentFileChip: View {
    let file: NexusFileDetails

    var body: some View {
        HStack(spacing: Spacing.s2) {
            Image(file.isAudio ? .iconMusic : .iconFile)
                .resizable()
                .frame(width: 16, height: 16)
                .foregroundStyle(Color.baseMutedForeground)
            Text(file.name)
                .font(PubkyFont.caption)
                .foregroundStyle(Color.baseSecondaryForeground)
                .lineLimit(1)
                .truncationMode(.middle)
            Spacer(minLength: Spacing.s2)
            if let sizeLabel = file.sizeLabel {
                Text(sizeLabel)
                    .font(PubkyFont.label)
                    .foregroundStyle(Color.baseMutedForeground)
                    .lineLimit(1)
            }
        }
        .padding(.horizontal, Spacing.s3)
        .padding(.vertical, Spacing.s2)
        .background(Color.baseSecondary.opacity(0.5), in: RoundedRectangle(cornerRadius: 8))
    }
}
