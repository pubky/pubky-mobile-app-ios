import Foundation

/// Stable identifiers shared by views and XCUITests.
enum AccessibilityID {
    static let signInScreen = "screen.signIn"
    static let signInButton = "signIn.button"
    static let signInBitkitButton = "signIn.bitkitButton"
    static let signInNotice = "signIn.notice"
    static let signInNoticeTitle = "signIn.notice.title"
    static let signInNoticeDetail = "signIn.notice.detail"
    static let signInFooter = "signIn.footer"
    static let ringStoreLink = "signIn.ringStoreLink"

    static let waitingScreen = "screen.waiting"
    static let waitingCancelButton = "waiting.cancel"

    static let restoringScreen = "screen.restoring"

    static let restoreFailedScreen = "screen.restoreFailed"
    static let restoreRetryButton = "restoreFailed.retry"
    static let restoreSignOutButton = "restoreFailed.signOut"

    static let unsupportedSessionScreen = "screen.unsupportedSession"
    static let unsupportedSignOutButton = "unsupportedSession.signOut"

    static let migrationScreen = "screen.migration"
    static let migrationTitle = "migration.title"
    static let migrationSubtitle = "migration.subtitle"
    static let migrationProgressPhase = "migration.progress.phase"
    static let migrationProgressCount = "migration.progress.count"
    static let migrationStartButton = "migration.start"
    static let migrationRetryButton = "migration.retry"
    static let migrationContinueButton = "migration.continue"
    static let migrationSignOutButton = "migration.signOut"

    static let homeScreen = "screen.home"
    static let homeFiltersButton = "home.filters"
    static let homeLogo = "home.logo"
    static let homeDiscoveryButton = "home.discovery"
    static let homeProfileButton = "home.profile"
    static let homeList = "home.list"
    static let homeRetryButton = "home.retry"
    static let bottomBar = "home.bottomBar"
    static let filterDrawer = "drawer.filters"
    static let discoveryDrawer = "drawer.discovery"
    static let userProfileScreen = "screen.userProfile"
    static let tagFeedScreen = "screen.tagFeed"
    static let postCard = "post.card"
    /// A post's picture once it is drawn (not its placeholder or the failure icon). On a card it is the button that
    /// opens the full-screen viewer, which takes the picture's identifier.
    static let loadedImage = "post.image.loaded"
    /// The full-screen viewer a post's picture opens, and its close button.
    static let mediaViewer = "media.viewer"
    static let mediaViewerClose = "media.viewer.close"
    /// A video's or an audio file's Play button, when the card plays the file just uploaded. Debug builds only set
    /// these identifiers; the CDN's are `post.video` / `post.audio`.
    static let postVideoLocal = "post.video.local"
    /// A video's Play button when it plays from the CDN.
    static let postVideo = "post.video"
    static let postAudioLocal = "post.audio.local"
    static let linkPreview = "post.linkPreview"
    static let postAuthor = "post.author"
    static let postDetailScreen = "screen.postDetail"
    static let postDetailReplies = "postDetail.replies"

    static let profileScreen = "screen.profile"
    static let profileName = "profile.name"
    static let profilePubky = "profile.pubky"
    static let profileAvatar = "profile.avatar"
    /// The enlarged picture a tap on the profile's avatar opens.
    static let profileAvatarZoom = "profile.avatar.zoom"
    static let profileUserList = "profile.userList"
    static let profileTaggedList = "profile.taggedList"
    static let profileSeeAllTags = "profile.seeAllTags"
    static let collectionItems = "collection.items"
    static let repostPreview = "post.repostPreview"
    static let settingsScreen = "screen.settings"
    static func settingsTab(_ section: SettingsSection) -> String { "settings.tab.\(section.rawValue)" }
    static let unmuteAllButton = "settings.unmuteAll"
    static func settingsSection(_ section: SettingsSection) -> String { "screen.settings.\(section.rawValue)" }
    static func unmuteButton(_ pubky: String) -> String { "settings.unmute.\(pubky)" }
    static let settingsDeleteAccount = "settings.deleteAccount"
    static let deleteAccountScreen = "screen.deleteAccount"
    static let deleteAccountConfirm = "deleteAccount.confirm"
    static let deleteAccountCancel = "deleteAccount.cancel"
    static let profileMuteButton = "profile.mute"
    static func followButton(_ pubky: String) -> String { "follow.\(pubky)" }
    static let writeErrorBanner = "write.error"
    static func tagChip(_ label: String) -> String { "tag.\(label)" }
    static let addTagButton = "tag.add"
    static let addTagField = "tag.addField"
    static let collectionsScreen = "screen.collections"
    static let bookmarksCard = "collections.bookmarks"
    static let bookmarksScreen = "screen.bookmarks"
    static let hotScreen = "screen.hot"
    static let hotFilters = "hot.filters"
    static let hotFilterDrawer = "drawer.hotFilters"
    static func hotTab(_ section: HotModel.Section) -> String { "hot.tab.\(section.rawValue)" }
    static func hotTagCard(_ rank: Int) -> String { "hot.card.\(rank)" }
    static let searchScreen = "screen.search"
    static let searchField = "search.field"
    static let searchRecent = "search.recent"
    static let searchClearRecent = "search.clearRecent"
    static let searchBar = "search.bar"
    static let searchClear = "search.clear"
    static let searchTagPosts = "search.tagPosts"
    static func searchRemoveTag(_ label: String) -> String { "search.removeTag.\(label)" }
    static let notificationsList = "profile.notifications"
    static let notificationsFilter = "notifications.filter"
    static let notificationsBadge = "home.notificationsBadge"
    static func feedTab(_ id: String) -> String { "home.feed.\(id)" }
    static func profileTab(_ tab: ProfileTab) -> String { "profile.tab.\(tab.rawValue)" }
    static let profileRetryButton = "profile.retry"
    static let profileSignOutButton = "profile.signOut"
    static let profileEditProfile = "profile.editProfile"
    static let profileAddLink = "profile.addLink"
    static let profileStatus = "profile.status"
    static let statusPickerScreen = "screen.statusPicker"
    static func statusOption(_ value: String) -> String { "status.option.\(value)" }
    static let statusCustomField = "status.custom"
    static let settingsEditProfile = "settings.editProfile"
    static let mentionSuggestions = "mentionSuggestions"
    static func mentionSuggestion(_ index: Int) -> String { "mentionSuggestion.\(index)" }

    // Composing.
    static let composeButton = "home.compose"
    static let replyPill = "post.reply"
    static let repostPill = "post.repost"
    static let tagPill = "post.tag"
    static let replyBar = "postDetail.replyBar"
    static let composerScreen = "screen.composer"
    static let composerText = "composer.text"
    static let composerPostButton = "composer.post"
    static let composerCancelButton = "composer.cancel"
    static let composerCounter = "composer.counter"
    static let composerError = "composer.error"
    static let composerTagField = "composer.tagField"
    static let composerMentionButton = "composer.mentionButton"
    static let composerPhotoButton = "composer.photoButton"
    /// The Add image menu's items (with `postFileAttachments`): Photo Library and Choose File.
    static let composerPickPhotos = "composer.pickPhotos"
    static let composerPickFiles = "composer.pickFiles"
    /// The draft's photo at `index` (0-based, in the order added).
    static func composerAttachment(_ index: Int) -> String { "composer.attachment.\(index)" }
    static func composerRemoveAttachment(_ index: Int) -> String { "composer.removeAttachment.\(index)" }
    static let composerDiscardButton = "composer.discard"
    static let composerKeepEditingButton = "composer.keepEditing"
    static let composerParentPreview = "composer.parent"
    /// The post being reposted, under the composer's text.
    static let composerRepostPreview = "composer.repostPreview"
    static let composerTagMessage = "composer.tagMessage"
    static func composerTag(_ label: String) -> String { "composer.tag.\(label)" }
    static func composerDerivedTag(_ label: String) -> String { "composer.derivedTag.\(label)" }
    static let composerArticleButton = "composer.articleButton"
    static let composerArticleSections = "composer.articleSections"
    static let composerArticleTitle = "composer.articleTitle"
    static let composerArticleBody = "composer.articleBody"
    static let composerArticleLengthWarning = "composer.articleLengthWarning"
    static let composerCover = "composer.cover"
    static let composerCoverAdd = "composer.cover.add"
    static let composerCoverRemove = "composer.cover.remove"
    static let composerArticlePreview = "composer.articlePreview"
    static let composerEditAttachments = "composer.editAttachments"
    static let publishNotice = "publish.notice"
    static let publishNoticeView = "publish.notice.view"

    // Edit profile.
    static let editProfileScreen = "screen.editProfile"
    static let editProfileRetry = "editProfile.retry"
    static let editProfileName = "editProfile.name"
    static let editProfileBio = "editProfile.bio"
    /// The URL field of the link row at `index` (0-based, in the form's order).
    static func editProfileLink(_ index: Int) -> String { "editProfile.link.\(index)" }
    static func editProfileRemoveLink(_ index: Int) -> String { "editProfile.removeLink.\(index)" }
    static let editProfileAddLink = "editProfile.addLink"
    static let editProfileNewLinkLabel = "editProfile.newLinkLabel"
    static let editProfileNewLinkURL = "editProfile.newLinkURL"
    static let editProfileSaveLink = "editProfile.saveLink"
    static let editProfileCopyLinkURL = "editProfile.copyLinkURL"
    /// The avatar preview; `AvatarView` adds `.local`, `.image` or `.initial`.
    static let editProfileAvatar = "editProfile.avatar"
    static let editProfileChooseAvatar = "editProfile.chooseAvatar"
    /// "Delete" or "Choose file" under the preview.
    static let editProfileAvatarAction = "editProfile.avatarAction"
    static let editProfileSave = "editProfile.save"
    static let editProfileCancel = "editProfile.cancel"

    // Saving posts (the pill and its sheet).
    static let savePill = "post.save"
    static let saveSheet = "save.sheet"
    static let saveClose = "save.close"
    static let saveBookmarksRow = "save.bookmarks"
    static func saveCollection(_ id: String) -> String { "save.collection.\(id)" }
    static let saveLoadMore = "save.loadMore"
    static let saveNewCollectionName = "save.newCollectionName"
    static let saveNewCollectionCreate = "save.newCollectionCreate"

    // Saved feeds: the tab bar's entry points and the Create Feed / Edit Feed sheet.
    static let homeFeedCreate = "home.feed.create"
    static let homeFeedEdit = "home.feed.edit"
    static let feedSheet = "feed.sheet"
    static let feedClose = "feed.close"
    static let feedName = "feed.name"
    static let feedReach = "feed.reach"
    static let feedSort = "feed.sort"
    static let feedLayout = "feed.layout"
    static let feedContent = "feed.content"
    static let feedTagField = "feed.tagField"
    static func feedTag(_ label: String) -> String { "feed.tag.\(label)" }
    static let feedError = "feed.error"
    static let feedSave = "feed.save"
    static let feedDelete = "feed.delete"

    // New Collection.
    static let collectionsNew = "collections.new"
    /// The small "New" button beside "My Collections".
    static let collectionsNewButton = "collections.newButton"
    static let newCollectionSheet = "collections.newSheet"
    static let collectionsIntroContinue = "collections.intro.continue"
    static let collectionsIntroCancel = "collections.intro.cancel"
    static let collectionFormName = "collectionForm.name"
    static let collectionFormDescription = "collectionForm.description"
    static func collectionFormLayout(_ raw: String) -> String { "collectionForm.layout.\(raw)" }
    static let collectionFormAddImage = "collectionForm.addImage"
    static let collectionFormRemoveImage = "collectionForm.removeImage"
    static let collectionFormCoverError = "collectionForm.coverError"
    static let collectionFormError = "collectionForm.error"
    static let collectionFormSave = "collectionForm.save"
    static let collectionFormCancel = "collectionForm.cancel"

    // A collection's page.
    static let collectionFollow = "collection.follow"
    static let collectionDelete = "collection.delete"
    static let collectionDeleteConfirm = "collection.deleteConfirm"

    // Post menu and deleting.
    static let postMenu = "post.menu"
    static let postTombstone = "post.tombstone"
    static let postOpenButton = "post.open"
    static let deletePostConfirmButton = "post.delete.confirm"
    static let deletePostCancelButton = "post.delete.cancel"
}
