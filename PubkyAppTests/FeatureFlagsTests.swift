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
    }
}
