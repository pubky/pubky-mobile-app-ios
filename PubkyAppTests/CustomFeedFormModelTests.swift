import Foundation
import Testing
@testable import PubkyApp

private let viewer = SDKFixtures.pubky

private func storedFeed(id: String = "FEEDX", name: String = "Stored", icon: String? = "pickaxe", tags: [String] = ["mining"], domainTags: [String]? = nil, reach: String = "all", sort: String = "recent", layout: String = "columns", content: String? = nil) throws -> CustomFeed {
    var config: [String: Any] = ["tags": tags, "reach": reach, "sort": sort, "layout": layout, "content": (content as Any?) ?? NSNull()]
    if let domainTags { config["domain_tags"] = domainTags }
    var object: [String: Any] = ["name": name, "created_at": 1, "feed": config]
    if let icon { object["icon"] = icon }
    let json = String(decoding: try JSONSerialization.data(withJSONObject: object), as: UTF8.self)
    return try #require(CustomFeed.parse(id: id, json: json))
}

private func written(_ call: (method: String, url: String, content: String)?) throws -> [String: Any] {
    let call = try #require(call)
    return try #require(try JSONSerialization.jsonObject(with: Data(call.content.utf8)) as? [String: Any])
}

@MainActor
private struct Rig {
    let sdk = FakePubkySDKClient()
    let feeds: CustomFeedsModel

    init() {
        let service = SocialWriteService(sdk: sdk, store: InMemorySessionStore(initial: StoredSession(pubky: viewer, sessionSecret: SDKFixtures.sessionSecret)), pubky: viewer)
        feeds = CustomFeedsModel(repository: CustomFeedsRepository(sdk: sdk, cache: .inMemoryOnly()), pubky: viewer, writes: FeedWriteService(service: service))
    }

    func form(_ mode: CustomFeedFormModel.Mode = .create) -> CustomFeedFormModel {
        CustomFeedFormModel(mode: mode, feeds: feeds)
    }

    /// A create form with a name and a tag, ready to save.
    func filledForm() -> CustomFeedFormModel {
        let form = form()
        form.name = "Pubky news"
        form.tagDraft = "pubky"
        form.addTag()
        return form
    }
}

@MainActor
struct CustomFeedFormModelTests {
    // MARK: Fields

    @Test func saveNeedsANameAndATag() async throws {
        let rig = Rig()
        let form = rig.form()
        #expect(form.mode == .create)
        #expect(form.icon == "activity", "a new feed gets the web's default icon")
        #expect(form.reach == .reach("all") && form.sort == "recent" && form.layout == "columns" && form.content == nil, "the web's defaults")
        #expect(!form.canSave)

        form.name = "   "
        form.tagDraft = "pubky"
        #expect(form.addTag())
        #expect(!form.canSave, "a blank name")
        form.name = " Pubky "
        #expect(form.canSave)
        form.removeTag("pubky")
        #expect(!form.canSave, "no tag")
        #expect(await form.save() == nil, "a form that cannot save does not write")
        #expect(rig.sdk.writeCalls.isEmpty)

        // Profile tags are enough where the reach takes them (Tagged as); dropping them leaves nothing.
        let tagged = rig.form(.edit(try storedFeed(tags: [], domainTags: ["pubky"], reach: "wot")))
        #expect(tagged.canSave)
        tagged.pick(reach: "all")
        #expect(!tagged.canSave)
    }

    @Test func editStartsFromTheStoredFeed() throws {
        let rig = Rig()
        let mining = try storedFeed(name: "Mining", icon: "pickaxe", tags: ["mining"], reach: "all", sort: "recent", layout: "columns", content: nil)
        let form = rig.form(.edit(mining))
        #expect(form.name == "Mining" && form.tags == ["mining"] && form.domainTags.isEmpty)
        #expect(form.reach == .reach("all") && form.sort == "recent" && form.layout == "columns" && form.content == nil)
        #expect(form.icon == "pickaxe", "the stored icon is kept")
        #expect(form.canSave)
        #expect(!form.isUnsupportedReach && !form.isUnsupportedContent)

        let noIcon = rig.form(.edit(try storedFeed(icon: nil)))
        #expect(noIcon.icon == "activity", "a feed made before icons has the default one")

        let tagged = rig.form(.edit(try storedFeed(tags: ["bitcoin"], domainTags: ["pubky"], reach: "wot")))
        #expect(tagged.reach == .taggedAs, "wot with profile tags is Tagged as")
        #expect(tagged.reachTitle == "Tagged as")
        #expect(tagged.domainTags == ["pubky"])
        #expect(!tagged.isUnsupportedReach)
        #expect(rig.form(.edit(try storedFeed(reach: "wot"))).reach == .reach("wot"), "wot alone is My network")
        #expect(rig.form(.edit(try storedFeed(reach: "wot"))).reachTitle == "My network")

        let followers = rig.form(.edit(try storedFeed(reach: "followers")))
        #expect(followers.isUnsupportedReach, "a valid spec reach the form has no entry for")
        #expect(followers.reachTitle == "Unsupported (set elsewhere)")

        let hologram = rig.form(.edit(try storedFeed(content: "hologram")))
        #expect(hologram.isUnsupportedContent)
        #expect(hologram.contentTitle == "Unsupported (set elsewhere)")
        #expect(rig.form(.edit(try storedFeed(content: "image"))).contentTitle == "Images")

        let odd = rig.form(.edit(try storedFeed(sort: "weird", layout: "")))
        #expect(odd.sort == "recent" && odd.layout == "columns", "a sort or layout the menus have no entry for starts from the default")
    }

    @Test func pickingAReachDropsProfileTags() throws {
        let rig = Rig()
        let form = rig.form(.edit(try storedFeed(tags: ["bitcoin"], domainTags: ["pubky"], reach: "wot")))
        #expect(form.reach == .taggedAs)
        form.pick(reach: "following")
        #expect(form.reach == .reach("following"))
        #expect(form.domainTags.isEmpty, "profile tags are authored only under Tagged as, so they cannot stay on another reach")
        #expect(form.reachTitle == "Following")
        #expect(CustomFeedFormModel.reachOptions.map(\.title) == ["My network", "Following", "Friends", "Me", "All"], "the web's order, less Tagged as")
    }

    @Test func visualLayoutOffersAllImagesOrVideos() throws {
        let rig = Rig()
        let form = rig.form()
        #expect(form.contentChoices.map(\.title) == ["All", "Posts", "Articles", "Collections", "Images", "Videos", "Links", "Files"])
        form.pick(content: "short")
        #expect(form.content == "short")

        form.layout = "visual"
        #expect(form.contentChoices.map(\.title) == ["All", "Images", "Videos"])
        #expect(form.content == nil, "Posts cannot be shown as Visual: back to All")

        form.pick(content: "image")
        form.layout = "list"
        #expect(form.content == "image")
        form.layout = "visual"
        #expect(form.content == "image", "Images can")
        form.pick(content: CustomFeedFormModel.allContent)
        #expect(form.content == nil)

        // A feed another client left in a pair the form cannot show starts with the content corrected.
        let stored = rig.form(.edit(try storedFeed(layout: "visual", content: "short")))
        #expect(stored.content == nil)
        #expect(!stored.isUnsupportedContent)
    }

    @Test func tagsAreSanitizedDedupedAndCappedAtFive() {
        let rig = Rig()
        let form = rig.form()
        #expect(form.tagPlaceholder == "add tag")

        form.tagDraft = "  Bitcoin "
        #expect(form.addTag())
        #expect(form.tags == ["bitcoin"], "as specs stores it")
        #expect(form.tagDraft.isEmpty)
        form.tagDraft = "BITCOIN"
        #expect(form.addTag(), "a repeat only clears the field")
        #expect(form.tags == ["bitcoin"])

        form.tagDraft = "two words"
        #expect(!form.addTag(), "a label specs rejects")
        #expect(form.tagDraft == "two words", "stays for correction")
        #expect(form.tagMessage != nil)
        form.tagDraft = ""
        #expect(form.addTag(), "an empty field is nothing to add")

        for tag in ["a", "b", "c", "d"] {
            form.tagDraft = tag
            #expect(form.addTag())
        }
        #expect(form.tags == ["bitcoin", "a", "b", "c", "d"])
        #expect(!form.canAddTag)
        #expect(form.tagPlaceholder == "limit reached")
        form.tagDraft = "sixth"
        #expect(!form.addTag())
        #expect(form.tags.count == 5)

        form.removeTag("a")
        #expect(form.canAddTag && form.tagPlaceholder == "add tag")
        #expect(form.tags == ["bitcoin", "b", "c", "d"])
    }

    // MARK: Saving

    @Test func saveWritesTheFormLikeTheWeb() async throws {
        let rig = Rig()
        let form = rig.filledForm()
        let created = try #require(await form.save())
        #expect(created.name == "Pubky news")
        let json = try written(rig.sdk.writeCalls.last)
        #expect(json["name"] as? String == "Pubky news")
        #expect(json["icon"] as? String == "activity")
        let feed = try #require(json["feed"] as? [String: Any])
        #expect(feed["tags"] as? [String] == ["pubky"])
        #expect(feed["reach"] as? String == "all")
        #expect(feed["content"] is NSNull, "All is no content filter")
        #expect(rig.feeds.feeds.map(\.id) == [created.id])
        #expect(form.errorMessage == nil && !form.isWorking)
    }

    @Test func editWritesTheChangedFieldsAndKeepsTheRest() async throws {
        let rig = Rig()
        let oldID = "FEED000000000000000000000C"
        let mining = try storedFeed(id: oldID, name: "Mining", icon: "pickaxe", tags: ["mining"], layout: "columns")
        let form = rig.form(.edit(mining))
        form.name = "Mining news"
        form.sort = "popularity"
        form.layout = "cards"
        form.pick(content: "image")
        let saved = try #require(await form.save())

        let calls = rig.sdk.writeCalls
        #expect(calls.map(\.method) == ["PUT", "DELETE", "DELETE"], "a changed config is a new file, then v1 public and private old copies go")
        #expect(calls.contains { $0.method == "DELETE" && $0.url == "pubky://\(viewer)/priv/social/v1/feeds/\(oldID).json" })
        let json = try written(calls.first)
        #expect(json["name"] as? String == "Mining news")
        #expect(json["icon"] as? String == "pickaxe", "the stored icon stays")
        let feed = try #require(json["feed"] as? [String: Any])
        #expect(feed["sort"] as? String == "popularity")
        #expect(feed["layout"] as? String == "cards")
        #expect(feed["content"] as? String == "image")
        #expect(feed["tags"] as? [String] == ["mining"])
        #expect(saved.id != oldID)
    }

    @Test func whatTheFormCannotOfferIsWrittenBackAsItWas() async throws {
        let rig = Rig()
        let tagged = rig.form(.edit(try storedFeed(tags: ["bitcoin"], domainTags: ["pubky"], reach: "wot")))
        tagged.name = "Tagged renamed"
        _ = try #require(await tagged.save())
        let json = try #require(try written(rig.sdk.writeCalls.first)["feed"] as? [String: Any])
        #expect(json["reach"] as? String == "wot", "Tagged as is wot")
        #expect(json["domain_tags"] as? [String] == ["pubky"], "with its profile tags")

        let followers = rig.form(.edit(try storedFeed(id: "FEED0000000000000000000008", reach: "followers")))
        followers.name = "Followers renamed"
        _ = try #require(await followers.save())
        // The fixture's id is not the hash of its config, so the edit PUTs a new file and then DELETEs the old one.
        let kept = try #require(try written(rig.sdk.writeCalls.last { $0.method == "PUT" })["feed"] as? [String: Any])
        #expect(kept["reach"] as? String == "followers", "a reach set elsewhere survives an unrelated edit")
    }

    @Test func aFailedSaveKeepsTheFormWithTheWebMessage() async throws {
        let rig = Rig()
        let form = rig.filledForm()
        rig.sdk.setWriteFailure("Request failed: 503")

        #expect(await form.save() == nil)
        #expect(form.errorMessage == "Could not create feed. Try again.")
        #expect(form.name == "Pubky news" && form.tags == ["pubky"], "the form is as it was")
        #expect(!form.isWorking)
        #expect(rig.feeds.feeds.isEmpty)

        rig.sdk.setWriteFailure(nil)
        let created = try #require(await form.save(), "Save tried again works")
        #expect(form.errorMessage == nil, "and takes the message away")

        let edit = rig.form(.edit(created))
        edit.name = "Renamed"
        rig.sdk.setWriteFailure("Request failed: 503")
        #expect(await edit.save() == nil)
        #expect(edit.errorMessage == "Could not update feed. Try again.")

        #expect(await edit.delete() == false)
        #expect(edit.errorMessage == "Could not delete feed. Try again.")
        #expect(rig.feeds.feeds.count == 1, "still listed")
    }

    @Test func deleteOnlyInEditMode() async throws {
        let rig = Rig()
        let create = rig.filledForm()
        #expect(await create.delete() == false)
        #expect(rig.sdk.writeCalls.isEmpty, "nothing to delete in a new feed's form")

        let created = try #require(await create.save())
        let edit = rig.form(.edit(created))
        #expect(await edit.delete())
        #expect(rig.sdk.writeCalls.last?.method == "DELETE")
        #expect(rig.sdk.writeCalls.last?.url == "pubky://\(viewer)/priv/social/v1/feeds/\(created.id).json")
        #expect(rig.feeds.feeds.isEmpty)
        #expect(edit.errorMessage == nil)
    }
}
