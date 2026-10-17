import Foundation
import Testing
@testable import PubkyApp

/// The scratch directory of picks, sanitized copies and avatar crops (architecture.md, Binary uploads).
struct MediaScratchTests {
    private let scratch = MediaScratch(directory: FileManager.default.temporaryDirectory.appending(path: "MediaScratchTests-\(UUID().uuidString)", directoryHint: .isDirectory))

    @Test func newFilesAreInsideWithARandomName() throws {
        let first = try scratch.newFileURL(pathExtension: "jpeg")
        let second = try scratch.newFileURL(pathExtension: "jpeg")
        #expect(first != second)
        #expect(first.pathExtension == "jpeg")
        #expect(scratch.contains(first) && scratch.contains(second))
        #expect(FileManager.default.fileExists(atPath: scratch.directory.path(percentEncoded: false)), "the directory is made")
        scratch.purge()
    }

    @Test func onlyWhatIsInsideIsContained() {
        let directory = scratch.directory
        #expect(scratch.contains(directory.appending(path: "a.jpg")))
        #expect(scratch.contains(directory.appending(path: "nested/a.jpg")))
        #expect(!scratch.contains(directory), "not the directory itself")
        #expect(!scratch.contains(directory.appending(path: "../a.jpg")), "`..` is resolved first")
        #expect(!scratch.contains(directory.appending(path: "nested/../../a.jpg")))
        #expect(!scratch.contains(directory.deletingLastPathComponent().appending(path: directory.lastPathComponent + "-other/a.jpg")), "a sibling sharing the prefix")
        #expect(!scratch.contains(URL(string: "https://cdn.pubky.app/files/a.jpg")!))
        #expect(!scratch.contains(URL(filePath: "/etc/hosts")))
    }

    @Test func purgeDeletesEverything() throws {
        let file = try scratch.newFileURL(pathExtension: "png")
        try Data([1, 2, 3]).write(to: file)
        scratch.purge()
        #expect(!FileManager.default.fileExists(atPath: file.path(percentEncoded: false)))
        #expect(!FileManager.default.fileExists(atPath: scratch.directory.path(percentEncoded: false)))
        scratch.purge()  // nothing there: no error
    }

    /// The only test that touches the app's own scratch: none writes there (each uses a directory of its own).
    @MainActor
    @Test func theLaunchEmptiesTheAppScratch() throws {
        // A photo left from the last run: a draft's pick (which can carry GPS) or a published post's local copy.
        let leftover = try MediaScratch.app.newFileURL(pathExtension: "jpeg")
        try Data([0xFF, 0xD8, 0xFF]).write(to: leftover)
        #expect(FileManager.default.fileExists(atPath: leftover.path(percentEncoded: false)))
        _ = AppDependencies.forCurrentProcess()
        #expect(!FileManager.default.fileExists(atPath: leftover.path(percentEncoded: false)), "the launch wiring deletes it first")
    }

    @Test func theAppScratchIsWhereSanitizedImagesGo() {
        #expect(ImagePreparer.defaultOutputDirectory == MediaScratch.app.directory)
        #expect(MediaScratch.app.directory.lastPathComponent == "PubkyMedia")
    }
}
