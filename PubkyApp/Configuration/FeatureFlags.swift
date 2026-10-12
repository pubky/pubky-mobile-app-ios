/// Features gated at compile time. Photo attachments and profile editing have shipped: on in Debug and in Release.
/// No runtime toggles.
enum FeatureFlags {
    #if DEBUG
    /// Images on posts and replies (upload plan stages 2a, 2b, 4).
    static let postAttachments = true
    /// Edit profile, with the avatar (stage 3): the screen, its three entry points and the avatar UI-test hooks.
    static let profileEditing = true
    #else
    static let postAttachments = true
    static let profileEditing = true
    #endif
}
