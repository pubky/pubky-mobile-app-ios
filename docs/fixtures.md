# Debug fixtures and launch flags

Debug builds read these launch arguments; Release builds contain no fixture path. They are defined in
`PubkyApp/Debug/DebugFixture.swift` (and `ModerationFixtures.swift`), and `AppDependencies` swaps in the fakes when
`-uiFixture` is present: a fake SDK, Keychain, Nexus, homeserver, Homegate and pubky.app support routes, and an image
loader that draws the fixture posts' picture and the link previews' page image at launch (`ImageFixtures.swift`), and
fixed answers for Settings ▸ Help ▸ Network diagnostics. A fixture run makes no network request unless
`-uiLiveViewer` or `-uiLiveNetworkDiagnostics` asks for one.

Every flag except `-uiFixture` does something only alongside `-uiFixture`. Pass them in Xcode (Product ▸ Scheme ▸
Edit Scheme ▸ Run ▸ Arguments), from a UI test (`app.launchArguments`), or on an installed build:

```sh
xcrun simctl launch <simulator> app.pubky.mobile -uiFixture restored -uiEditFixtures
```

## `-uiFixture <name>`

| Name | What it fakes | Used by |
|------|---------------|---------|
| `signedOut` | An empty Keychain: the sign-in screen. | `SignInJourneyUITests`, `FairAccessUITests` |
| `waiting` | A Ring that never answers: the waiting screen. | `SignInJourneyUITests`, `FairAccessUITests` |
| `error` | Ring cannot be opened: the sign-in notice with the App Store link. | `SignInJourneyUITests`, `FairAccessUITests` |
| `restoring` | A stored session whose restore never completes: the restoring screen. | `SignInJourneyUITests` |
| `authenticated` | A Ring that approves at once: the whole sign-in through to Home. | `SignInJourneyUITests`, `FairAccessUITests`, `OnboardingUITests`, `ComposeJourneyUITests` |
| `restored` | A stored session that restores: signed in with a small feed, a profile, notifications, two saved feeds and a fake homeserver that accepts writes. The everyday one. | Every other UI test |

## Flags

| Flag | What it fakes | Used by |
|------|---------------|---------|
| `-uiFailPostWrites <n>` | The first n post, reply or repost writes (deletes included) fail with a 503, then writes succeed. Not with `-uiFailProfileWrites`. | `ComposeJourneyUITests`, `PostDeletionUITests`, `PostEditUITests` |
| `-uiFailProfileWrites <n>` | The same for `profile.json`: an Edit profile save, a status, the last DELETE of an account deletion. | `EditProfileUITests`, `ProfileStatusUITests`, `DeleteAccountUITests`, `OnboardingUITests` |
| `-uiFailWritesTo <fragment> <n>` | The first n writes to URLs containing the fragment (`/bookmarks/`, `/feeds/`) fail with a 503. Not with `-uiFailPostWrites`. | `BookmarksUITests`, `CustomFeedWritesUITests` |
| `-uiFailSupportRequests <n>` | The fake pubky.app refuses the first n reports or feedback messages (a 500 with the route's message). | `ReportPostUITests`, `FeedbackUITests` |
| `-uiSmsInfo <geoblocked\|unavailable>` | The fake Homegate's availability answer for the phone step (default: available). | `FairAccessUITests` |
| `-uiFailSmsSend <blocked\|rateLimited>` | The fake Homegate refuses every send-code request that way. The code it accepts is `123456`. | `FairAccessUITests` |
| `-uiKeepInvite` | Keeps the invite code the phone step handed out across launches (otherwise every launch starts with none). | `FairAccessUITests` |
| `-uiRingWithoutPubky` | With `authenticated`: the fake Ring holds no pubky, approves only a sign-up link and drops a sign-in link with no callback. | `FairAccessUITests` |
| `-uiNewAccount` | With `authenticated` or `restored`: no `profile.json` and unknown to Nexus, so signing in starts the onboarding. | `OnboardingUITests`, `FairAccessUITests` |
| `-uiKeepDrafts` | Keeps the composer's saved draft across launches (otherwise every launch starts with none). | `ComposerDraftUITests` |
| `-uiDeletionFixtures` | Adds two of the viewer's own posts, a tombstone (`deleted: true` with empty content, as Nexus sends one) with a reply under it and a repost of the tombstone to the feed. | `PostDeletionUITests`, `OwnProfileLocalPostsUITests` |
| `-uiEditFixtures` | Adds a short post and an article of the viewer's own to the top of the feed. | `PostEditUITests` |
| `-uiCollectionFixtures` | Adds the viewer's collection "Reading list", holding the feed's first post, to the fake Nexus and homeserver. | `CollectionWritesUITests` |
| `-uiReplyParent <image\|link>` | Makes a post with only that kind of media the feed's first card. | `ReplyParentUITests` |
| `-uiModerationFixtures` | Adds a post and a profile the moderation account tagged `nudity`, and a repost of that post, to the top of the feed. | `ModerationBlurUITests` |
| `-uiModerationCollection` | With `-uiModerationFixtures`: a flagged collection is the feed's first card. | `ModerationBlurUITests` |
| `-uiAttachSampleImage` | Every composer opens with one photo attached (a JPEG drawn at launch). | `ComposeWithPhotoUITests`, `ArticleComposeUITests`, `PostDeletionUITests` |
| `-uiAttachSampleFiles` | Every composer opens with a video (as if from Photos), a WAV and a PDF (as if from Files). | `ComposeWithFilesUITests` |
| `-uiArticleSampleCover` | An article's Add image takes the sample picture instead of opening the photo picker. | `ArticleComposeUITests` |
| `-uiAvatarSampleImage` | Edit profile's avatar pick skips the picker and the crop screen and takes the sample picture's centred square. | `EditProfileUITests` |
| `-uiV1Fixtures` | With `restored`: a migrated user's posts top the feed, every reference in the social v1 spelling: a picture and a video under `/pub/social/v1/files/` with no file metadata, a repost of the picture post, a reply to it, a collection with a v1 envelope and a `deleted: true` post. The image loader also serves the v1 picture (`ImageFixtures.v1FilePrefix`, derived from `NexusEndpoints.fileURL`). | `SocialV1UITests` |
| `-uiLegacyGrant` | With `restored`: the stored session restores with only `/pub/pubky.app/:rw` (a pre-social-v1 grant), so launch clears it and shows `.permissionsUpgradeRequired`; signing in again approves all four social v1 capabilities through to Home. | `SocialV1UITests` |
| `-uiTrimmedGrant` | With `authenticated`: the fake Ring approves with only `/pub/pubky.app/:rw` (missing social v1 scopes), so the app refuses adoption, revokes it, and lands on `.insufficientPermissions`. | `SocialV1UITests` |
| `-uiMigrationGate` | With `restored` or `authenticated`: turns on the blocking social v1 migration gate with a scripted unmigrated account (confirm → progress → summary → Home), isolated to its own ephemeral `UserDefaults` suite. | `SocialV1UITests` |
| `-uiMigrationFail <incomplete\|quota\|unsupported>` | With `-uiMigrationGate`: the first migration run stops on that blocked screen; tapping Retry then completes the migration to Home. | `SocialV1UITests` |
| `-uiLiveViewer <pubky>` | With `restored`: reads the real Nexus and link-preview proxy as that account; writes still go to the fake homeserver. For reproducing feed issues with real data. | None: UI tests stay offline |
| `-uiLiveMutes <pubky,…> <seconds>` | With `-uiLiveViewer`: those accounts are muted, and homeserver reads are held until that many seconds after launch (later reads go through at once). | None |
| `-uiLiveNetworkDiagnostics` | With any fixture: Settings ▸ Help ▸ Network diagnostics makes the crate's real, read-only calls on the public network, about the default homeserver as when signed out (the fixture's session is a fake). Without it the screen gets fixed answers (`NetworkDiagnosticsUITests`). For recording simulator runs in `docs/networking.md`. | None: UI tests stay offline |

The fake homeserver lists what is PUT and forgets what is DELETEd for saved feeds, posts and `profile.json`.

## Adding a flag

Add the constant with a doc comment to `DebugFixture` next to the others, read it only when `fromLaunchArguments`
found a fixture, and add a row here with the tests that use it.
