/// Features that are built but not shipped yet. Compile-time constants: on in Debug builds, off in Release until the
/// release stage of the upload plan turns them on. No runtime toggles.
enum FeatureFlags {
    #if DEBUG
    /// Images on posts and replies (upload plan stages 2a, 2b, 4).
    static let postAttachments = true
    /// Edit profile, with the avatar (stage 3): so far only the profile header avatar's UI-test hook; the screen and its
    /// entry points come with stage 3b.
    static let profileEditing = true
    #else
    static let postAttachments = false
    static let profileEditing = false
    #endif
}
