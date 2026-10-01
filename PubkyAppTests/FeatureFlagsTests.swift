import Testing
@testable import PubkyApp

/// Tests run on Debug builds, where the unreleased features are on. Release builds compile them off.
struct FeatureFlagsTests {
    @Test func unreleasedFeaturesAreOnInDebugBuilds() {
        #expect(FeatureFlags.postAttachments)
        #expect(FeatureFlags.profileEditing)
    }
}
