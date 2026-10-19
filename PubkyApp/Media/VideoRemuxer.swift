import AVFoundation
import Foundation

enum VideoRemuxError: Error, Equatable, Sendable {
    /// The system cannot export this file as an MP4 without re-encoding it.
    case unsupported
    /// The export failed.
    case failed
    /// The task was cancelled before the export finished.
    case cancelled
}

/// A video from Photos as a post uploads it: the same tracks in an MP4 file, without the metadata
/// `AVMetadataItemFilter.forSharing()` removes (the location, the device). Photos keeps QuickTime movies and specs has
/// no `video/quicktime`; a passthrough export changes the container only, so it is fast and nothing is re-encoded.
/// Without the filter the location survives the export. Never deletes its input.
///
/// It runs on AVFoundation's own threads; its caller is `AttachmentIntake.accept`, a nonisolated async method, so never
/// the main actor.
struct VideoRemuxer: Sendable {
    /// Where the MP4 is written.
    let outputDirectory: URL

    init(outputDirectory: URL = MediaScratch.app.directory) {
        self.outputDirectory = outputDirectory
    }

    /// Writes `<uuid>.mp4` into `outputDirectory`; on failure nothing is left there.
    func mp4(from input: URL) async throws(VideoRemuxError) -> URL {
        try? FileManager.default.createDirectory(at: outputDirectory, withIntermediateDirectories: true)
        let output = outputDirectory.appending(path: "\(UUID().uuidString.lowercased()).mp4", directoryHint: .notDirectory)
        guard let session = AVAssetExportSession(asset: AVURLAsset(url: input), presetName: AVAssetExportPresetPassthrough) else {
            throw .unsupported
        }
        session.shouldOptimizeForNetworkUse = true
        session.metadataItemFilter = .forSharing()
        if #available(iOS 18, *) {
            do {
                try await session.export(to: output, as: .mp4)
            } catch is CancellationError {
                try? FileManager.default.removeItem(at: output)
                throw .cancelled
            } catch {
                try? FileManager.default.removeItem(at: output)
                throw .failed
            }
        } else {
            guard !Task.isCancelled else { throw .cancelled }
            session.outputURL = output
            session.outputFileType = .mp4
            // iOS 17: this cannot be cancelled (the session is not Sendable, so no cancellation handler can reach it);
            // the 100 MiB check before the export bounds it.
            await session.export()
            guard session.status == .completed else {
                try? FileManager.default.removeItem(at: output)
                throw session.status == .cancelled ? .cancelled : .failed
            }
        }
        return output
    }
}
