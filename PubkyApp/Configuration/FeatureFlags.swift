/// Features that are built but not shipped yet. Compile-time constants: on in Debug builds, off in Release until they
/// ship. No runtime toggles.
enum FeatureFlags {
    #if DEBUG
    /// Photo attachments on posts, replies and reposts (architecture.md, Binary uploads).
    static let postAttachments = true
    /// Edit profile, with the avatar: the screen and its three entry points (architecture.md, Profile editing).
    static let profileEditing = true
    #else
    static let postAttachments = false
    static let profileEditing = false
    #endif
}
