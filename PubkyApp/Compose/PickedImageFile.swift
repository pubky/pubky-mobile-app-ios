import CoreTransferable
import Foundation
import UniformTypeIdentifiers

/// A photo from `PhotosPicker`, as a file in the scratch directory (lean upload plan stage 2b). The system's copy is
/// deleted when the import closure returns, so the copy is made inside it. The composer owns the file from then on.
struct PickedImageFile: Transferable, Sendable {
    let url: URL

    static var transferRepresentation: some TransferRepresentation {
        FileRepresentation(importedContentType: .image) { received in
            let copy = try MediaScratch.app.newFileURL(pathExtension: received.file.pathExtension)
            try FileManager.default.copyItem(at: received.file, to: copy)
            return PickedImageFile(url: copy)
        }
    }
}
