package app.pubky.ui

/** The tags of one list that loads and pages, and of its states. */
class ListTags(prefix: String) {
    val list = "$prefix.list"
    val loading = "$prefix.loading"
    val empty = "$prefix.empty"
    val error = "$prefix.error"
    val retry = "$prefix.retry"
    val refreshError = "$prefix.refreshError"
    val pagingSpinner = "$prefix.pagingSpinner"
    val pagingError = "$prefix.pagingError"
    val pagingRetry = "$prefix.pagingRetry"
}

/**
 * Stable test tags for every element a UI test touches. Tests query these strings, never visible copy. Tags are
 * exposed as resource IDs (see [app.pubky.navigation.PubkyApp]) so UI Automator can find them too.
 */
object TestTags {
    const val HOME_APP_NAME = "home.appName"

    // Home's list and its states.
    val HOME = ListTags("home")
    val HOME_LIST = HOME.list
    val HOME_LOADING = HOME.loading
    val HOME_EMPTY = HOME.empty
    val HOME_ERROR = HOME.error
    val HOME_RETRY = HOME.retry
    val HOME_REFRESH_ERROR = HOME.refreshError
    val HOME_PAGING_SPINNER = HOME.pagingSpinner
    val HOME_PAGING_ERROR = HOME.pagingError
    val HOME_PAGING_RETRY = HOME.pagingRetry

    /** The app's name in Home's top bar, a button there, and in Hot's. */
    const val TOP_BAR_TITLE = "topBar.title"

    // Home's filters: the button, the drawer, what dims the list beside it, a section's title and an option in it.
    const val HOME_FILTERS_BUTTON = "home.filters"
    const val HOME_COMPOSE = "home.compose"

    // Home's tabs: the strip, the drawer's own tab, and a saved feed's by its id.
    const val HOME_FEEDS = "home.feeds"
    const val HOME_DRAWER_TAB = "home.feedTab.drawer"

    fun homeFeedTab(id: String): String = "home.feedTab.feed.$id"

    const val HOME_FEED_CREATE = "home.feedCreate"
    const val HOME_FEED_EDIT = "home.feedEdit"

    // The form of a saved feed.
    const val FEED_FORM = "feed.form"
    const val FEED_CLOSE = "feed.close"
    const val FEED_NAME = "feed.name"
    const val FEED_TAG_FIELD = "feed.tagField"
    const val FEED_TAG_MESSAGE = "feed.tagMessage"
    const val FEED_ERROR = "feed.error"
    const val FEED_DELETE = "feed.delete"
    const val FEED_SAVE = "feed.save"

    fun feedTag(label: String): String = "feed.tag.$label"

    /** By its name ("reach", "sort", "layout", "content"), and one of its choices by the value it stores. */
    fun feedMenu(name: String): String = "feed.menu.$name"

    fun feedOption(name: String, value: String): String = "feed.option.$name.$value"

    const val FILTER_DRAWER = "filter.drawer"
    const val FILTER_SCRIM = "filter.scrim"

    /** By section ("reach", "sort", "content") and the option's `rawValue`. */
    fun filterSection(section: String): String = "filter.$section"

    fun filterOption(section: String, rawValue: String): String = "filter.$section.$rawValue"

    // Hot: the filters button, a tab by `HotSection.rawValue`, its lists, a featured tag by its place from 1 and one of its people.
    const val HOT_FILTERS_BUTTON = "hot.filters"
    val HOT_TAGS = ListTags("hot.tags")
    val HOT_USERS = ListTags("hot.users")
    val HOT_POSTS = ListTags("hot.posts")

    fun hotTab(rawValue: String): String = "hot.tab.$rawValue"

    fun hotTagCard(rank: Int): String = "hot.tagCard.$rank"

    fun hotTagger(label: String, pubky: String): String = "hot.tagger.$label.$pubky"

    // Search: its field with the chosen tags, what it offers, and what it found (its list, the spinner of a part of it, the error, nothing found).
    const val SEARCH_FIELD = "search.field"
    const val SEARCH_SPINNER = "search.spinner"
    const val SEARCH_CLEAR = "search.clear"
    const val SEARCH_BACK = "search.back"
    const val SEARCH_CLEAR_RECENT = "search.clearRecent"
    val SEARCH = ListTags("search")

    fun searchTag(label: String): String = "search.tag.$label"

    fun searchRemoveTag(label: String): String = "search.removeTag.$label"

    fun searchRecent(term: String): String = "search.recent.$term"

    fun searchFoundTag(label: String): String = "search.foundTag.$label"

    fun searchPerson(pubky: String): String = "search.person.$pubky"

    // A post card, by the post's composite id (`author:id`), and its parts.
    fun postCard(compositeId: String): String = "post.card.$compositeId"

    const val POST_AUTHOR = "post.author"
    const val POST_TEXT = "post.text"
    const val POST_TOMBSTONE = "post.tombstone"
    const val POST_REPOST_PREVIEW = "post.repostPreview"
    const val POST_LINK_PREVIEW = "post.linkPreview"

    /** The text of the post in a preview: a reposted post's, or a parent's. */
    const val POST_PREVIEW_TEXT = "post.previewText"

    /** A post's attachments, and one of them by its file's URI. */
    const val POST_MEDIA = "post.media"

    fun media(uri: String): String = "post.media.$uri"

    /** The "+N" of a card that leaves pictures or videos out. */
    const val POST_MEDIA_MORE = "post.mediaMore"

    // The pills of a card, by iOS's identifiers.
    const val POST_REPLY = "post.reply"
    const val POST_REPOST = "post.repost"
    const val POST_TAGS = "post.tags"
    const val POST_SAVE = "post.save"

    // The "Save post" sheet (iOS's identifiers) and what its last press came to.
    const val SAVE_SHEET = "save.sheet"
    const val SAVE_CLOSE = "save.close"
    const val SAVE_BOOKMARKS = "save.bookmarks"
    const val SAVE_NOTICE = "save.notice"

    /** The row of the viewer's collection [id], by its post's id. */
    fun saveCollection(id: String): String = "save.collection.$id"
    const val SAVE_LOADING = "save.loading"
    const val SAVE_LOAD_MORE = "save.loadMore"
    const val SAVE_NEW_NAME = "save.newCollectionName"
    const val SAVE_NEW_CREATE = "save.newCollectionCreate"

    // Collections and, opened from its card, Bookmarks (iOS's identifiers).
    const val COLLECTIONS_LIST = "collections.list"
    const val COLLECTIONS_MINE = "collections.mine"
    const val COLLECTIONS_FOLLOWED = "collections.followed"
    const val COLLECTIONS_DISCOVER = "collections.discover"

    /** A section's "Show more" and what it says in place of collections; [section] is one of the three above. */
    fun collectionsMore(section: String): String = "$section.more"
    fun collectionsStatus(section: String): String = "$section.status"

    // A collection's own page and the notice after a press on Follow.
    const val COLLECTION_ITEMS = "collection.items"
    const val COLLECTION_FOLLOW = "collection.follow"
    const val FOLLOW_NOTICE = "collection.notice"
    const val COLLECTION_DELETE = "collection.delete"
    const val COLLECTION_DELETE_CONFIRM = "collection.deleteConfirm"
    const val COLLECTION_DELETE_CANCEL = "collection.deleteCancel"

    // New Collection: its two controls on the destination, the intro and the form.
    const val COLLECTIONS_NEW = "collections.new"
    const val COLLECTIONS_NEW_BUTTON = "collections.newButton"
    const val COLLECTIONS_NEW_SHEET = "collections.newSheet"
    const val COLLECTIONS_INTRO_CONTINUE = "collections.intro.continue"
    const val COLLECTIONS_INTRO_CANCEL = "collections.intro.cancel"
    const val COLLECTION_FORM_NAME = "collectionForm.name"
    const val COLLECTION_FORM_DESCRIPTION = "collectionForm.description"
    fun collectionFormLayout(wire: String): String = "collectionForm.layout.$wire"
    const val COLLECTION_FORM_ADD_IMAGE = "collectionForm.addImage"
    const val COLLECTION_FORM_REMOVE_IMAGE = "collectionForm.removeImage"
    const val COLLECTION_FORM_COVER = "collectionForm.cover"
    const val COLLECTION_FORM_COVER_ERROR = "collectionForm.coverError"
    const val COLLECTION_FORM_ERROR = "collectionForm.error"
    const val COLLECTION_FORM_SAVE = "collectionForm.save"
    const val COLLECTION_FORM_CANCEL = "collectionForm.cancel"

    const val BOOKMARKS_CARD = "collections.bookmarks"
    const val SCREEN_BOOKMARKS = "screen.bookmarks"
    const val BOOKMARKS_BACK = "bookmarks.back"
    val BOOKMARKS = ListTags("bookmarks")

    // Changing the tags of a post or profile (iOS's identifiers): a chip, the "+" and its field, and the list of a card's panel.
    fun tagChip(label: String): String = "tag.$label"

    const val TAG_ADD = "tag.add"

    /** The chips of a collection on its own page, on one row. */
    const val TAG_ROW = "tagRow"
    const val TAG_FIELD = "tag.addField"
    const val TAG_CANCEL = "tag.cancel"
    val TAG_LIST = ListTags("tag.panel")

    // The "More" menu of a card, its pill by iOS's identifier, and the question before a deletion.
    const val POST_MENU = "post.menu"
    const val POST_MENU_COPY_LINK = "post.menu.copyLink"
    const val POST_MENU_COPY_TEXT = "post.menu.copyText"
    const val POST_MENU_EDIT = "post.menu.edit"
    const val POST_MENU_DELETE = "post.menu.delete"
    const val POST_DELETE_CONFIRM = "post.delete.confirm"
    const val POST_DELETE_CANCEL = "post.delete.cancel"

    /** What a deletion, a follow, a tag or a change of the profile the homeserver refused says. */
    const val WRITE_ERROR = "write.error"

    /** Says what happened to accessibility services, and shows nothing. */
    const val ANNOUNCEMENT = "announcement"

    // The controls of a video or an audio file, by its URI.
    fun mediaPlay(uri: String): String = "media.play.$uri"

    fun mediaPause(uri: String): String = "media.pause.$uri"

    fun mediaSeek(uri: String): String = "media.seek.$uri"

    fun mediaFailed(uri: String): String = "media.failed.$uri"

    // The full-screen viewer (iOS's identifiers), and the picture or video on its page, by its file's URI.
    const val MEDIA_VIEWER = "media.viewer"
    const val MEDIA_VIEWER_CLOSE = "media.viewer.close"
    const val MEDIA_VIEWER_COUNTER = "media.viewer.counter"

    fun viewerPage(uri: String): String = "media.viewer.$uri"

    // What is drawn in the place of a picture attachment, and an avatar's picture once it is there.
    const val PICTURE_LOADED = "picture.loaded"
    const val PICTURE_LOADING = "picture.loading"
    const val PICTURE_FAILED = "picture.failed"
    const val AVATAR_PICTURE = "avatar.picture"

    /** What covers a flagged person's picture until it is tapped. */
    const val AVATAR_BLURRED = "avatar.blurred"

    // An article's title, excerpt and cover in a card; on its own screen the blocks of its body, tagged by their place, and what follows them.
    const val ARTICLE_TITLE = "article.title"
    const val ARTICLE_EXCERPT = "article.excerpt"
    const val ARTICLE_COVER = "article.cover"
    const val ARTICLE_END = "article.end"

    fun articleBlock(position: Int): String = "article.block.$position"

    // A collection's card: all of it, its cover once there, and its owner's picture.
    const val COLLECTION_CARD = "collection.card"
    const val COLLECTION_COVER = "collection.cover"
    const val COLLECTION_OWNER = "collection.owner"

    /** What stands in for a moderated post or collection, in a card or a preview (iOS's identifier). */
    const val POST_MODERATED = "post.moderated"

    // "Leave Pubky?", asked before a web link opens: the question, the address and its two buttons.
    const val LEAVE = "leave"
    const val LEAVE_ADDRESS = "leave.address"
    const val LEAVE_OPEN = "leave.open"
    const val LEAVE_CANCEL = "leave.cancel"

    // A post's detail and its thread.
    const val SCREEN_POST = "screen.postDetail"
    const val POST_DETAIL_BACK = "postDetail.back"
    const val POST_DETAIL_LIST = "postDetail.list"
    const val POST_DETAIL_ERROR = "postDetail.error"
    const val POST_DETAIL_PARENT = "postDetail.parent"
    const val POST_DETAIL_REPLIES = "postDetail.replies"
    const val POST_DETAIL_REPLIES_EMPTY = "postDetail.repliesEmpty"
    const val POST_DETAIL_REPLIES_ERROR = "postDetail.repliesError"
    const val POST_DETAIL_REPLY_BAR = "postDetail.replyBar"
    const val POST_DETAIL_PAGING_ERROR = "postDetail.pagingError"
    const val POST_DETAIL_PAGING_RETRY = "postDetail.pagingRetry"

    // Another user's profile (the viewer's own is [SCREEN_PROFILE]).
    const val SCREEN_USER_PROFILE = "screen.userProfile"
    const val PROFILE_BACK = "profile.back"
    const val PROFILE_OVERVIEW = "profile.overview"
    const val PROFILE_AVATAR = "profile.avatar"

    /** The picture enlarged, and the dimmed profile around it. */
    const val PROFILE_AVATAR_ENLARGED = "profile.avatar.zoom"
    const val PROFILE_AVATAR_BACKDROP = "profile.avatar.zoomBackdrop"
    const val PROFILE_NAME = "profile.name"
    const val PROFILE_PUBKY = "profile.pubky"
    const val PROFILE_FOLLOWERS = "profile.followers"
    const val PROFILE_BIO = "profile.bio"

    /** The pills that copy the pubky and share the profile. */
    const val PROFILE_COPY = "profile.copy"
    const val PROFILE_SHARE = "profile.share"
    const val PROFILE_ERROR = "profile.error"
    const val PROFILE_RETRY = "profile.retry"
    const val PROFILE_LINKS_EMPTY = "profile.linksEmpty"
    const val PROFILE_POSTS_EMPTY = "profile.postsEmpty"
    const val PROFILE_SEE_ALL_TAGS = "profile.seeAllTags"
    const val PROFILE_SEE_ALL_POSTS = "profile.seeAllPosts"

    // The viewer's own profile: Sign out, the status button, and the picker it opens with its field for one's own words (iOS's identifiers).
    const val PROFILE_SIGN_OUT = "profile.signOut"
    const val PROFILE_STATUS = "profile.status"
    const val PROFILE_EDIT = "profile.editProfile"
    const val PROFILE_ADD_LINK = "profile.addLink"
    const val STATUS_PICKER = "screen.statusPicker"
    const val STATUS_CUSTOM = "status.custom"

    /** A status the picker offers, by what `profile.json` holds. */
    fun statusOption(value: String): String = "status.option.$value"

    // The Edit profile form.
    const val SCREEN_EDIT_PROFILE = "screen.editProfile"
    const val EDIT_PROFILE_BACK = "editProfile.back"
    const val EDIT_PROFILE_FORM = "editProfile.form"
    const val EDIT_PROFILE_RETRY = "editProfile.retry"
    const val EDIT_PROFILE_NAME = "editProfile.name"
    const val EDIT_PROFILE_BIO = "editProfile.bio"
    const val EDIT_PROFILE_ERROR = "editProfile.error"
    const val EDIT_PROFILE_ADD_LINK = "editProfile.addLink"
    const val EDIT_PROFILE_NEW_LABEL = "editProfile.newLinkLabel"
    const val EDIT_PROFILE_NEW_URL = "editProfile.newLinkURL"
    const val EDIT_PROFILE_COPY_URL = "editProfile.copyLinkURL"
    const val EDIT_PROFILE_SAVE_LINK = "editProfile.saveLink"
    const val EDIT_PROFILE_CHOOSE_AVATAR = "editProfile.chooseAvatar"
    const val EDIT_PROFILE_AVATAR_ACTION = "editProfile.avatarAction"
    const val EDIT_PROFILE_CANCEL = "editProfile.cancel"
    const val EDIT_PROFILE_SAVE = "editProfile.save"

    /** By its place among the rows, from 0. */
    fun editProfileLink(index: Int): String = "editProfile.link.$index"

    fun editProfileRemoveLink(index: Int): String = "editProfile.removeLink.$index"

    // The crop of a picked avatar.
    const val SCREEN_AVATAR_CROP = "screen.avatarCrop"
    const val AVATAR_CROP_PICTURE = "avatarCrop.picture"
    const val AVATAR_CROP_CANCEL = "avatarCrop.cancel"
    const val AVATAR_CROP_DONE = "avatarCrop.done"

    /** The heading of a tab other than the overview: its title and count. */
    const val PROFILE_TAB_TITLE = "profile.tabTitle"

    /** A tab of a profile, by `ProfileTab.rawValue`, and what the list in it is tagged with. */
    fun profileTab(rawValue: String): String = "profile.tab.$rawValue"

    fun profileList(rawValue: String): ListTags = ListTags("profile.$rawValue")

    // The viewer's Notifications tab: its list, the filter's button and its entries by type (null is "Show All"), and the rows.
    val NOTIFICATIONS = profileList("notifications")
    const val NOTIFICATIONS_FILTER = "notifications.filter"

    fun notificationsFilter(type: String?): String = "notifications.filter.${type ?: "all"}"

    fun notification(id: String): String = "notification.$id"

    /** The link at [position] in a profile's Links section. */
    fun profileLink(position: Int): String = "profile.link.$position"

    /** Someone in a list of people. */
    fun userCard(pubky: String): String = "user.card.$pubky"

    /** Follows them, or stops: on their profile and in lists of people (iOS's identifier). */
    fun followButton(pubky: String): String = "follow.$pubky"

    /** A tag in the Tagged tab, and one of the people who applied it. */
    fun profileTag(label: String): String = "profile.tag.$label"

    /** The tag itself in its row. */
    fun profileTagLabel(label: String): String = "profile.tagLabel.$label"

    fun profileSearchTag(label: String): String = "profile.searchTag.$label"

    fun tagger(label: String, pubky: String): String = "profile.tagger.$label.$pubky"

    /** How many more applied it. */
    fun moreTaggers(label: String): String = "profile.moreTaggers.$label"

    // The composer, by iOS's identifiers.
    const val PUBLISH_NOTICE = "publish.notice"
    const val PUBLISH_NOTICE_VIEW = "publish.notice.view"
    const val SCREEN_COMPOSER = "screen.composer"
    const val COMPOSER_TEXT = "composer.text"
    const val COMPOSER_POST = "composer.post"
    const val COMPOSER_CANCEL = "composer.cancel"
    const val COMPOSER_COUNTER = "composer.counter"
    const val COMPOSER_ERROR = "composer.error"
    const val COMPOSER_MENTION = "composer.mentionButton"
    const val COMPOSER_TAG_FIELD = "composer.tagField"
    const val COMPOSER_TAG_MESSAGE = "composer.tagMessage"
    const val COMPOSER_DISCARD = "composer.discard"
    const val COMPOSER_KEEP_EDITING = "composer.keepEditing"
    const val COMPOSER_PARENT = "composer.parent"
    const val COMPOSER_REPOST_PREVIEW = "composer.repostPreview"
    const val COMPOSER_PARENT_VIDEO = "composer.parent.video"
    const val COMPOSER_EDIT_ATTACHMENTS = "composer.editAttachments"

    const val COMPOSER_ADD_IMAGE = "composer.photoButton"
    const val COMPOSER_PICK_PHOTOS = "composer.pickPhotos"
    const val COMPOSER_PICK_FILES = "composer.pickFiles"
    const val COMPOSER_ATTACHMENTS = "composer.attachments"

    // The composer of an article: its body has the place of the post's text.
    const val COMPOSER_ADD_ARTICLE = "composer.articleButton"
    const val COMPOSER_ARTICLE_SECTIONS = "composer.articleSections"
    const val COMPOSER_ARTICLE_BODY = "composer.articleBody"
    const val COMPOSER_ARTICLE_WARNING = "composer.articleLengthWarning"
    const val COMPOSER_ARTICLE_TITLE = "composer.articleTitle"
    const val COMPOSER_ARTICLE_PREVIEW = "composer.articlePreview"
    const val COMPOSER_COVER = "composer.cover"
    const val COMPOSER_COVER_ADD = "composer.cover.add"
    const val COMPOSER_COVER_REMOVE = "composer.cover.remove"

    /** [section] in lower case. */
    fun composerArticleSection(section: String): String = "composer.articleSection.$section"

    fun composerAttachment(index: Int): String = "composer.attachment.$index"

    fun composerRemoveAttachment(index: Int): String = "composer.removeAttachment.$index"

    fun composerTag(label: String): String = "composer.tag.$label"

    fun composerDerivedTag(label: String): String = "composer.derivedTag.$label"

    /** The people suggested for a mention, and one of them. */
    const val MENTION_SUGGESTIONS = "mention.suggestions"

    fun mentionSuggestion(pubky: String): String = "mention.suggestion.$pubky"

    // The social v1 migration, by iOS's identifiers.
    const val SCREEN_MIGRATION = "screen.migration"
    const val MIGRATION_LOGO = "migration.logo"
    const val MIGRATION_TITLE = "migration.title"
    const val MIGRATION_BODY = "migration.subtitle"
    const val MIGRATION_STEP = "migration.progress.phase"
    const val MIGRATION_COUNT = "migration.progress.count"
    const val MIGRATION_RESUMED = "migration.progress.resumed"
    const val MIGRATION_START = "migration.start"
    const val MIGRATION_RETRY = "migration.retry"
    const val MIGRATION_CONTINUE = "migration.continue"
    const val MIGRATION_SIGN_OUT = "migration.signOut"

    // Signing in, by iOS's identifiers where it has one.
    const val SCREEN_SIGN_IN = "screen.signIn"
    const val SIGN_IN_TITLE = "signIn.title"
    const val SIGN_IN_RING = "signIn.ring"
    const val SIGN_IN_BITKIT = "signIn.bitkit"
    const val SIGN_IN_NEW_HERE = "signIn.join"
    const val SIGN_IN_NOTICE = "signIn.notice"
    const val SIGN_IN_NOTICE_TITLE = "signIn.notice.title"
    const val SIGN_IN_NOTICE_DETAIL = "signIn.notice.detail"
    const val SIGN_IN_GET_WALLET = "signIn.getWallet"
    const val SIGN_IN_FOOTER = "signIn.footer"
    const val SIGN_IN_LEGAL = "signIn.legal"
    const val SIGN_IN_AGE = "signIn.age"
    const val SIGN_IN_AGE_OK = "signIn.age.ok"

    /** A company or social link in the footer, by its `FooterLink`. */
    fun signInFooterLink(name: String): String = "signIn.footer.$name"

    // Signing up. A step has a screen's tag of its own; what several of them have is tagged once.
    const val SCREEN_SIGN_UP = "screen.signUp"
    const val SCREEN_SIGN_UP_PHONE = "screen.signUp.phone"
    const val SCREEN_SIGN_UP_CODE = "screen.signUp.code"
    const val SCREEN_JOIN = "screen.join"
    const val SIGN_UP_TITLE = "signUp.title"
    const val SIGN_UP_SUBTITLE = "signUp.subtitle"
    const val SIGN_UP_MESSAGE = "signUp.message"
    const val SIGN_UP_BACK = "signUp.back"
    const val SIGN_UP_CHECKING = "signUp.checking"
    const val SIGN_UP_UNAVAILABLE = "signUp.unavailable"
    const val SIGN_UP_RECEIVE_CODE = "signUp.receiveCode"
    const val SIGN_UP_LEGAL_TERMS = "signUp.legal.terms"
    const val SIGN_UP_LEGAL_POWERED_BY = "signUp.legal.poweredBy"
    const val SIGN_UP_PHONE = "signUp.phone"
    const val SIGN_UP_PHONE_VALID = "signUp.phone.valid"
    const val SIGN_UP_SEND_CODE = "signUp.sendCode"
    const val SIGN_UP_CODE = "signUp.code"
    const val SIGN_UP_RESEND = "signUp.resend"
    const val SIGN_UP_VERIFY = "signUp.verify"
    const val JOIN_GET_RING = "join.getRing"
    const val JOIN_KEYCHAINS = "join.keychains"
    const val JOIN_RING = "join.ring"
    const val JOIN_BITKIT = "join.bitkit"
    const val JOIN_BITKIT_RETURN = "join.bitkit.return"
    const val JOIN_BACK = "join.back"

    // The onboarding: its steps (the profile's is Edit profile's form), the notice over them, a tag of interest by its label, and the welcome.
    const val SCREEN_ONBOARDING_PROFILE = "screen.onboardingProfile"
    const val SCREEN_ONBOARDING_INTERESTS = "screen.onboardingInterests"
    const val SCREEN_ONBOARDING_SUGGESTIONS = "screen.onboardingSuggestions"
    const val ONBOARDING_BACK = "onboarding.back"
    const val ONBOARDING_CONTINUE = "onboarding.continue"
    const val ONBOARDING_FINISH = "onboarding.finish"
    const val ONBOARDING_NOTICE = "onboarding.notice"
    const val ONBOARDING_INTERESTS_UNAVAILABLE = "onboarding.interestsUnavailable"
    const val ONBOARDING_INTEREST_FIELD = "onboarding.interestField"
    const val ONBOARDING_FOLLOW_ALL = "onboarding.followAll"
    const val ONBOARDING_SUGGESTIONS_EMPTY = "onboarding.suggestionsEmpty"
    const val SCREEN_WELCOME = "screen.welcome"
    const val WELCOME_NAME = "welcome.name"
    const val WELCOME_EXPLORE = "welcome.explore"

    fun onboardingInterest(label: String): String = "onboarding.interest.$label"

    // The screens between signing in and signed in: one layout, so its parts are tagged once.
    const val SCREEN_RESTORING = "screen.restoring"
    const val SCREEN_WAITING = "screen.waiting"
    const val SCREEN_RESTORE_FAILED = "screen.restoreFailed"
    const val SCREEN_UNUSABLE_SESSION = "screen.unusableSession"
    const val SCREEN_PREFERENCES_UNAVAILABLE = "screen.preferencesUnavailable"
    const val STATUS_TITLE = "status.title"
    const val STATUS_BODY = "status.body"
    const val STATUS_NOTE = "status.note"

    /** By its `StatusAction`. */
    fun statusButton(action: String): String = "status.button.$action"

    const val BOTTOM_BAR = "bottomBar"

    // Bottom bar items, one per app.pubky.navigation.TopLevelDestination.
    const val TAB_HOME = "bottomBar.home"
    const val TAB_SEARCH = "bottomBar.search"
    const val TAB_HOT = "bottomBar.hot"
    const val TAB_COLLECTIONS = "bottomBar.collections"
    const val TAB_SETTINGS = "bottomBar.settings"
    const val TAB_PROFILE = "bottomBar.profile"

    /** The viewer's picture on Profile's item, and the ring around it while Profile is selected. */
    const val TAB_PROFILE_AVATAR = "bottomBar.profile.avatar"
    const val TAB_PROFILE_RING = "bottomBar.profile.ring"

    // The first screen of each destination.
    const val SCREEN_HOME = "screen.home"
    const val SCREEN_SEARCH = "screen.search"
    const val SCREEN_HOT = "screen.hot"
    const val SCREEN_COLLECTIONS = "screen.collections"
    const val SCREEN_SETTINGS = "screen.settings"
    const val SCREEN_PROFILE = "screen.profile"
}
