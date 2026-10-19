import AVFoundation
import CoreMedia
import Foundation
import Testing
@testable import PubkyApp

/// A QuickTime movie as Photos keeps it, drawn at runtime (`MediaFixtures.quickTimeMovie`), becoming the MP4 a post
/// uploads.
@Suite(.timeLimit(.minutes(1)))
struct VideoRemuxerTests {
    private let directory = FileManager.default.temporaryDirectory.appending(path: "remux-\(UUID().uuidString)", directoryHint: .isDirectory)

    private var output: URL { directory.appending(path: "out", directoryHint: .isDirectory) }

    /// The four characters of a codec's code, such as `avc1`.
    private func fourCC(_ code: FourCharCode) -> String {
        String(decoding: [24, 16, 8, 0].map { UInt8(truncatingIfNeeded: code >> $0) }, as: UTF8.self)
    }

    private func videoCodec(of url: URL) async throws -> String {
        let tracks = try await AVURLAsset(url: url).loadTracks(withMediaType: .video)
        let track = try #require(tracks.first)
        let formats = try await track.load(.formatDescriptions)
        let format = try #require(formats.first)
        return fourCC(CMFormatDescriptionGetMediaSubType(format))
    }

    @Test func aQuickTimeMovieBecomesAnMP4OfTheSameVideo() async throws {
        defer { try? FileManager.default.removeItem(at: directory) }
        let movie = try await MediaFixtures.quickTimeMovie(in: directory.appending(path: "in", directoryHint: .isDirectory))

        let mp4 = try await VideoRemuxer(outputDirectory: output).mp4(from: movie)

        #expect(mp4.pathExtension == "mp4")
        let head = try Data(contentsOf: mp4, options: .alwaysMapped).prefix(12)
        #expect(String(decoding: head.dropFirst(4).prefix(4), as: UTF8.self) == "ftyp")
        #expect(["mp42", "isom", "mp41"].contains(String(decoding: head.dropFirst(8).prefix(4), as: UTF8.self)))
        #expect(try await videoCodec(of: movie) == "avc1")
        #expect(try await videoCodec(of: mp4) == "avc1", "the same video, not a re-encode")
        #expect(FileManager.default.fileExists(atPath: movie.path(percentEncoded: false)), "the input is never deleted")
    }

    /// The export copies the movie's location unless it is told not to.
    @Test func theLocationAndTheDeviceAreGone() async throws {
        defer { try? FileManager.default.removeItem(at: directory) }
        let movie = try await MediaFixtures.quickTimeMovie(in: directory.appending(path: "in", directoryHint: .isDirectory))
        let sourceItems = try await AVURLAsset(url: movie).load(.metadata)
        let sourceIdentifiers = sourceItems.compactMap(\.identifier)
        #expect(sourceIdentifiers.contains(.quickTimeMetadataLocationISO6709), "the fixture carries a location")
        #expect(sourceIdentifiers.contains(.quickTimeMetadataModel), "and a device")

        let mp4 = try await VideoRemuxer(outputDirectory: output).mp4(from: movie)

        let items = try await AVURLAsset(url: mp4).load(.metadata)
        #expect(items.isEmpty, "\(items.compactMap(\.identifier))")
    }

    @Test func aFileThatIsNotAMovieFailsAndLeavesNothing() async throws {
        defer { try? FileManager.default.removeItem(at: directory) }
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        let notAMovie = directory.appending(path: "bogus.mov", directoryHint: .notDirectory)
        try Data("not a movie".utf8).write(to: notAMovie)
        let remuxer = VideoRemuxer(outputDirectory: output)

        await #expect(throws: VideoRemuxError.self) { _ = try await remuxer.mp4(from: notAMovie) }

        #expect(try FileManager.default.contentsOfDirectory(atPath: output.path(percentEncoded: false)).isEmpty)
    }
}
