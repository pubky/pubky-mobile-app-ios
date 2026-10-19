import Foundation
import PubkyAppSpecsKit

extension SocialWriteService {
    /// The collection post from `pubky-app-specs` (web `createCollectionPost`): `envelope` serialized into the content of
    /// a post of kind `collection`, under a new timestamp id. Nothing is written; `put(url:json:)` sends it. `.invalid`
    /// when specs refuses it (a member that is not a canonical post URI, say).
    func collectionObject(_ envelope: CollectionRules.Envelope) throws(SocialWriteError) -> PreparedPost {
        let object: SpecsObject
        do {
            object = try createCollectionPost(author: pubky, name: envelope.name, description: envelope.description, items: envelope.items, coverImage: envelope.coverImage, layout: envelope.layout.rawValue)
        } catch {
            throw .invalid(String(describing: error))
        }
        return try preparedCollection(object)
    }

    /// An edit of one of the viewer's collections (web `editPost` over `PostNormalizer.toEdit`): `postJSON` is the post as
    /// the homeserver has it now, whose content is replaced by `envelope`; its kind, its lock and everything else stay,
    /// under the same id and URL. Nothing is written. `.invalid` when specs refuses it.
    func editedCollectionObject(id: String, postJSON: String, envelope: CollectionRules.Envelope) throws(SocialWriteError) -> PreparedPost {
        let object: SpecsObject
        do {
            object = try editCollectionPost(author: pubky, postId: id, postJson: postJSON, name: envelope.name, description: envelope.description, items: envelope.items, coverImage: envelope.coverImage, layout: envelope.layout.rawValue)
        } catch {
            throw .invalid(String(describing: error))
        }
        return try preparedCollection(object)
    }

    /// One of the viewer's posts as their homeserver has it now (the `publishedProfile` read): a public read, no session.
    /// A missing post is a `.homeserver` error whose `httpStatus` is 404.
    func publishedPost(id: String) async throws(SocialWriteError) -> String {
        let raw = await sdk.getPublic(url: Self.postURI(author: pubky, id: id))
        switch SDKResponseDecoder.payload(from: raw) {
        case .success(let json): return json
        case .failure(.sdk(let message)): throw .homeserver(message)
        case .failure(.malformedResponse), .failure(.malformedPayload): throw .homeserver("malformed response")
        }
    }

    /// The post specs built, as a `PreparedPost` with the envelope string read back from its JSON.
    private func preparedCollection(_ object: SpecsObject) throws(SocialWriteError) -> PreparedPost {
        guard let data = object.json.data(using: .utf8),
              let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let content = json["content"] as? String
        else { throw .invalid("the collection just built does not read back") }
        return PreparedPost(
            id: object.id,
            path: object.path,
            url: object.url,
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
