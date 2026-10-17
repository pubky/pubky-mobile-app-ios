/// Compile-time kill switches for shipped features, the same in Debug and Release. No runtime toggles.
enum FeatureFlags {
    /// Photo attachments on posts, replies and reposts (architecture.md, Binary uploads). `false` hides the
    /// composer's Add image button.
    static let postAttachments = true
    /// Edit profile, with the avatar: the screen and its three entry points (architecture.md, Profile editing).
    /// `false` hides Add Link and leaves the own profile's Edit profile pill and the Settings ▸ Account row as
    /// disabled "coming soon" buttons.
    static let profileEditing = true
}
