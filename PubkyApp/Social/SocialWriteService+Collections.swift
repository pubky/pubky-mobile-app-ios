import Foundation
import PubkyAppSpecsKit

extension SocialWriteService {
    /// The v1 collection post from `pubky-social-specs` (`v1CreateCollection`): `envelope` serialized into a versioned
    /// post of kind `collection`. Nothing is written; `put(url: post.versionURL, json: post.json)` sends it.
    func collectionObject(_ envelope: CollectionRules.Envelope) throws(SocialWriteError) -> PreparedPost {
        let object: V1PostObject
        do {
            let items = envelope.entries.map { V1CollectionItem(uri: Self.canonicalTargetURI($0.uri), note: $0.note) }
            object = try v1CreateCollection(
                author: pubky,
                name: envelope.name,
                description: envelope.description.isEmpty ? nil : envelope.description,
                items: items,
                coverImage: envelope.coverImage,
                layout: envelope.layout.rawValue
            )
        } catch {
            throw .invalid(String(describing: error))
        }
        return try preparedCollection(object)
    }

    /// A versioned v1 edit of one of the viewer's collections (`v1EditCollection`): preserves post-level,
    /// envelope-level and per-item unknown members (`extra`) and curator notes.
    func editedCollectionObject(
        id: String,
        headEditID: String,
        postJSON: String,
        envelope: CollectionRules.Envelope
    ) throws(SocialWriteError) -> PreparedPost {
        let object: V1PostObject
        do {
            let items = envelope.entries.map { V1CollectionItem(uri: Self.canonicalTargetURI($0.uri), note: $0.note) }
            object = try v1EditCollection(
                author: pubky,
                postId: id,
                headEditId: headEditID,
                existingJson: postJSON,
                name: envelope.name,
                description: envelope.description.isEmpty ? nil : envelope.description,
                items: items,
                coverImage: envelope.coverImage,
                layout: envelope.layout.rawValue
            )
        } catch {
            throw .invalid(String(describing: error))
        }
        return try preparedCollection(object)
    }

    /// The post specs built, as a `PreparedPost` with the envelope string read back from its JSON.
    private func preparedCollection(_ object: V1PostObject) throws(SocialWriteError) -> PreparedPost {
        guard let data = object.json.data(using: .utf8),
              let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let content = json["content"] as? String
        else { throw .invalid("the collection just built does not read back") }
        return PreparedPost(
            id: object.id,
            editID: object.editId,
            path: object.path,
            url: object.url,
            versionURL: object.versionUrl,
            json: object.json,
            content: content,
            kind: .collection,
            parentURI: nil,
            parentCompositeID: nil,
            tagLabels: [],
            authorPubky: pubky
        )
    }
}
