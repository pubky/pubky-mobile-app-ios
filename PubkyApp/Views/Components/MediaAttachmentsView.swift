import AVKit
import SwiftUI

/// Attachments split by media type like the web app's `PostAttachments`: images and videos in a
/// grid (images via the CDN `feed` variant, videos via `main`), audio as a player row, anything
/// else as a file row that opens the `main` URL. An image the viewer just published shows from its
/// local file (`LocalPostsModel`) while the CDN may not have it yet.
struct MediaAttachmentsView: View {
    let files: [NexusFileDetails]
    let endpoints: NexusEndpoints

    var body: some View {
        let visual = files.filter { $0.isImage || $0.isVideo }
        let audios = files.filter(\.isAudio)
        let others = files.filter { !$0.isImage && !$0.isVideo && !$0.isAudio }

        VStack(alignment: .leading, spacing: Spacing.s2) {
            if !visual.isEmpty {
                VisualGrid(files: Array(visual.prefix(4)), endpoints: endpoints)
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
                    .clipShape(RoundedRectangle(cornerRadius: 8))
            }
        }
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
