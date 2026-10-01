import SwiftUI
import UIKit

/// The draft's photos under the text (web `PostInputAttachments`): a square tile each, showing the whole picture on
/// black (the web's `bg-black object-contain`), decoded small from its file, with a trash button; a plain spinner while
/// the picked item still loads. Nothing can be removed while publishing.
struct ComposerAttachmentsRow: View {
    let model: ComposerModel

    /// The side of a thumbnail, in points.
    static let side: CGFloat = 96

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
    @State private var thumbnail: UIImage?

    var body: some View {
        (thumbnail == nil ? Color.baseSecondary : Color.black)
            .frame(width: ComposerAttachmentsRow.side, height: ComposerAttachmentsRow.side)
            .overlay {
                if let thumbnail {
                    Image(uiImage: thumbnail).resizable().scaledToFit()
                } else if attachment.isLoading {
                    ProgressView().tint(Color.baseMutedForeground)
                }
            }
            .clipShape(RoundedRectangle(cornerRadius: 8))
            // `clipShape` clips drawing only: the tile's taps stay inside it, so nothing it draws can take the previous
            // tile's remove button.
            .contentShape(RoundedRectangle(cornerRadius: 8))
            .accessibilityElement(children: .ignore)
            .accessibilityLabel(attachment.isLoading ? "Loading image \(index + 1) of \(count)" : "Image \(index + 1) of \(count)")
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
            // Again when the picked original is swapped for its sanitized file; the old picture stays until then.
            .task(id: attachment.fileURL) {
                guard let url = attachment.fileURL else { return }
                let pixels = Int((ComposerAttachmentsRow.side * max(displayScale, 1)).rounded(.up))
                if let image = await Self.thumbnail(of: url, maxPixelSize: pixels) { thumbnail = image }
            }
    }

    /// Off the main actor: the file is mapped, not read, and decoded no bigger than the tile.
    nonisolated private static func thumbnail(of url: URL, maxPixelSize: Int) async -> UIImage? {
        guard let data = try? Data(contentsOf: url, options: .mappedIfSafe) else { return nil }
        return ImageLoader.decode(data, maxPixelSize: maxPixelSize)
    }
}
