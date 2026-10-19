/// Compile-time switches, no runtime toggles. A shipped feature's switch is the same in Debug and Release (a kill
/// switch); one not yet tried on a device is on in Debug and off in Release.
enum FeatureFlags {
    /// Photo attachments on posts, replies and reposts (architecture.md, Binary uploads). `false` hides the
    /// composer's Add image button.
    static let postAttachments = true
    /// Edit profile, with the avatar: the screen and its three entry points (architecture.md, Profile editing).
    /// `false` hides Add Link and leaves the own profile's Edit profile pill and the Settings ▸ Account row as
    /// disabled "coming soon" buttons.
    static let profileEditing = true
    /// Deleting a post nothing points at also deletes its files, blob then file record, unless another known file uses
    /// the blob (architecture.md, Deleting). `false` deletes the post only and leaves its files on the homeserver.
    #if DEBUG
    static let deletePostFiles = true
    #else
    static let deletePostFiles = false
    #endif
    /// Setting a status from the own profile (architecture.md, Profile status): the status button under the profile's
    /// pills and its "Select Status" sheet. `false` hides both; the status still shows as a line, read the web's way.
    #if DEBUG
    static let profileStatus = true
    #else
    static let profileStatus = false
    #endif
    /// Deleting the account from Settings ▸ Account (architecture.md, Deleting the account). `false` leaves the Delete
    /// Account button disabled ("coming soon"), as before.
    #if DEBUG
    static let accountDeletion = true
    #else
    static let accountDeletion = false
    #endif
    #if DEBUG
    /// Sign-up through Pubky Ring and the onboarding of a new account (architecture.md, "Sign-up and onboarding"): the
    /// sign-in screen's "New here?" and its Join screen, the `profile.json` check after sign-in and restore, and the
    /// profile, tags of interest and follow steps. `false` hides "New here?" and skips the check, so a pubky without a
    /// profile lands on Home as before.
    static let onboarding = true
    #else
    static let onboarding = false
    #endif
    #if DEBUG
    /// Getting an invite code with a phone number (web Fair Access, `/onboarding/human`, its SMS path) and Ring's sign-up link
    /// (architecture.md, "Sign-up and onboarding"): the sign-in screen's "New here?", which opens the phone step, then the
    /// Install screen, whose "Continue with Pubky Ring" asks Ring to create and sign up the pubky. Needs `onboarding` (the
    /// `profile.json` check that starts the new account's onboarding). `false` hides "New here?".
    static let phoneSignup = onboarding
    #else
    static let phoneSignup = false
    #endif
    /// Video, audio and other files on posts, replies and reposts, next to photos (architecture.md, Binary uploads).
    /// `false` keeps the photo picker to photos and the Add image button a plain photo button (no Choose File), and the
    /// composer refuses anything but images. On in Debug, off in Release until tested on a device.
    #if DEBUG
    static let postFileAttachments = true
    #else
    static let postFileAttachments = false
    #endif

    // Not shipped yet: on in Debug, off in Release until tested on a device.
    #if DEBUG
    /// Writing articles (architecture.md, Articles): the composer's Add article button. `false` hides it; articles stay
    /// readable.
    static let articleWriting = true
    /// Editing a published post (architecture.md, Editing): `false` hides Edit post in a post's More menu.
    static let postEditing = true
    /// Drafts that survive the app being killed (architecture.md, Drafts): `false` stops the composer saving its draft
    /// when the app leaves the foreground and reopening a saved one at launch.
    static let composerDrafts = true
    #else
    static let articleWriting = false
    static let postEditing = false
    static let composerDrafts = false
    #endif

    /// Report post (web `DialogReportPost`): the "Report post" item in the More menu of somebody else's post, and its
    /// sheet. `false` hides the item. On in Debug only until it is tried on a device.
    #if DEBUG
    static let reportPost = true
    #else
    static let reportPost = false
    #endif
    /// Feedback (web `DialogFeedback`): Settings ▸ FAQ's Feedback section and a tappable Feedback card in the discovery
    /// drawer. `false` hides the section and leaves the card the static picture it was. On in Debug only until it is
    /// tried on a device.
    #if DEBUG
    static let sendFeedback = true
    #else
    static let sendFeedback = false
    #endif
    /// Blurring what the moderation account flagged (web `ModerationBlurOverlay`), as the Privacy setting "Blur censored
    /// posts or profile pictures" promises: post content, collections and profile pictures. `false` blurs nothing,
    /// whatever the setting says. On in Debug only until it is tried on a device.
    #if DEBUG
    static let moderationBlur = true
    #else
    static let moderationBlur = false
    #endif

    #if DEBUG
    /// Bookmarking posts and following collections (architecture.md, Bookmarks). `false` keeps the card's save pill
    /// inert, the Bookmarks lists as Nexus returns them and the collection page without Follow.
    static let bookmarks = true
    #else
    static let bookmarks = false
    #endif

    #if DEBUG
    /// Creating, editing and deleting saved feeds (architecture.md, Saved feeds). `false` keeps Create Feed as the
    /// disabled "coming soon" tab and no pencil on the tabs.
    static let customFeedWrites = true
    #else
    static let customFeedWrites = false
    #endif

    #if DEBUG
    /// Creating collections, adding and removing their posts, deleting your own (architecture.md, Collections).
    /// `false` keeps New Collection as the disabled "coming soon" card, Save post with Bookmarks only, and
    /// collections not deletable.
    static let collectionWrites = true
    #else
    static let collectionWrites = false
    #endif
}
