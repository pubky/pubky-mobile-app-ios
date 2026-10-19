#if DEBUG
import Foundation

/// Media files made at runtime for the unit tests and the sample-file launch argument. Debug builds only; release
/// builds contain none of it.
enum MediaFixtures {
    /// A file of `bytes` zero bytes named `<uuid>.<pathExtension>` in `directory` (created when missing). It is only
    /// truncated to that size, so no blocks are written: a 100 MiB file costs nothing on disk.
    static func sparse(in directory: URL, pathExtension: String, bytes: Int) throws -> URL {
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        let url = directory.appending(path: "\(UUID().uuidString.lowercased()).\(pathExtension)", directoryHint: .notDirectory)
        guard FileManager.default.createFile(atPath: url.path(percentEncoded: false), contents: nil) else {
            throw CocoaError(.fileWriteUnknown)
        }
        let handle = try FileHandle(forWritingTo: url)
        defer { try? handle.close() }
        try handle.truncate(atOffset: UInt64(bytes))
        return url
    }
}
#endif
