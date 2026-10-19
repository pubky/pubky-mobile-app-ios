#if DEBUG
import AVFoundation
import CoreGraphics
import CoreMedia
import CoreVideo
import Foundation

/// Media files made at runtime for the unit tests and the sample-file launch argument: no binary fixtures. Debug builds
/// only; release builds contain none of it.
enum MediaFixtures {
    enum Failure: Error {
        case notWritten
    }

    /// The location and the device a phone would put in its movies: what `VideoRemuxer` must not pass on.
    static var movieMetadata: [(identifier: AVMetadataIdentifier, value: String)] {
        [
            (.quickTimeMetadataLocationISO6709, "+48.8577+002.2950+000.000/"),
            (.quickTimeMetadataModel, "iPhone"),
        ]
    }

    /// A QuickTime movie, `<uuid>.mov`: ten frames of 64×64 H.264 at 10 frames per second, with `movieMetadata`.
    static func quickTimeMovie(in directory: URL) async throws -> URL {
        let url = try newURL(in: directory, pathExtension: "mov")
        let writer = try AVAssetWriter(outputURL: url, fileType: .mov)
        writer.metadata = movieMetadata.map { entry in
            let item = AVMutableMetadataItem()
            item.identifier = entry.identifier
            item.dataType = kCMMetadataBaseDataType_UTF8 as String
            item.value = entry.value as NSString
            return item
        }
        let input = AVAssetWriterInput(mediaType: .video, outputSettings: [
            AVVideoCodecKey: AVVideoCodecType.h264,
            AVVideoWidthKey: 64,
            AVVideoHeightKey: 64,
        ])
        input.expectsMediaDataInRealTime = false
        let adaptor = AVAssetWriterInputPixelBufferAdaptor(assetWriterInput: input, sourcePixelBufferAttributes: [
            kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_32BGRA,
            kCVPixelBufferWidthKey as String: 64,
            kCVPixelBufferHeightKey as String: 64,
        ])
        guard writer.canAdd(input) else { throw Failure.notWritten }
        writer.add(input)
        guard writer.startWriting() else { throw writer.error ?? Failure.notWritten }
        writer.startSession(atSourceTime: .zero)
        for frame in 0..<10 {
            while !input.isReadyForMoreMediaData {
                guard writer.status == .writing else { throw writer.error ?? Failure.notWritten }
                await Task.yield()
            }
            var buffer: CVPixelBuffer?
            guard let pool = adaptor.pixelBufferPool,
                  CVPixelBufferPoolCreatePixelBuffer(nil, pool, &buffer) == kCVReturnSuccess,
                  let pixels = buffer
            else { throw Failure.notWritten }
            CVPixelBufferLockBaseAddress(pixels, [])
            if let base = CVPixelBufferGetBaseAddress(pixels) {
                memset(base, Int32(frame * 25), CVPixelBufferGetBytesPerRow(pixels) * CVPixelBufferGetHeight(pixels))
            }
            CVPixelBufferUnlockBaseAddress(pixels, [])
            guard adaptor.append(pixels, withPresentationTime: CMTime(value: Int64(frame), timescale: 10)) else {
                throw writer.error ?? Failure.notWritten
            }
        }
        input.markAsFinished()
        await writer.finishWriting()
        guard writer.status == .completed else { throw writer.error ?? Failure.notWritten }
        return url
    }

    /// A WAV, `<uuid>.wav`: 800 frames of silence, 16-bit mono at 8 kHz.
    static func wav(in directory: URL) throws -> URL {
        let url = try newURL(in: directory, pathExtension: "wav")
        let frames: AVAudioFrameCount = 800
        let settings: [String: Any] = [
            AVFormatIDKey: kAudioFormatLinearPCM,
            AVSampleRateKey: 8000,
            AVNumberOfChannelsKey: 1,
            AVLinearPCMBitDepthKey: 16,
            AVLinearPCMIsFloatKey: false,
            AVLinearPCMIsBigEndianKey: false,
        ]
        let file = try AVAudioFile(forWriting: url, settings: settings, commonFormat: .pcmFormatInt16, interleaved: true)
        guard let format = AVAudioFormat(commonFormat: .pcmFormatInt16, sampleRate: 8000, channels: 1, interleaved: true),
              let buffer = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: frames),
              let samples = buffer.int16ChannelData
        else { throw Failure.notWritten }
        buffer.frameLength = frames
        samples[0].update(repeating: 0, count: Int(frames))
        try file.write(from: buffer)
        return url
    }

    /// A one-page PDF, `<uuid>.pdf`, with a filled rectangle.
    static func pdf(in directory: URL) throws -> URL {
        let url = try newURL(in: directory, pathExtension: "pdf")
        var mediaBox = CGRect(x: 0, y: 0, width: 200, height: 200)
        guard let context = CGContext(url as CFURL, mediaBox: &mediaBox, nil) else { throw Failure.notWritten }
        context.beginPDFPage(nil)
        context.setFillColor(red: 0.2, green: 0.5, blue: 1, alpha: 1)
        context.fill(CGRect(x: 40, y: 40, width: 120, height: 120))
        context.endPDFPage()
        context.closePDF()
        return url
    }

    /// A file of `bytes` zero bytes named `<uuid>.<pathExtension>` in `directory` (created when missing). It is only
    /// truncated to that size, so no blocks are written: a 100 MiB file costs nothing on disk.
    static func sparse(in directory: URL, pathExtension: String, bytes: Int) throws -> URL {
        let url = try newURL(in: directory, pathExtension: pathExtension)
        guard FileManager.default.createFile(atPath: url.path(percentEncoded: false), contents: nil) else {
            throw CocoaError(.fileWriteUnknown)
        }
        let handle = try FileHandle(forWritingTo: url)
        defer { try? handle.close() }
        try handle.truncate(atOffset: UInt64(bytes))
        return url
    }

    /// `<uuid>.<pathExtension>` in `directory`, which is created when missing.
    private static func newURL(in directory: URL, pathExtension: String) throws -> URL {
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        return directory.appending(path: "\(UUID().uuidString.lowercased()).\(pathExtension)", directoryHint: .notDirectory)
    }
}
#endif
