import Testing
@testable import PubkyApp

/// The flags have no Debug or Release branch: what this Debug test reads is what a Release build compiles.
struct FeatureFlagsTests {
    @Test func shippedFeaturesAreOn() {
        #expect(FeatureFlags.postAttachments)
        #expect(FeatureFlags.profileEditing)
        #expect(FeatureFlags.deletePostFiles)
        #expect(FeatureFlags.profileStatus)
        #expect(FeatureFlags.accountDeletion)
        #expect(FeatureFlags.onboarding)
        #expect(FeatureFlags.phoneSignup)
        #expect(FeatureFlags.postFileAttachments)
        #expect(FeatureFlags.articleWriting)
        #expect(FeatureFlags.postEditing)
        #expect(FeatureFlags.composerDrafts)
        #expect(FeatureFlags.reportPost)
        #expect(FeatureFlags.sendFeedback)
        #expect(FeatureFlags.moderationBlur)
        #expect(FeatureFlags.bookmarks)
        #expect(FeatureFlags.customFeedWrites)
        #expect(FeatureFlags.collectionWrites)
    }

    @Test func hiddenFeaturesAreOff() {
        #expect(!FeatureFlags.ringDeepLinkSignIn)
    }
}
