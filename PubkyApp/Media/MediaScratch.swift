import Foundation

/// `tmp/PubkyMedia/`: the composer's photos (as picked, then sanitized) while a draft holds them, and after a publish
/// while the new post shows from them (lean upload plan §2, §3). Emptied at launch and on sign-out; the system may also
/// clear `tmp` while the app is not running.
struct MediaScratch: Sendable {
    let directory: URL

    /// The app's.
    static let app = MediaScratch(directory: FileManager.default.temporaryDirectory.appending(path: "PubkyMedia", directoryHint: .isDirectory))

    /// A new file in the directory, `<uuid>.<ext>`; the directory is created when missing.
    func newFileURL(pathExtension: String) throws -> URL {
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        let name = UUID().uuidString.lowercased()
        return directory.appending(path: pathExtension.isEmpty ? name : "\(name).\(pathExtension)", directoryHint: .notDirectory)
    }

    /// Whether `url` names something inside the directory (after `.` and `..` are resolved), not the directory itself.
    func contains(_ url: URL) -> Bool {
        guard url.isFileURL else { return false }
        let root = directory.standardizedFileURL.path(percentEncoded: false)
        let prefix = root.hasSuffix("/") ? root : root + "/"
        let path = url.standardizedFileURL.path(percentEncoded: false)
        return path.hasPrefix(prefix) && path.count > prefix.count
    }

    /// Deletes the directory and everything in it.
    func purge() {
        try? FileManager.default.removeItem(at: directory)
    }
}
