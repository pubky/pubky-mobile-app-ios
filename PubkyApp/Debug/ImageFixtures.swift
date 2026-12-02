#if DEBUG
import Foundation
import UIKit

/// The image loader of a fixture run (any `-uiFixture` run except `-uiLiveViewer`, which reads real data, and
/// `-uiModerationFixtures`, which has its own): the seeded post's picture (also the article's cover), the v1 picture of
/// `-uiV1Fixtures` and the link previews' page image are a picture drawn at launch, and any other image is a 404, so no
/// fixture run loads an image from the network (`MediaViewerUITests`, `LinkPreviewUITests`, `SocialV1UITests`). Debug
/// builds only.
enum ImageFixtures {
    /// `{cdn}/files/{owner}/{id}/` of the file every fixture post with a picture points at (`NexusFixtures.fileURI`);
    /// its `main`, `feed` and `small` variants all start with it.
    static var seededFilePrefix: String {
        let id = URL(string: NexusFixtures.fileURI)?.lastPathComponent ?? ""
        return NexusEndpoints(configuration: .production).fileURL(relativePath: "\(NexusFixtures.author)/\(id)").absoluteString + "/"
    }

    /// `{v1 static}/files/{owner}/{hash}.{ext}/` of the v1 fixture picture (`NexusFixtures.v1ImageURI`), derived from
    /// `fileURL` so it follows the route the app picks for a v1 file.
    static var v1FilePrefix: String {
        NexusEndpoints(configuration: .production).fileURL(relativePath: "\(NexusFixtures.author)/\(NexusFixtures.v1ImageFilename)").absoluteString + "/"
    }

    /// The page image `NexusFixtures.ogMetadata(for:)` gives the link previews.
    static let previewImage = "https://pubky.app/preview.webp"

    static func loader() -> ImageLoader {
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        format.opaque = true
        let picture = UIGraphicsImageRenderer(size: CGSize(width: 320, height: 200), format: format).pngData { context in
            UIColor.systemTeal.setFill()
            context.fill(CGRect(x: 0, y: 0, width: 320, height: 200))
        }
        let prefixes = [seededFilePrefix, v1FilePrefix]
        return ImageLoader(http: FakeHTTPClient { request in
            let url = request.url?.absoluteString ?? ""
            return prefixes.contains { url.hasPrefix($0) } || url == previewImage ? .http(status: 200, body: picture) : .http(status: 404, body: Data())
        })
    }
}
#endif
