import SwiftUI
import UIKit

/// The draft's attachments under the text (web `PostInputAttachments`): a square tile each. A photo shows the whole
/// picture on black (the web's `bg-black object-contain`), decoded small from its file in the scratch directory by
/// `ImageLoader`; a video a play glyph on black (no poster, like the feed's video before Play); audio and any other file
/// its icon and name. Each has a trash button, and a plain spinner shows while the picked item still loads. Nothing can
/// be removed while publishing.
struct ComposerAttachmentsRow: View {
    let model: ComposerModel

    /// The side of a thumbnail, in points.
    static let side: CGFloat = 96

    /// What VoiceOver says for a tile. Loading: what is loading, by position. Loaded: an image by position, anything else
    /// by position and name (a file is told apart by its name, as the web's card shows it).
    nonisolated static func label(kind: AttachmentKind?, name: String?, index: Int, count: Int, isLoading: Bool) -> String {
        let position = "\(index + 1) of \(count)"
        if isLoading {
            switch kind {
            case .image?: return "Loading image \(position)"
            case .video?: return "Loading video \(position)"
            case .audio?, .file?, nil: return "Loading file \(position)"
            }
        }
        let word: String
        switch kind {
        case .video?: word = "Video"
        case .audio?: word = "Audio"
        case .file?: word = "File"
        case .image?, nil: return "Image \(position)"
        }
        return name.map { "\(word) \(position), \($0)" } ?? "\(word) \(position)"
    }

    var body: some View {
        let attachments = model.attachments
        ScrollView(.horizontal) {
            HStack(spacing: Spacing.s2) {
                ForEach(Array(attachments.enumerated()), id: \.element.id) { index, attachment in
                    ComposerAttachmentTile(attachment: attachment, index: index, count: attachments.count, isEditable: model.isEditable) {
                        model.removeAttachment(attachment.id)
                    }
                }
            }
        }
        .scrollIndicators(.hidden)
    }
}

private struct ComposerAttachmentTile: View {
    let attachment: ComposerModel.Attachment
    let index: Int
    let count: Int
    let isEditable: Bool
    let remove: () -> Void

    @Environment(\.displayScale) private var displayScale
    @Environment(\.imageLoader) private var loader
    @State private var thumbnail: UIImage?

    /// A video and a photo with its picture are black; everything else the secondary fill.
    private var fill: Color {
        switch attachment.kind {
        case .video?: Color.black
        case .audio?, .file?: Color.baseSecondary
        case .image?, nil: thumbnail == nil ? Color.baseSecondary : Color.black
        }
    }

    @ViewBuilder
    private var content: some View {
        if !attachment.isLoading, let kind = attachment.kind, kind != .image {
            switch kind {
            case .video:
                Image(.iconPlay).resizable().frame(width: 24, height: 24).foregroundStyle(Color.white)
            case .audio, .file, .image:
                VStack(spacing: Spacing.s1) {
                    Image(kind == .audio ? .iconMusic : .iconFileText)
                        .resizable()
                        .frame(width: 20, height: 20)
                        .foregroundStyle(Color.baseForeground)
                    Text(attachment.name ?? "")
                        .font(PubkyFont.label)
                        .foregroundStyle(Color.baseSecondaryForeground)
                        .lineLimit(2)
                        .multilineTextAlignment(.center)
                }
                .padding(Spacing.s2)
            }
        } else if let thumbnail {
            Image(uiImage: thumbnail).resizable().scaledToFit()
        } else if attachment.isLoading {
            ProgressView().tint(Color.baseMutedForeground)
        }
    }

    var body: some View {
        fill
            .frame(width: ComposerAttachmentsRow.side, height: ComposerAttachmentsRow.side)
            .overlay { content }
            .clipShape(RoundedRectangle(cornerRadius: 8))
            // `clipShape` clips drawing only: the tile's taps stay inside it, so nothing it draws can take the previous
            // tile's remove button.
            .contentShape(RoundedRectangle(cornerRadius: 8))
            .accessibilityElement(children: .ignore)
            .accessibilityLabel(ComposerAttachmentsRow.label(kind: attachment.kind, name: attachment.name, index: index, count: count, isLoading: attachment.isLoading))
            .accessibilityIdentifier(AccessibilityID.composerAttachment(index))
            .overlay(alignment: .topTrailing) {
                Button(action: remove) {
                    Image(.iconTrash2)
                        .resizable()
                        .frame(width: 16, height: 16)
                        .foregroundStyle(Color.white)
                        .frame(width: 32, height: 32)
                        .background(Color.black.opacity(0.7), in: Circle())
                        .frame(width: 44, height: 44)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .disabled(!isEditable)
                .accessibilityLabel("Remove attachment")
                .accessibilityIdentifier(AccessibilityID.composerRemoveAttachment(index))
            }
            // Again when the picked original is swapped for its sanitized file; the old picture stays until then. Only a
            // photo has a picture to decode.
            .task(id: attachment.fileURL) {
                guard attachment.kind == .image, let url = attachment.fileURL else { return }
                let request = ImageRequest(url: url, points: ComposerAttachmentsRow.side, scale: displayScale)
                // A cancelled load (the file was swapped meanwhile) records nothing.
                if case .success(let image)? = await loader.outcome(for: request) { thumbnail = image }
            }
    }
}
