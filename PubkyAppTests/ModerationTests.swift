import Foundation
import os
import Testing
@testable import PubkyApp

/// Posts the moderation account flagged are blurred until the viewer shows them (web `detectModerationFromTags` and
/// `ModerationController`), unless the Privacy setting "Blur censored posts or profile pictures" is off.
@MainActor
struct ModerationTests {
    private static let moderator = AppConfiguration.production.moderationID
    private static let viewer = SDKFixtures.pubky

    private func tags(_ label: String, by taggers: [String]) -> [NexusTag] {
        [NexusTag(label: label, taggers: taggers, taggersCount: taggers.count, relationship: false)]
    }

    /// A post by a named author with `tags` instead of the fixture's own.
    private func post(_ id: String = "0035QM0D00001", content: String = "Secret text", kind: String = "short", tags: [NexusTag]) -> TimelinePost {
        var object = NexusFixtures.postJSON(id: id, content: content, indexedAt: 1_800_000_000_500, kind: kind)
        object["tags"] = tags.map { ["label": $0.label, "taggers": $0.taggers, "taggers_count": $0.taggersCount, "relationship": $0.relationship] as [String: Any] }
        let decoded = try! JSONDecoder().decode(NexusPost.self, from: NexusFixtures.data(object))
        let author = NexusUserDetails(profile: UserProfile(pubky: NexusFixtures.author, name: "Satoshi", avatarURL: nil))
        return TimelinePost(post: decoded, author: author, attachments: [])
    }

    private func flagged(_ id: String = "0035QM0D00001", content: String = "Secret text", kind: String = "short") -> TimelinePost {
        post(id, content: content, kind: kind, tags: tags("nudity", by: [Self.moderator]))
    }

    private func makeModel(isEnabled: Bool = true, users: ModeratedUsers? = nil, store: InMemoryPreferencesStore = InMemoryPreferencesStore()) -> (ModerationModel, PreferencesModel) {
        let preferences = PreferencesModel(store: store, pubky: Self.viewer)
        let model = ModerationModel(preferences: preferences, rules: ModerationRules(configuration: .production), users: users, isEnabled: isEnabled)
        return (model, preferences)
    }

    @Test func onlyTheModeratorAddingAModeratedLabelCounts() {
        let rules = ModerationRules(configuration: .production)
        #expect(rules.isModerated(tags("nudity", by: [Self.moderator])))
        #expect(rules.isModerated(tags("nudity", by: ["someoneelse", Self.moderator])), "among other taggers")
        #expect(!rules.isModerated(tags("nudity", by: ["someoneelse"])), "anybody else's nudity tag is just a tag")
        #expect(!rules.isModerated(tags("spam", by: [Self.moderator])), "not a moderated label")
        #expect(!rules.isModerated(tags("Nudity", by: [Self.moderator])), "labels match exactly")
        #expect(!rules.isModerated([]))
        #expect(!ModerationRules(moderatorID: "", labels: ["nudity"]).isModerated(tags("nudity", by: [""])), "no moderator, no moderation")
    }

    @Test func theAppUsesTheWebsProductionModerationConfig() {
        #expect(AppConfiguration.production.moderationID == "euarj183st16psbzusb44usk8i1k5foubnw7zt3n3j8h9zxg6hro")
        #expect(AppConfiguration.production.moderatedTags == ["nudity"])
    }

    @Test func aModeratedPostIsBlurredUntilShown() {
        let (model, _) = makeModel()
        let post = flagged()
        #expect(model.isBlurred(post))
        model.unblur(post.id)
        #expect(!model.isBlurred(post), "shown")
        #expect(!model.isBlurred(id: post.id, tags: post.post.tags), "wherever else the same post is drawn")
    }

    @Test func showingOnePostLeavesOthersBlurred() {
        let (model, _) = makeModel()
        let first = flagged("0035QM0D00001")
        let second = flagged("0035QM0D00002")
        model.unblur(first.id)
        #expect(!model.isBlurred(first))
        #expect(model.isBlurred(second))
    }

    @Test func theSettingOffBlursNothing() {
        let (model, preferences) = makeModel()
        let post = flagged()
        #expect(model.isBlurred(post))
        preferences.update { $0.privacy.blurCensored = false }
        #expect(!model.isBlurred(post))
        preferences.update { $0.privacy.blurCensored = true }
        #expect(model.isBlurred(post), "and on again")
    }

    @Test func aPostWithoutTheTagIsNeverBlurred() {
        let (model, _) = makeModel()
        #expect(!model.isBlurred(post(tags: [])))
        #expect(!model.isBlurred(post(tags: tags("nudity", by: ["someoneelse"]))))
    }

    @Test func theFeatureOffBlursNothing() {
        let (model, _) = makeModel(isEnabled: false)
        #expect(!model.isBlurred(flagged()))
    }

    @Test func theComposerDoesNotSayWhatIsHidden() {
        let secret = flagged(content: "Secret text")
        let repost = ComposerParentContent.spokenRepostLabel(for: secret, moderated: true)
        #expect(repost == "Reposting Satoshi: Post content moderated.")
        #expect(!repost.contains("Secret"))
        #expect(ComposerParentContent.spokenLabel("Replying to", for: secret, moderated: true) == "Replying to Satoshi: Post content moderated.")

        let collection = flagged(content: NexusFixtures.collectionContent, kind: "collection")
        #expect(ComposerParentContent.spokenLabel("Replying to", for: collection, moderated: true) == "Replying to Satoshi: Collection content moderated.")

        #expect(ComposerParentContent.spokenLabel("Replying to", for: secret).contains("Secret text"), "not moderated: the text is read")
        #expect(ComposerParentContent.spokenLabel("Replying to", for: secret, moderated: false) == ComposerParentContent.spokenLabel("Replying to", for: secret))

        let deleted = flagged(content: "[DELETED]")
        #expect(ComposerParentContent.spokenLabel("Replying to", for: deleted, moderated: true) == ComposerParentContent.deletedMessage, "deleted wins")
    }

    // MARK: Profile pictures

    @Test func aFlaggedProfilePictureIsBlurredUntilShown() {
        let users = ModeratedUsers()
        let (model, _) = makeModel(users: users)
        #expect(!model.isAvatarBlurred("flagged-user"), "nobody is flagged yet")
        users.record(["flagged-user": true, "other-user": false])
        #expect(model.isAvatarBlurred("flagged-user"))
        #expect(!model.isAvatarBlurred("other-user"))
        model.unblur("flagged-user")
        #expect(!model.isAvatarBlurred("flagged-user"), "shown for the session")
    }

    @Test func theSettingOffShowsProfilePictures() {
        let users = ModeratedUsers()
        users.record(["flagged-user": true])
        let (model, preferences) = makeModel(users: users)
        #expect(model.isAvatarBlurred("flagged-user"))
        preferences.update { $0.privacy.blurCensored = false }
        #expect(!model.isAvatarBlurred("flagged-user"))
        #expect(!makeModel(isEnabled: false, users: users).0.isAvatarBlurred("flagged-user"), "the feature off blurs nothing")
    }

    @Test func theAvatarOwnerComesFromTheCDNURL() {
        let endpoints = NexusEndpoints(configuration: .production)
        let cdn = endpoints.avatarURL(pubky: "some-user", indexedAt: 1)
        #expect(AvatarView.owner(url: cdn, pubky: nil) == "some-user")
        #expect(AvatarView.owner(url: cdn, pubky: "known-user") == "known-user", "the call site's pubky wins")
        #expect(AvatarView.owner(url: URL(fileURLWithPath: "/tmp/avatar/some-user"), pubky: nil) == nil, "a file is not a CDN picture")
        #expect(AvatarView.owner(url: URL(string: "https://example.com/files/some-user"), pubky: nil) == nil)
        #expect(AvatarView.owner(url: nil, pubky: nil) == nil)
    }

    @Test func aFlagThatArrivesReachesAnAvatarAlreadyDrawn() {
        let users = ModeratedUsers()
        let (model, _) = makeModel(users: users)
        let fired = OSAllocatedUnfairLock(initialState: 0)
        withObservationTracking {
            _ = model.isAvatarBlurred("flagged-user")
        } onChange: {
            fired.withLock { $0 += 1 }
        }
        users.record(["flagged-user": true])
        #expect(fired.withLock { $0 } == 1, "the avatar on screen is told")
        #expect(model.isAvatarBlurred("flagged-user"))
    }
}
