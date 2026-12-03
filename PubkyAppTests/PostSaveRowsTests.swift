import Foundation
import Testing
@testable import PubkyApp

private let viewer = SDKFixtures.pubky
private let author = NexusFixtures.author
private let itemID = "0035Q4D3H1SF0"

private func envelope(name: String = "Reading list", items: [String] = []) -> String {
    String(decoding: try! JSONSerialization.data(withJSONObject: ["name": name, "description": "", "items": items, "layout": "grid"] as [String: Any]), as: UTF8.self)
}

private func collection(_ id: String, name: String = "Reading list", items: [String] = []) -> TimelinePost {
    fixturePost(id, author: viewer, content: envelope(name: name, items: items), kind: "collection")
}

struct PostSaveRowsTests {
    private let item = fixturePost(itemID)

    @Test func membershipFollowsTheOverlay() {
        let holding = collection("0035QCOLL0001", name: "Reading list", items: [postURI(itemID)])
        let other = collection("0035QCOLL0002", name: "Later")

        let nexus = PostSaveRows.make(post: item, collections: [holding, other], isDeleted: { _ in false }, content: { $0.details.content })
        #expect(nexus.map(\.name) == ["Reading list", "Later"], "in the order given")
        #expect(nexus.map(\.isSaved) == [true, false])
        #expect(nexus.map(\.id) == ["0035QCOLL0001", "0035QCOLL0002"])

        // What the viewer wrote since wins over the snapshots, as `LocalCollectionsModel.content(of:)` has it.
        let written: [String: String] = [
            holding.id: envelope(name: "Reading list", items: []),
            other.id: envelope(name: "Later (renamed)", items: [postURI(itemID)]),
        ]
        let overlaid = PostSaveRows.make(post: item, collections: [holding, other], isDeleted: { _ in false }, content: { written[$0.id] ?? $0.details.content })
        #expect(overlaid.map(\.isSaved) == [false, true], "removed from one, added to the other")
        #expect(overlaid.map(\.name) == ["Reading list", "Later (renamed)"], "the name is the shown envelope's")
        #expect(overlaid.first?.collection == holding, "the row toggles the collection as listed")

        let another = fixturePost("0035Q2WK2N3QG")
        #expect(PostSaveRows.make(post: another, collections: [holding], isDeleted: { _ in false }, content: { $0.details.content }).map(\.isSaved) == [false], "another post is not in it")
    }

    @Test func aV1StringItemAndAV1ObjectItemCountAsSaved() {
        let v1 = "pubky://\(author)/pub/social/v1/posts/\(itemID)"
        let objects = String(decoding: try! JSONSerialization.data(withJSONObject: ["name": " Notes ", "items": [["uri": v1, "note": "why"]]] as [String: Any]), as: UTF8.self)
        let strings = collection("0035QCOLL0001", name: "Reading list", items: [v1])
        let noted = fixturePost("0035QCOLL0002", author: viewer, content: objects, kind: "collection")
        let rows = PostSaveRows.make(post: item, collections: [strings, noted], isDeleted: { _ in false }, content: { $0.details.content })
        #expect(rows.map(\.isSaved) == [true, true])
        #expect(rows.map(\.name) == ["Reading list", "Notes"], "the name trimmed, as the normalised envelope had it")
    }

    @Test func deletedCollectionsAreLeftOut() {
        let kept = collection("0035QCOLL0001")
        let deleted = collection("0035QCOLL0002", name: "Gone")
        let rows = PostSaveRows.make(post: item, collections: [kept, deleted], isDeleted: { $0.id == deleted.id }, content: { $0.details.content })
        #expect(rows.map(\.name) == ["Reading list"])
        #expect(PostSaveRows.make(post: item, collections: [deleted], isDeleted: { _ in true }, content: { $0.details.content }).isEmpty)
    }

    @Test func aCollectionWithoutAReadableEnvelopeHasNoRow() {
        let broken = fixturePost("0035QCOLL0003", author: viewer, content: "not an envelope", kind: "collection")
        let tombstone = fixturePost("0035QCOLL0004", author: viewer, content: PostTombstone.content, kind: "collection")
        let rows = PostSaveRows.make(post: item, collections: [broken, collection("0035QCOLL0001"), tombstone], isDeleted: { _ in false }, content: { $0.details.content })
        #expect(rows.map(\.id) == ["0035QCOLL0001"])
    }
}
