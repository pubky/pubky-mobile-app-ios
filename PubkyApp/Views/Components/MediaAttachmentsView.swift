import AVKit
import SwiftUI

/// Attachments split by media type like the web app's `PostAttachments`: images and videos in a
/// grid (images via the CDN `feed` variant, videos via `main`), audio as a player row, anything
/// else as a file row that opens the `main` URL. An image the viewer just published shows from its
/// local file (`LocalPostsModel`) while the CDN may not have it yet.
///
/// A card shows at most `maxVisibleMedia` images and videos, the last one badged with how many more there are; the
/// post's detail shows them all (web `PostAttachmentsImagesAndVideos`: `MAX_VISIBLE_MEDIA` and its "+N" overlay in
/// the list layout, every item elsewhere).
struct MediaAttachmentsView: View {
    let files: [NexusFileDetails]
    let endpoints: NexusEndpoints
    /// The post's detail: every image and video.
    var showsAll = false

    /// Web `MAX_VISIBLE_MEDIA`.
    nonisolated static let maxVisibleMedia = 4

    /// The images and videos a view draws, and how many it leaves out (the "+N" on the last tile).
    nonisolated static func visibleMedia(_ visual: [NexusFileDetails], showsAll: Bool) -> (shown: [NexusFileDetails], hidden: Int) {
        let shown = showsAll ? visual : Array(visual.prefix(maxVisibleMedia))
        return (shown, visual.count - shown.count)
    }

    var body: some View {
        let visual = files.filter { $0.isImage || $0.isVideo }
        let audios = files.filter(\.isAudio)
        let others = files.filter { !$0.isImage && !$0.isVideo && !$0.isAudio }
        let (shown, hiddenCount) = Self.visibleMedia(visual, showsAll: showsAll)

        VStack(alignment: .leading, spacing: Spacing.s2) {
            if !visual.isEmpty {
                VisualGrid(files: shown, hiddenCount: hiddenCount, endpoints: endpoints)
            }
            ForEach(audios, id: \.uri) { file in
                AudioAttachmentRow(url: endpoints.fileURL(relativePath: file.urls.main), name: file.name)
            }
            ForEach(others, id: \.uri) { file in
                FileAttachmentRow(file: file, url: endpoints.fileURL(relativePath: file.urls.main))
            }
        }
    }
}

private struct VisualGrid: View {
    let files: [NexusFileDetails]
    /// Images and videos left out: a "+N" on the last tile.
    let hiddenCount: Int
    let endpoints: NexusEndpoints

    var body: some View {
        let columns = files.count == 1 ? 1 : 2
        LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: Spacing.s2), count: columns), spacing: Spacing.s2) {
            ForEach(files, id: \.uri) { file in
                Color.baseSecondary
                    .aspectRatio(files.count == 1 ? 16 / 10 : 1, contentMode: .fit)
                    .overlay {
                        if file.isVideo {
                            VideoAttachment(url: endpoints.fileURL(relativePath: file.urls.main), name: file.name)
                        } else {
                            RemoteImage(url: endpoints.fileURL(relativePath: file.urls.feedOrMain), points: files.count == 1 ? 320 : 180, fileURI: file.uri)
                                .accessibilityLabel(file.name)
                        }
                    }
                    .overlay(alignment: .bottomTrailing) {
                        if hiddenCount > 0, file.uri == files.last?.uri {
                            MoreMediaBadge(count: hiddenCount)
                        }
                    }
                    .clipShape(RoundedRectangle(cornerRadius: 8))
            }
        }
    }
}

/// "+N" in a dark circle at the bottom right of the last tile (web `REMAINING_OVERLAY_CLASS`).
private struct MoreMediaBadge: View {
    let count: Int

    var body: some View {
        Text("+\(count)")
            .font(.custom(PubkyFont.Family.bold, size: 16, relativeTo: .body))
            .foregroundStyle(Color.white)
            .frame(minWidth: 40, minHeight: 40)
            .background(Color.black.opacity(0.8), in: Circle())
            .overlay(Circle().strokeBorder(Color.baseSecondaryForeground.opacity(0.4), lineWidth: 1))
            .padding(Spacing.s3)
            // Only a label (iOS has no carousel to open): taps reach a video's controls underneath.
            .allowsHitTesting(false)
            .accessibilityLabel("\(count) more")
    }
}

struct RemoteImage: View {
    let url: URL
    /// The longest side the picture is drawn at, in points (see `CachedAsyncImage`).
    var points: CGFloat = 320
    /// The `pubky://…/files/{id}` the picture belongs to: a post the viewer just published shows it from the local
    /// file it was uploaded from, while the CDN may not have it yet.
    var fileURI: String?

    @Environment(LocalPostsModel.self) private var localPosts: LocalPostsModel?

    var body: some View {
        CachedAsyncImage(url: fileURI.flatMap { localPosts?.localFileURL(for: $0) } ?? url, points: points) { phase in
            switch phase {
            case .success(let image):
                image.resizable().scaledToFill()
                    .accessibilityIdentifier(AccessibilityID.loadedImage)
            case .empty:
                ProgressView().tint(Color.baseMutedForeground)
            case .failure:
                Image(.iconPicture).resizable().frame(width: 24, height: 24).foregroundStyle(Color.baseMutedForeground)
            @unknown default:
                EmptyView()
            }
        }
    }
}

/// A poster and a Play button; the player is made, and plays, only when the user asks. It is let go again when
/// the card leaves the screen.
private struct VideoAttachment: View {
    let name: String
    @State private var playback: MediaPlayback<AVPlayerEngine>

    init(url: URL, name: String) {
        self.name = name
        _playback = State(initialValue: MediaPlayback { AVPlayerEngine(url: url) })
    }

    var body: some View {
        ZStack {
            if let engine = playback.engine {
                VideoPlayer(player: engine.player)
            } else {
                Color.baseSecondary
                Button {
                    playback.play()
                } label: {
                    Image(.iconPlay)
                        .resizable()
                        .frame(width: 32, height: 32)
                        .foregroundStyle(Color.baseForeground)
                        .frame(width: 64, height: 64)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel("Play video \(name)")
            }
        }
        .onDisappear { playback.release() }
    }
}

/// Play and pause; at the end of the item the button goes back to Play and the next tap plays it again from
/// the start. The audio session is `.playback` while it plays (see `PlaybackCoordinator`), and a second audio
/// row starting stops this one.
private struct AudioAttachmentRow: View {
    let name: String
    @State private var playback: MediaPlayback<AVPlayerEngine>

    init(url: URL, name: String) {
        self.name = name
        _playback = State(initialValue: MediaPlayback { AVPlayerEngine(url: url) })
    }

    var body: some View {
        HStack(spacing: Spacing.s3) {
            Button {
                playback.toggle()
            } label: {
                Image(systemName: playback.isPlaying ? "pause.fill" : "play.fill")
                    .frame(width: 32, height: 32)
                    .background(Color.baseSecondary, in: Circle())
                    .foregroundStyle(Color.baseForeground)
            }
            .accessibilityLabel(playback.isPlaying ? "Pause \(name)" : "Play \(name)")
            Image(.iconMusic).resizable().frame(width: 16, height: 16).foregroundStyle(Color.baseMutedForeground)
            Text(name).font(PubkyFont.caption).foregroundStyle(Color.baseSecondaryForeground).lineLimit(1)
            Spacer()
        }
        .padding(Spacing.s3)
        .background(Color.baseSecondary.opacity(0.5), in: RoundedRectangle(cornerRadius: 8))
        .onDisappear { playback.release() }
    }
}

private struct FileAttachmentRow: View {
    let file: NexusFileDetails
    let url: URL

    var body: some View {
        Link(destination: url) {
            HStack(spacing: Spacing.s3) {
                Image(.iconFile).resizable().frame(width: 20, height: 20).foregroundStyle(Color.baseMutedForeground)
                VStack(alignment: .leading, spacing: 2) {
                    Text(file.name).font(PubkyFont.caption).foregroundStyle(Color.baseForeground).lineLimit(1)
                    Text(ByteCountFormatter.string(fromByteCount: file.size, countStyle: .file))
                        .font(PubkyFont.label).foregroundStyle(Color.baseMutedForeground)
                }
                Spacer()
                Image(.iconDownload).resizable().frame(width: 16, height: 16).foregroundStyle(Color.baseMutedForeground)
            }
            .padding(Spacing.s3)
            .background(Color.baseSecondary.opacity(0.5), in: RoundedRectangle(cornerRadius: 8))
        }
        .accessibilityLabel("Open file \(file.name)")
    }
}

extension NexusFileDetails {
    var isVideo: Bool { contentType.hasPrefix("video/") }
    var isAudio: Bool { contentType.hasPrefix("audio/") }
}
