import Foundation
import Testing
@testable import PubkyApp

/// Web `PostAttachmentsImagesAndVideos`: a card draws at most four images and videos and badges the last with the rest;
/// the post's detail draws them all.
struct MediaAttachmentsLayoutTests {
    private func files(_ count: Int) -> [NexusFileDetails] {
        (0..<count).map { i in
            NexusFileDetails(
                id: "F\(i)", name: "p\(i).jpg", src: "pubky://owner/pub/pubky.app/blobs/B\(i)", contentType: "image/jpeg",
                size: 1, createdAt: 0, indexedAt: NexusTimestamp(0), ownerID: "owner",
                uri: "pubky://owner/pub/pubky.app/files/F\(i)", urls: NexusFileURLs(main: "owner/F\(i)/main", feed: nil, small: nil)
            )
        }
    }

    @Test(arguments: [0, 1, 4])
    func upToFourAreAllDrawnWithNoBadge(count: Int) {
        let (shown, hidden) = MediaAttachmentsView.visibleMedia(files(count), showsAll: false)
        #expect(shown.count == count)
        #expect(hidden == 0)
    }

    @Test(arguments: [5, 7, 10])
    func aCardDrawsFourAndCountsTheRest(count: Int) {
        let all = files(count)
        let (shown, hidden) = MediaAttachmentsView.visibleMedia(all, showsAll: false)
        #expect(shown.map(\.uri) == all.prefix(4).map(\.uri), "the first four, in order")
        #expect(hidden == count - 4)
    }

    @Test(arguments: [5, 10])
    func theDetailDrawsEveryOne(count: Int) {
        let all = files(count)
        let (shown, hidden) = MediaAttachmentsView.visibleMedia(all, showsAll: true)
        #expect(shown.map(\.uri) == all.map(\.uri))
        #expect(hidden == 0)
    }
}
