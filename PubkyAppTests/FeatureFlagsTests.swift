import Testing
@testable import PubkyApp

/// The flags have no Debug or Release branch: what this Debug test reads is what a Release build compiles.
struct FeatureFlagsTests {
    @Test func shippedFeaturesAreOn() {
        #expect(FeatureFlags.postAttachments)
        #expect(FeatureFlags.profileEditing)
    }
}
