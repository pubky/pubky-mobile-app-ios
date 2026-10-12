import Testing
@testable import PubkyApp

/// Tests run on Debug builds; the shipped features are on there, as in Release.
struct FeatureFlagsTests {
    @Test func shippedFeaturesAreOn() {
        #expect(FeatureFlags.postAttachments)
        #expect(FeatureFlags.profileEditing)
    }
}
