import Testing
@testable import PubkyApp

/// A shipped flag has no Debug or Release branch: what this Debug test reads is what a Release build compiles. A flag
/// for a feature not yet tried on a device is on in Debug and off in Release.
struct FeatureFlagsTests {
    @Test func shippedFeaturesAreOn() {
        #expect(FeatureFlags.postAttachments)
        #expect(FeatureFlags.profileEditing)
    }

    /// Release compiles `deletePostFiles` off, so this reads the Debug value only.
    @Test func deletingAPostsFilesIsOnInDebugBuilds() {
        #expect(FeatureFlags.deletePostFiles)
    }

    @Test func untestedFeaturesAreOnInDebugBuilds() {
        #expect(FeatureFlags.profileStatus)
        #expect(FeatureFlags.accountDeletion)
        #expect(FeatureFlags.postFileAttachments)
    }

    /// Release compiles `onboarding` off, a branch the tests cannot see as they run in Debug only: the Release build is
    /// what proves it compiles off.
    @Test func onboardingIsOnInDebug() {
        #expect(FeatureFlags.onboarding)
    }

    /// Release compiles `phoneSignup` off, which the tests cannot see either: the Release build proves it. It needs
    /// `onboarding`, whose `profile.json` check starts the new account's onboarding.
    @Test func phoneSignupIsOnInDebugWithOnboarding() {
        #expect(FeatureFlags.phoneSignup)
        #expect(FeatureFlags.onboarding)
    }

    /// Release compiles these three off (`#else false`); a test host only ever runs the Debug values.
    @Test func composerFeaturesAreOnInDebugBuilds() {
        #expect(FeatureFlags.articleWriting)
        #expect(FeatureFlags.postEditing)
        #expect(FeatureFlags.composerDrafts)
    }

    @Test func unreleasedFeaturesAreOnInDebugBuilds() {
        #expect(FeatureFlags.bookmarks)
        #expect(FeatureFlags.customFeedWrites)
        #expect(FeatureFlags.collectionWrites)
    }
}
