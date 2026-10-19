import Foundation
import Testing
import UniformTypeIdentifiers
@testable import PubkyApp

private typealias Outcome = Result<MediaAttachment, ComposerModel.AttachmentRejection>

/// A directory per test, removed by `cleanUp()`: the picks sit in `input`, a remux writes to `remux`.
private final class Workspace {
    let directory = FileManager.default.temporaryDirectory.appending(path: "AttachmentIntakeTests-\(UUID().uuidString)", directoryHint: .isDirectory)

    var input: URL { directory.appending(path: "in", directoryHint: .isDirectory) }
    var remux: URL { directory.appending(path: "remux", directoryHint: .isDirectory) }
    var scratch: MediaScratch { MediaScratch(directory: directory.appending(path: "scratch", directoryHint: .isDirectory)) }

    func cleanUp() {
        try? FileManager.default.removeItem(at: directory)
    }

    func intake(acceptsFiles: Bool = true) -> AttachmentIntake {
        AttachmentIntake(remuxer: VideoRemuxer(outputDirectory: remux), acceptsFiles: acceptsFiles)
    }

    /// `data` in a new file of `input` with the extension of `name`.
    func file(_ data: Data, named name: String) throws -> URL {
        try FileManager.default.createDirectory(at: input, withIntermediateDirectories: true)
        let url = input.appending(path: "\(UUID().uuidString.lowercased()).\((name as NSString).pathExtension)", directoryHint: .notDirectory)
        try data.write(to: url)
        return url
    }

    func jpeg() throws -> Data {
        try #require(TestImages.encode([TestImages.marked(width: 32, height: 24)], type: .jpeg))
    }

    /// A sparse file (the zeros are not written) of `bytes`, in `input`.
    func sparse(_ pathExtension: String, bytes: Int) throws -> URL {
        try MediaFixtures.sparse(in: input, pathExtension: pathExtension, bytes: bytes)
    }

    func accept(_ url: URL, named name: String, from origin: PickedFile.Origin, expected: AttachmentKind?, acceptsFiles: Bool = true) async -> Outcome {
        await intake(acceptsFiles: acceptsFiles).accept(PickedFile(url: url, name: name, origin: origin), expected: expected)
    }

    var remuxed: [String] {
        (try? FileManager.default.contentsOfDirectory(atPath: remux.path(percentEncoded: false))) ?? []
    }

    static func exists(_ url: URL) -> Bool {
        FileManager.default.fileExists(atPath: url.path(percentEncoded: false))
    }

    static func size(of url: URL) throws -> Int {
        let size = try url.resourceValues(forKeys: [.fileSizeKey]).fileSize
        return try #require(size)
    }
}

/// What a pick becomes in the draft: the web's add-time checks, in the web's order, over the file as it arrived.
@Suite(.timeLimit(.minutes(1)))
struct AttachmentIntakeTests {
    // MARK: Files

    @Test func aPDFFromFilesIsTakenAsItIsUnderItsName() async throws {
        let workspace = Workspace()
        defer { workspace.cleanUp() }
        let pdf = try MediaFixtures.pdf(in: workspace.input)
        let size = try Workspace.size(of: pdf)

        let outcome = await workspace.accept(pdf, named: "Report.pdf", from: .files, expected: nil)

        #expect(outcome == .success(.prepared(PreparedImage(fileURL: pdf, fileName: "Report.pdf", contentType: "application/pdf", byteCount: size))))
        #expect(Workspace.exists(pdf), "the draft holds the copy")
    }

    @Test func anImageFromFilesTakesThePhotoRules() async throws {
        let workspace = Workspace()
        defer { workspace.cleanUp() }
        let jpeg = try workspace.file(try workspace.jpeg(), named: "photo.jpg")
        #expect(await workspace.accept(jpeg, named: "photo.jpg", from: .files, expected: nil) == .success(.original(jpeg)))

        let tiff = try workspace.file(try #require(TestImages.encode([TestImages.marked(width: 8, height: 8)], type: .tiff)), named: "scan.tiff")
        #expect(await workspace.accept(tiff, named: "scan.tiff", from: .files, expected: nil) == .failure(.unsupportedType))
        #expect(!Workspace.exists(tiff), "a refused copy is deleted")
    }

    @Test func aQuickTimeMovieFromFilesIsRefused() async throws {
        let workspace = Workspace()
        defer { workspace.cleanUp() }
        let movie = try await MediaFixtures.quickTimeMovie(in: workspace.input)

        #expect(await workspace.accept(movie, named: "Clip.mov", from: .files, expected: nil) == .failure(.unsupportedType))
        #expect(!Workspace.exists(movie))
        #expect(workspace.remuxed.isEmpty, "as on the web, a QuickTime movie from Files is not converted")
    }

    @Test func aFileOverTheLimitIsRefusedAfterItsType() async throws {
        let workspace = Workspace()
        defer { workspace.cleanUp() }
        let limit = AttachmentTypes.maxFileBytes

        let tooBig = try workspace.sparse("pdf", bytes: limit + 1)
        #expect(await workspace.accept(tooBig, named: "Big.pdf", from: .files, expected: nil) == .failure(.fileTooLarge))
        #expect(!Workspace.exists(tooBig))

        let markdown = try workspace.sparse("md", bytes: limit + 1)
        #expect(await workspace.accept(markdown, named: "notes.md", from: .files, expected: nil) == .failure(.unsupportedType), "the type first, as on the web")

        let exactly = try workspace.sparse("pdf", bytes: limit)
        #expect(await workspace.accept(exactly, named: "Exact.pdf", from: .files, expected: nil) == .success(.prepared(PreparedImage(fileURL: exactly, fileName: "Exact.pdf", contentType: "application/pdf", byteCount: limit))))
    }

    @Test func anImageUnderAnotherNameIsSanitizedLikeAPhoto() async throws {
        let workspace = Workspace()
        defer { workspace.cleanUp() }
        let asPDF = try workspace.file(try workspace.jpeg(), named: "x.pdf")
        #expect(await workspace.accept(asPDF, named: "Report.pdf", from: .files, expected: nil) == .success(.original(asPDF)), "ImagePreparer strips it and gives it a random name")

        let asMarkdown = try workspace.file(try workspace.jpeg(), named: "x.md")
        #expect(await workspace.accept(asMarkdown, named: "Report.md", from: .files, expected: nil) == .failure(.unsupportedType), "the name first, as on the web")

        let notAnImage = try workspace.file(Data("just text".utf8), named: "x.jpg")
        #expect(await workspace.accept(notAnImage, named: "notes.jpg", from: .files, expected: nil) == .failure(.unsupportedType), "named like an image, but not one")
        #expect(!Workspace.exists(notAnImage), "the copy is deleted")
    }

    @Test func anMP4FromFilesIsNotTakenForAnImage() async throws {
        let workspace = Workspace()
        defer { workspace.cleanUp() }
        let movie = try await MediaFixtures.quickTimeMovie(in: workspace.input)
        let mp4 = try await VideoRemuxer(outputDirectory: workspace.remux).mp4(from: movie)
        let size = try Workspace.size(of: mp4)

        let outcome = await workspace.accept(mp4, named: "Clip.mp4", from: .files, expected: nil)

        #expect(outcome == .success(.prepared(PreparedImage(fileURL: mp4, fileName: "Clip.mp4", contentType: "video/mp4", byteCount: size))))
    }

    @Test func anSVGUnderAnotherNameIsRefused() async throws {
        let workspace = Workspace()
        defer { workspace.cleanUp() }
        let svg = try workspace.file(Data(#"<svg xmlns="http://www.w3.org/2000/svg" width="1" height="1"/>"#.utf8), named: "drawing.xml")
        #expect(await workspace.accept(svg, named: "drawing.xml", from: .files, expected: nil) == .failure(.unsupportedType))
        #expect(!Workspace.exists(svg), "the copy is deleted")

        let xml = try workspace.file(Data(#"<?xml version="1.0"?><note/>"#.utf8), named: "data.xml")
        let xmlSize = try Workspace.size(of: xml)
        #expect(await workspace.accept(xml, named: "data.xml", from: .files, expected: nil) == .success(.prepared(PreparedImage(fileURL: xml, fileName: "data.xml", contentType: "text/xml", byteCount: xmlSize))))

        let wav = try MediaFixtures.wav(in: workspace.input)
        let wavSize = try Workspace.size(of: wav)
        #expect(await workspace.accept(wav, named: "Sample audio.wav", from: .files, expected: nil) == .success(.prepared(PreparedImage(fileURL: wav, fileName: "Sample audio.wav", contentType: "audio/wav", byteCount: wavSize))))
    }

    @Test(.enabled(if: TestImages.canEncode(.webP), "ImageIO cannot encode WebP here, so no animated WebP can be made"))
    func anAnimatedWebPUnderAnotherNameIsRefused() async throws {
        let workspace = Workspace()
        defer { workspace.cleanUp() }
        let animated = try #require(TestImages.encode([TestImages.marked(width: 32, height: 32), TestImages.marked(width: 32, height: 32, alpha: true)], type: .webP))
        let url = try workspace.file(animated, named: "Clip.pdf")

        #expect(await workspace.accept(url, named: "Clip.pdf", from: .files, expected: nil) == .failure(.unsupportedType))
        #expect(!Workspace.exists(url), "the copy is deleted")
    }

    // MARK: Photos

    @Test func aPhotoStillGoesByItsBytes() async throws {
        let workspace = Workspace()
        defer { workspace.cleanUp() }
        let jpeg = try workspace.file(try workspace.jpeg(), named: "photo.jpeg")
        #expect(await workspace.accept(jpeg, named: "photo.png", from: .photos, expected: .image) == .success(.original(jpeg)), "the photo path ignores the name")

        let text = try workspace.file(Data("not an image".utf8), named: "photo.jpeg")
        #expect(await workspace.accept(text, named: "photo.jpeg", from: .photos, expected: .image) == .failure(.unsupportedType))
        #expect(!Workspace.exists(text))
    }

    @Test func aVideoFromPhotosIsRemuxedToAnMP4NamedAfterIt() async throws {
        let workspace = Workspace()
        defer { workspace.cleanUp() }
        let movie = try await MediaFixtures.quickTimeMovie(in: workspace.input)

        let outcome = await workspace.accept(movie, named: "Clip.MOV", from: .photos, expected: .video)

        guard case .success(.prepared(let prepared)) = outcome else {
            Issue.record("expected a prepared MP4, got \(outcome)")
            return
        }
        #expect(prepared.fileName == "Clip.mp4")
        #expect(prepared.contentType == "video/mp4")
        #expect(prepared.fileURL.pathExtension == "mp4" && prepared.fileURL.deletingLastPathComponent().lastPathComponent == "remux")
        let size = try Workspace.size(of: prepared.fileURL)
        #expect(prepared.byteCount == size)
        #expect(!Workspace.exists(movie), "the picked movie is deleted")
    }

    @Test func aVideoOverTheLimitIsNotRemuxed() async throws {
        let workspace = Workspace()
        defer { workspace.cleanUp() }
        let movie = try workspace.sparse("mov", bytes: AttachmentTypes.maxFileBytes + 1)

        #expect(await workspace.accept(movie, named: "Long.mov", from: .photos, expected: .video) == .failure(.fileTooLarge))
        #expect(workspace.remuxed.filter { $0.hasSuffix(".mp4") }.isEmpty, "the costly step never ran")
        #expect(!Workspace.exists(movie))
    }

    @Test func aVideoThatCannotBeRemuxedIsAFailedLoad() async throws {
        let workspace = Workspace()
        defer { workspace.cleanUp() }
        let bogus = try workspace.file(Data("not a movie".utf8), named: "Bad.mov")

        #expect(await workspace.accept(bogus, named: "Bad.mov", from: .photos, expected: .video) == .failure(.fileLoadFailed))
        #expect(!Workspace.exists(bogus))
        #expect(workspace.remuxed.isEmpty, "nothing is left from the attempt")
    }

    // MARK: Failed loads and the flag

    @Test func aFailedLoadIsTheImageOrTheFileReason() async throws {
        let workspace = Workspace()
        defer { workspace.cleanUp() }
        let intake = workspace.intake()
        #expect(await intake.accept(nil, expected: .image) == .failure(.loadFailed))
        #expect(await intake.accept(nil, expected: .video) == .failure(.fileLoadFailed))
        #expect(await intake.accept(nil, expected: nil) == .failure(.fileLoadFailed))

        let missing = workspace.input.appending(path: "gone.jpg", directoryHint: .notDirectory)
        #expect(await workspace.accept(missing, named: "gone.jpg", from: .photos, expected: .image) == .failure(.loadFailed), "no size is a failed load")
    }

    @Test func withFilesOffAVideoAndAPDFAreUnsupported() async throws {
        let workspace = Workspace()
        defer { workspace.cleanUp() }
        let movie = try await MediaFixtures.quickTimeMovie(in: workspace.input)
        #expect(await workspace.accept(movie, named: "Clip.mov", from: .photos, expected: .video, acceptsFiles: false) == .failure(.unsupportedType))
        #expect(!Workspace.exists(movie))

        let pdf = try MediaFixtures.pdf(in: workspace.input)
        #expect(await workspace.accept(pdf, named: "Report.pdf", from: .files, expected: nil, acceptsFiles: false) == .failure(.unsupportedType))
        #expect(!Workspace.exists(pdf))
    }
}

/// A file chosen in Files, as the web knows it when it is picked.
@Suite(.timeLimit(.minutes(1)))
struct AttachmentPickTests {
    @Test func whatTheWebRefusesAtOnceIsRefusedAtPickTime() throws {
        let workspace = Workspace()
        defer { workspace.cleanUp() }
        let limit = AttachmentTypes.maxFileBytes
        let notes = try workspace.file(Data("# notes".utf8), named: "notes.md")
        let tooBigFile = try workspace.sparse("pdf", bytes: limit + 1)
        let tooBigImage = try workspace.sparse("jpg", bytes: ImagePreparer.maxRawBytes + 1)
        let exactlyImage = try workspace.sparse("jpg", bytes: ImagePreparer.maxRawBytes)
        let tooBigNotes = try workspace.sparse("md", bytes: limit + 1)
        let exactly = try workspace.sparse("pdf", bytes: limit)

        func pick(_ url: URL) -> AttachmentPick {
            AttachmentPick.document(url, acceptsFiles: true, scratch: workspace.scratch)
        }
        #expect(pick(notes).refusal == .unsupportedType)
        #expect(pick(tooBigFile).refusal == .fileTooLarge)
        #expect(pick(tooBigImage).refusal == .imageTooLarge)
        #expect(pick(exactly).refusal == nil)
        #expect(pick(exactlyImage).refusal == nil, "exactly 20 MiB passes: the comparison is >")
        #expect(pick(tooBigNotes).refusal == .unsupportedType, "the type first, then the size")
        #expect(!Workspace.exists(workspace.scratch.directory), "nothing was copied")
    }

    @Test func aFileThatCannotBeCopiedIsAFailedLoadAndLeavesNothing() async throws {
        let workspace = Workspace()
        defer { workspace.cleanUp() }
        let missing = workspace.input.appending(path: "Gone.pdf", directoryHint: .notDirectory)

        let pick = AttachmentPick.document(missing, acceptsFiles: true, scratch: workspace.scratch)

        #expect(pick.refusal == nil, "its size is not known, so the intake decides after the copy")
        #expect(await pick.load() == nil)
        let left = (try? FileManager.default.contentsOfDirectory(atPath: workspace.scratch.directory.path(percentEncoded: false))) ?? []
        #expect(left.isEmpty)
    }

    @Test func aFileIsCopiedIntoTheScratchUnderItsExtension() async throws {
        let workspace = Workspace()
        defer { workspace.cleanUp() }
        let original = try MediaFixtures.pdf(in: workspace.input)

        let pick = AttachmentPick.document(original, acceptsFiles: true, scratch: workspace.scratch)
        let picked = try #require(await pick.load())

        #expect(picked.origin == .files)
        #expect(picked.name == original.lastPathComponent)
        #expect(picked.url != original && picked.url.pathExtension == "pdf" && workspace.scratch.contains(picked.url))
        #expect(try Data(contentsOf: picked.url) == Data(contentsOf: original))
        #expect(Workspace.exists(original), "the user's file is untouched")
    }
}
