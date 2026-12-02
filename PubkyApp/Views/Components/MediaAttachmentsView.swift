import AVKit
import SwiftUI

/// Attachments split by media type like the web app's `PostAttachments`: images and videos in a
/// grid (images via the CDN `feed` variant, videos via `main`), audio as a player row, anything
/// else as a file row that opens the `main` URL. An image, video or audio file the viewer just published shows or plays
/// from its local file (`LocalPostsModel`) while the CDN may not have it yet.
///
/// A card shows at most `maxVisibleMedia` images and videos, the last one badged with how many more there are; the
/// post's detail shows them all (web `PostAttachmentsImagesAndVideos`: `MAX_VISIBLE_MEDIA` and its "+N" overlay in
/// the list layout, every item elsewhere). Tapping a picture opens them all full screen (`MediaViewer`).
struct MediaAttachmentsView: View {
    let files: [NexusFileDetails]
    let endpoints: NexusEndpoints
    /// The post's detail: every image and video.
    var showsAll = false

    @Environment(LocalPostsModel.self) private var localPosts: LocalPostsModel?
    /// The image or video the full-screen viewer opened on.
    @State private var viewing: MediaViewerStart?

    /// Web `MAX_VISIBLE_MEDIA`.
    nonisolated static let maxVisibleMedia = 4
    /// The size a single picture and a tile are decoded at (see `CachedAsyncImage`); the viewer shows the one in memory
    /// while the full picture loads.
    nonisolated static let singlePoints = VisualGrid.singleMaxHeight
    nonisolated static let tilePoints = VisualGrid.tileHeight * 1.6

    /// The images and videos a view draws, and how many it leaves out (the "+N" on the last tile).
    nonisolated static func visibleMedia(_ visual: [NexusFileDetails], showsAll: Bool) -> (shown: [NexusFileDetails], hidden: Int) {
        let shown = showsAll ? visual : Array(visual.prefix(maxVisibleMedia))
        return (shown, visual.count - shown.count)
    }

    /// The rows of several images and videos: pairs, and an odd last one on a row of its own across both columns.
    nonisolated static func gridRows(_ files: [NexusFileDetails]) -> [[NexusFileDetails]] {
        stride(from: 0, to: files.count, by: 2).map { Array(files[$0..<min($0 + 2, files.count)]) }
    }

    /// Where a video or audio file plays from: the local file the viewer just uploaded while the post keeps it (a card
    /// would otherwise wait for Nexus to index the file), else the CDN's `main`.
    nonisolated static func playbackURL(_ file: NexusFileDetails, local: URL?, endpoints: NexusEndpoints) -> URL {
        local ?? endpoints.fileURL(relativePath: file.urls.main)
    }

    private var visual: [NexusFileDetails] { files.filter { $0.isImage || $0.isVideo } }

    var body: some View {
        let visual = visual
        let audios = files.filter(\.isAudio)
        let others = files.filter { !$0.isImage && !$0.isVideo && !$0.isAudio }
        let (shown, hiddenCount) = Self.visibleMedia(visual, showsAll: showsAll)

        VStack(alignment: .leading, spacing: Spacing.s2) {
            if !visual.isEmpty {
                VisualGrid(files: shown, hiddenCount: hiddenCount, endpoints: endpoints) { file in
                    visual.firstIndex { $0.uri == file.uri }.map { viewing = MediaViewerStart(id: $0) }
                }
            }
            ForEach(audios, id: \.uri) { file in
                // Rebuilt when the local file goes (`LocalPostsModel` deletes it after its lifetime): the CDN's takes over.
                let url = Self.playbackURL(file, local: localPosts?.localFileURL(for: file.uri), endpoints: endpoints)
                AudioAttachmentRow(url: url, name: file.name)
                    .id(url)
            }
            ForEach(others, id: \.uri) { file in
                FileAttachmentRow(file: file, url: endpoints.fileURL(relativePath: file.urls.main))
            }
        }
        // Every image and video of the post, also those a card leaves out (web: the carousel holds them all).
        .fullScreenCover(item: $viewing) { start in
            MediaViewer(files: visual, start: start.id, endpoints: endpoints)
        }
    }
}

/// The web's default media layout (`PostAttachmentsImagesAndVideos`): a single picture whole, at its own shape and at
/// most `singleMaxHeight` tall (`max-h-96 object-contain`); several in two columns of `tileHeight` tiles that crop to
/// fill (`h-52 object-cover`), an odd last one across both (`last:odd:col-span-2`). Tapping a picture, or the "+N",
/// opens the viewer; a video plays where it is.
private struct VisualGrid: View {
    let files: [NexusFileDetails]
    /// Images and videos left out: a "+N" on the last tile.
    let hiddenCount: Int
    let endpoints: NexusEndpoints
    let open: (NexusFileDetails) -> Void

    /// Web `h-52`.
    nonisolated static let tileHeight: CGFloat = 208
    /// Web `max-h-96`.
    nonisolated static let singleMaxHeight: CGFloat = 384
    /// Web `gap-3`.
    static let gap = Spacing.s3

    @Environment(LocalPostsModel.self) private var localPosts: LocalPostsModel?

    var body: some View {
        if files.count == 1, let file = files.first, file.isImage {
            Button { open(file) } label: {
                RemoteImage(url: endpoints.fileURL(relativePath: file.urls.feedOrMain), points: MediaAttachmentsView.singlePoints, fileURI: file.uri, fits: true)
                    .clipShape(RoundedRectangle(cornerRadius: 8))
            }
            .buttonStyle(.plain)
            .frame(maxWidth: .infinity, maxHeight: Self.singleMaxHeight, alignment: .leading)
            .accessibilityLabel(file.name)
            .accessibilityHint("Opens the picture")
        } else if files.count == 1, let file = files.first {
            tile(file)
                .aspectRatio(16 / 10, contentMode: .fit)
        } else {
            VStack(spacing: Self.gap) {
                ForEach(MediaAttachmentsView.gridRows(files), id: \.first?.uri) { row in
                    HStack(spacing: Self.gap) {
                        ForEach(row, id: \.uri) { file in
                            tile(file)
                                .frame(maxWidth: .infinity)
                                .frame(height: Self.tileHeight)
                        }
                    }
                }
            }
        }
    }

    private func tile(_ file: NexusFileDetails) -> some View {
        Color.baseSecondary
            .overlay {
                if file.isVideo {
                    let url = MediaAttachmentsView.playbackURL(file, local: localPosts?.localFileURL(for: file.uri), endpoints: endpoints)
                    VideoAttachment(url: url, name: file.name)
                        .id(url)
                } else {
                    Button { open(file) } label: {
                        Color.clear.overlay {
                            RemoteImage(url: endpoints.fileURL(relativePath: file.urls.feedOrMain), points: MediaAttachmentsView.tilePoints, fileURI: file.uri)
                        }
                        .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel(file.name)
                    .accessibilityHint("Opens the picture")
                }
            }
            .overlay(alignment: .bottomTrailing) {
                if hiddenCount > 0, file.uri == files.last?.uri {
                    // On a picture the tile opens the viewer anyway; on a video the badge is the way in (web: its button).
                    MoreMediaBadge(count: hiddenCount, open: file.isVideo ? { open(file) } : nil)
                }
            }
            .clipShape(RoundedRectangle(cornerRadius: 8))
    }
}

/// "+N" in a dark circle at the bottom right of the last tile (web `REMAINING_OVERLAY_CLASS`).
private struct MoreMediaBadge: View {
    let count: Int
    /// Set on a video's tile, where the badge opens the viewer; on a picture's, taps go to the tile.
    var open: (() -> Void)?

    var body: some View {
        if let open {
            Button(action: open) { badge }
                .buttonStyle(.plain)
                .padding(Spacing.s3)
                .accessibilityLabel("\(count) more")
                .accessibilityHint("Opens every picture and video")
        } else {
            badge
                .padding(Spacing.s3)
                .allowsHitTesting(false)
                .accessibilityLabel("\(count) more")
        }
    }

    private var badge: some View {
        Text("+\(count)")
            .font(.custom(PubkyFont.Family.bold, size: 16, relativeTo: .body))
            .foregroundStyle(Color.white)
            .frame(minWidth: 40, minHeight: 40)
            .background(Color.black.opacity(0.8), in: Circle())
            .overlay(Circle().strokeBorder(Color.baseSecondaryForeground.opacity(0.4), lineWidth: 1))
    }
}

struct RemoteImage: View {
    let url: URL
    /// The longest side the picture is drawn at, in points (see `CachedAsyncImage`).
    var points: CGFloat = 320
    /// The `pubky://…/files/{id}` the picture belongs to: a post the viewer just published shows it from the local
    /// file it was uploaded from, while the CDN may not have it yet.
    var fileURI: String?
    /// Whole at its own shape instead of cropped to fill; until it loads, a 16:10 box holds its place.
    var fits = false

    @Environment(LocalPostsModel.self) private var localPosts: LocalPostsModel?

    var body: some View {
        CachedAsyncImage(url: fileURI.flatMap { localPosts?.localFileURL(for: $0) } ?? url, points: points) { phase in
            switch phase {
            case .success(let image):
                image.resizable().aspectRatio(contentMode: fits ? .fit : .fill)
                    .accessibilityIdentifier(AccessibilityID.loadedImage)
            case .empty:
                placeholder { ProgressView().tint(Color.baseMutedForeground) }
            case .failure:
                placeholder { Image(.iconPicture).resizable().frame(width: 24, height: 24).foregroundStyle(Color.baseMutedForeground) }
            @unknown default:
                EmptyView()
            }
        }
    }

    @ViewBuilder
    private func placeholder(@ViewBuilder _ content: () -> some View) -> some View {
        if fits {
            Color.baseSecondary.aspectRatio(16 / 10, contentMode: .fit).overlay(content())
        } else {
            content()
        }
    }
}

/// A poster and a Play button; the player is made, and plays, only when the user asks. It is let go again when
/// the card leaves the screen.
struct VideoAttachment: View {
    let url: URL
    let name: String
    @State private var playback: MediaPlayback<AVPlayerEngine>

    init(url: URL, name: String) {
        self.url = url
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
                #if DEBUG
                // Tells the UI journey whether the card plays the file just uploaded or the CDN's.
                .accessibilityIdentifier(url.isFileURL ? AccessibilityID.postVideoLocal : AccessibilityID.postVideo)
                #endif
            }
        }
        .onDisappear { playback.release() }
    }
}

/// Play and pause; at the end of the item the button goes back to Play and the next tap plays it again from
/// the start. The audio session is `.playback` while it plays (see `PlaybackCoordinator`), and a second audio
/// row starting stops this one.
private struct AudioAttachmentRow: View {
    let url: URL
    let name: String
    @State private var playback: MediaPlayback<AVPlayerEngine>

    init(url: URL, name: String) {
        self.url = url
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
            #if DEBUG
            .accessibilityIdentifier(url.isFileURL ? AccessibilityID.postAudioLocal : "post.audio")
            #endif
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
                    if let sizeLabel = file.sizeLabel {
                        Text(sizeLabel).font(PubkyFont.label).foregroundStyle(Color.baseMutedForeground)
                    }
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
