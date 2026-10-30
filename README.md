# Pubky App iOS

Native SwiftUI iPhone app for [Pubky](https://pubky.app), built to reach feature parity with the web app
([`pubky/franky`](https://github.com/pubky/franky)) while reusing its data model and design system. It signs in
with [Pubky Ring](https://pubkyring.app/), reads the social graph from Nexus, and writes to the user's homeserver:
objects built by [`pubky-app-specs`](https://github.com/pubky/pubky-app-specs) (and the web's own `settings.json`)
through the pinned, unmodified [`pubky-core-ffi`](https://github.com/pubky/pubky-core-ffi), and file bytes (photos,
videos, audio and other files) through the app's own URLSession upload (the FFI sends text only).

## What works today

**Signing in (a pubky Pubky Ring shares through the keychain)**

- The sign-in screen lists the pubkys Pubky Ring shares through the keychain as cards, with the name and avatar Nexus
  has for each (else the name in its `profile.json`, else the short pubky). A tap signs in with that pubky in place:
  the app approves the sign-in itself with the key Ring shares, and Ring is not opened. The tapped card shows
  "Signing in…" and Cancel while the others wait.
- With no pubky to list, a card offers Get Pubky Ring (the App Store page) or, when Ring is installed, Open Pubky Ring.
  The list is read again whenever the app becomes active while signed out.
- The older sign-in, which hands Ring a link and waits for its callback, is kept but hidden
  (`FeatureFlags.ringDeepLinkSignIn`).

**Signing up (an invite code from Homegate, the account from Pubky Ring)**

- The sign-in screen's "New here?" opens the web's Fair Access phone step (a number, then the code texted to it
  through Homegate, which ends with an invite code), then the Pubky Ring install screen, whose Continue sends Ring a
  sign-up link with that code. The account itself is made by Pubky Ring from the app's link.
- The onboarding: after sign-in the app checks for a `profile.json`, and a pubky with none goes through the profile,
  tags of interest and follow steps, then Home with the welcome.

**Reading (Nexus, local-first with a TTL cache)**

- Home feed with the web's filters (reach, sort, content kind), infinite scroll, pull to refresh, and the user's
  saved custom feeds as tabs (read from the homeserver `feeds/` directory).
- Posts: rich text with links, hashtags and mentions routed in-app; link previews; images, video, audio and file
  attachments, laid out like the web's, with pictures opening full screen to swipe through and zoom; articles (`kind: long`) with a markdown body; collections with their member posts; reposts with the
  embedded original; replies.
- Profiles for everyone (the signed-in user's included): overview with "Tagged as" and links, posts, replies,
  followers, following, friends, tagged, collections, and notifications on your own profile with an unread badge
  that clears on the web too (`last_read` on the homeserver).
- Hot (tags, active users, trending posts with reach and timeframe filters), Search (full text, or multi-tag with
  chips), Collections (bookmarks, yours, followed, discover), tag feeds.
- Settings to the web's layout: account, notification and privacy toggles, muted users, FAQ, legal.
- Posts, collections and profile pictures the Pubky moderation account tagged `nudity` are blurred while Settings ▸
  Privacy's blur setting is on; a tap shows them for the session.

**Writing (homeserver: JSON through `pubky-core-ffi`, file bytes through the app's own URLSession upload)**

- Compose posts and replies: the Home "+" button, the reply pill on any post and the reply bar on a post's detail
  open one composer sheet. Text up to 2000 characters (typing past it is allowed, Post is not), `@` mention
  autocomplete that writes `pubky<id>` like the web, up to five tags plus the hashtags in the text, and the post
  kind (short, link, video, or image for a post with photos and no link) inferred like the web. The homeserver has
  to accept the post before it shows up; a failure keeps the text and Post retries the same object.
- Photos on posts, replies and reposts: up to 10 from the photo picker (HEIC arrives as JPEG). Each is re-encoded
  without its metadata before it is uploaded: a PNG, or a picture with transparency, as PNG, anything else as JPEG,
  to at most 2048 px on its longest edge and 5 MiB (smaller edges and lower JPEG qualities are tried until it fits).
  Originals over 20 MiB are refused, and GIFs are uploaded unchanged (at most 5 MiB), as on the web. The post shows
  its pictures at once, from the files that were uploaded, while Nexus catches up.
- Video, audio and files on posts, replies and reposts: the composer's Add image button becomes a menu, Photo Library
  (photos and videos) and Choose File, as the web's file input is in iPhone Safari, without its Take Photo or Video
  (the app has no camera). The types are the web's list without SVG and the generic binary and form types (MP4 and
  MPEG video, MP3 and WAV audio, PDF, ZIP, JSON, JavaScript, CSS, HTML, plain text, XML, and images); a `.mov`, M4A or
  Markdown file is refused as on the web. At most 20 MB for an
  image and 100 MB for anything else, the web's copy for each refusal, and a file the web would refuse is refused when
  it is picked if its type or size already rules it out. A video from Photos is converted to an MP4 without
  re-encoding it and without its location; an image from Files is re-encoded like a photo, and other files from Files
  are uploaded as they are, under their own names. A video or audio file you just posted plays from the uploaded file
  while Nexus catches up; a document opens from the CDN.
- Repost and quote: the repost pill on any post opens the same composer with the post shown under an optional
  comment, like the web's repost dialog. Without text it is a plain repost (tags then go on the original), with text
  a quote. On your own plain repost the card opens the original and the tags, reply and repost act on it, as on the
  web, and the original's repost count goes up at once.
- Articles, from the Add article button of a new post's composer: a title, a markdown body, a cover and a preview; no
  inline images yet.
- A composer draft that survives an app kill: saved when the app leaves the foreground, reopened at the next launch.
- Edit profile, from your profile (Edit profile, Add Link) and Settings ▸ Account: name, bio, up to five links and
  the avatar, which is picked, cropped to a square and uploaded like a photo. A save sends only what you changed,
  merged into the `profile.json` your homeserver has, so a status or anything else set on another client stays. The
  saved profile shows everywhere at once.
- A status from your profile: the web's eight statuses or a custom one, with the keyboard's own emoji. Only `status`
  changes in your `profile.json`, merged into the copy your homeserver has. Every profile shows a status the way the
  web reads it ("🕓 Away" for `away`).
- Delete Account, from Settings ▸ Account: asks first, then deletes every file of the app on your homeserver in the
  web's order with `profile.json` last (tags before posts, replies before their parents), shows the web's progress, and
  signs out. The homeserver account and your key stay, as on the web.
- Your new post, reply or repost appears at once in the feed, on your profile and in its thread while Nexus catches
  up, with a "Post published" (or "Reply published", "Reposted") banner that opens it, or a plain repost's original.
- The "More" menu of a post: copy its link, copy its text (not for articles and collections, whose content is
  JSON) and, on your own posts, edit (the text, or an article's title and body) and delete. Deleting asks first and
  is optimistic: the post is gone at once (or turns into a "deleted by its author" placeholder when replies, reposts
  or tags still point at it, as Nexus keeps it), the parent's reply count drops, and a refused delete is undone with
  a notice. A post that is gone takes its files with it, as on the web (a placeholder keeps them).
- Report somebody else's post from its More menu, with the web's nine reasons and a reason of up to 1000 characters;
  Copyright Infringement opens the web's form. Send feedback from Settings ▸ FAQ or the drawer's Feedback card. Both go
  to pubky.app's support routes.
- Bookmarks: a post's save pill opens the web's "Save post" sheet, whose first row is Bookmarks; following a
  collection, from its page, is bookmarking it.
- Saved feeds: Create Feed on Home's tab bar and the pencil on the selected feed open the web's feed form (a name, up
  to five tags, reach, sort, layout and content); Edit Feed also deletes the feed.
- Collections: New Collection on the Collections screen (a name, a description, a layout and a background image); in
  the Save post sheet, adding the post to one of your collections or removing it, or making a new one holding it; and
  Delete on your own collection's page.
- Follow / unfollow, tag / untag posts and profiles, mute / unmute.
- Settings sync: `settings.json` and `mutes/` mirror the web's format and conflict rule, so preferences and mutes
  follow the account across devices.

Follows, tags, mutes, settings and deletes are optimistic, rolled back with a notice if the homeserver refuses.
Posts and replies are shown once the homeserver accepted them. Either way the affected Nexus caches are invalidated
because Nexus indexes the homeserver with a lag.

Deleted posts that Nexus keeps show the placeholder on cards, in the detail and in repost previews. Post cards are
buttons for VoiceOver, Switch Control and Full Keyboard Access; links, hashtags, tag chips, action pills and the
menu on them stay separate controls.

**Not yet**: push notifications.

## Requirements

- Xcode 26.6 with the iOS 26.5 platform installed (simulator runtime and device support).
- iOS 17.0 or later on the device / simulator.
- [Pubky Ring](https://pubkyring.app/) v2.0 or later for the end-to-end sign-in, the first release that shares its
  pubkys through the keychain; with an older Ring the sign-in screen lists nothing. A physical iPhone, or a simulator
  with a Ring Release build installed on it (not yet verified). Every screen also runs through debug fixtures.
- For that sign-in, a build signed by team `KYH47R284B`, Ring's team, and Ring signed by the same team. Ring
  hard-codes its keychain access group `KYH47R284B.pubky.shared`, so a build of any other team (a Personal Team
  included) cannot read it and shows the empty card. Set `DEVELOPMENT_TEAM` in `Config/Local.xcconfig` or pass it to
  `xcodebuild`, and never check this with `CODE_SIGNING_ALLOWED=NO`, which embeds no entitlements.
- [XcodeGen](https://github.com/yonaskolb/XcodeGen) only if you change `project.yml` (`brew install xcodegen`).
- Rust via [rustup](https://rustup.rs) to build `PubkyAppSpecsKit` (`bootstrap.sh` adds the iOS targets).
- Node only if you add Lucide icons (`scripts/import-lucide-icons.mjs` reads them from a `lucide-react` install,
  e.g. the web app's `node_modules`).

## Clean checkout, in this order

```sh
git clone https://github.com/pubky/pubky-mobile-app-ios.git && cd pubky-mobile-app-ios
scripts/bootstrap.sh                 # fetch + verify the pinned SDK artifacts (~125 MB), then build the specs kit
cp Config/Local.xcconfig.example Config/Local.xcconfig   # then set DEVELOPMENT_TEAM (device builds, Ring's keychain)
open PubkyApp.xcodeproj
```

Crash reporting and Pubky Pulse analytics are on in Release builds only: the Sentry DSN and the Pulse client key are
public, write-only credentials committed in `Config/Shared.xcconfig`. Debug builds report to neither unless
`Config/Local.xcconfig` sets `SENTRY_DSN` or `PULSE_CLIENT_KEY`, and unit test runs and the debug fixtures UI tests
launch never do. Pulse also only runs once the user accepts its consent prompt. On the Mac that archives for
TestFlight, set up the dSYM upload once so crash reports are readable:
`brew install getsentry/tools/sentry-cli && sentry-cli login` (see `scripts/upload-dsyms-to-sentry.sh`).

`scripts/bootstrap.sh` downloads `bindings/ios` from `pubky/pubky-core-ffi` at the revision in `Dependencies.lock`,
places it under the git-ignored `Packages/PubkyCoreKit/Vendor/`, and refuses to continue if any SHA-256 differs.
Until it has run, the `PubkyCoreKit` package cannot resolve and the project does not build. With a local checkout of
the FFI repo you can skip the network: `scripts/bootstrap.sh --from-local ../pubky-core-ffi`.

The second package, `PubkyAppSpecsKit` (write-object builders and URI helpers from the `pubky-app-specs` crate), is
built by the same `bootstrap.sh` run from `rust/pubky-app-specs-ffi/` and vendored into the ignored
`Packages/PubkyAppSpecsKit/Vendor/`. That step needs Rust and takes a couple of minutes the first time.
`SKIP_SPECS_KIT=1 scripts/bootstrap.sh` skips it. The framework is deliberately **dynamic** and built with the same
UniFFI version as pubky-core-ffi (0.25.3); see `docs/architecture.md` for why. To add a builder, add a
`#[uniffi::export]` function to `rust/pubky-app-specs-ffi/src/lib.rs` and run `rust/pubky-app-specs-ffi/build_ios.sh`.
To track a new `pubky-app-specs` release, bump the version in its `Cargo.toml` and rerun.

## Build and test

```sh
# App + unit tests + UI tests on a simulator (offline: fake SDK, Keychain and Nexus)
xcodebuild -project PubkyApp.xcodeproj -scheme PubkyApp \
  -destination 'platform=iOS Simulator,name=iPhone 17 Pro' test

# UniFFI contract smoke test inside the SDK package
xcodebuild -project PubkyApp.xcodeproj -scheme PubkyCoreKitContract \
  -destination 'platform=iOS Simulator,name=iPhone 17 Pro' test

# Live contract checks: read-only calls to the real Nexus and homeserver for a public account, and
# to pubky.app (its moderation config and support routes, never a POST).
# Not part of the PubkyApp scheme; run by hand before a device build. They check what the fakes
# cannot: response shapes decode without drops, server limits match NexusPolicy, paging cursors
# behave, notification types are all known. Override the account with PUBKY_LIVE_ACCOUNT.
xcodebuild -project PubkyApp.xcodeproj -scheme PubkyAppLive \
  -destination 'platform=iOS Simulator,name=iPhone 17 Pro' test

# Device build of the app and its tests (does not run them)
xcodebuild -project PubkyApp.xcodeproj -scheme PubkyApp \
  -destination 'generic/platform=iOS' build-for-testing
```

Debug builds accept `-uiFixture <signedOut|waiting|finishingPrevious|error|restoring|authenticated|restored>` as a
launch argument to select a scripted journey with fake SDK, Keychain and Nexus (`PubkyApp/Debug/`); release builds
contain no fixture path. The XCUITests in `PubkyAppUITests` use these fixtures. `restored` is the everyday one: a
signed-in account with a small feed, a profile, notifications, two custom feeds and working (fake) writes.
`-uiFailPostWrites <n>` makes the first n post, reply or repost writes fail (deletes included) with a 503 before
writes succeed again, for retry journeys, and `-uiFailProfileWrites <n>` does the same for `profile.json` (an Edit
profile save, a status, or the last DELETE of an account deletion). `-uiDeletionFixtures` adds the posts the deleting
journeys need to the feed: two of the account's own, a tombstone with a reply under it, and a repost of that
tombstone. `-uiAttachSampleImage` opens every composer with one photo attached (a JPEG drawn at launch),
`-uiAttachSampleFiles` with a video (as if from Photos), a WAV and a PDF (as if from Files), and
`-uiAvatarSampleImage` makes Edit profile's avatar pick take that picture cropped to its centre, since UI tests can
drive neither the system pickers nor the crop screen; `-uiArticleSampleCover` makes an article's Add image attach that
picture as it is instead of opening the photo picker. `-uiEditFixtures` adds a short post and an article of the
account's own to the top of the feed, for the editing journeys. `-uiKeepDrafts` keeps the composer's saved draft
across a launch (any other fixture launch starts with none), so a journey can kill the app and see the draft come
back. `-uiNewAccount` with `authenticated` or `restored` makes the account one that Pubky Ring has just signed up: no
`profile.json` on the homeserver and unknown to Nexus, so signing in starts the onboarding.
`-uiSmsInfo <geoblocked|unavailable>` and `-uiFailSmsSend <blocked|rateLimited>` make the fake Homegate (the phone step of
"New here?") refuse; it is always the fake in a fixture run, so no fixture run sends an SMS, and it takes the code
`123456`. `-uiKeepInvite` keeps the invite code the phone step handed out across a launch (any other fixture launch starts
with none), so a journey can kill the app and see Install come back. `-uiRingWithoutPubky` with `authenticated` makes the
fake Ring one that holds no pubky: it approves only a sign-up link and drops a sign-in link with no callback, as Ring
does, so a sign-up that sends the wrong link stays on the waiting screen.
`-uiRingKeys default` makes the fake Ring share two pubkys through the keychain: the fixture account, whom the fake
Nexus knows as "Satoshi", and a pubky that Nexus does not know and that has no homeserver, whose card shows the bare
key. With `authenticated`, a tap on the fixture account signs in as it. `-uiRingKeys mismatch` shares the fixture
account with the other pubky's key, which the sign-in refuses. Without it the fake Ring shares nothing and the sign-in
screen shows its empty card. `-uiRingDeepLink` shows the "Sign in with Pubky Ring" button that
`FeatureFlags.ringDeepLinkSignIn` hides, for the journeys of the sign-in that hands Ring a link.
`-uiFailSupportRequests <n>` makes the fake web app refuse the first n reports or feedback messages, and
`-uiModerationFixtures` adds a post and a profile the moderation account flagged, and a repost of that post, to the
feed (`-uiModerationCollection` adds a flagged collection as well). `-uiFailWritesTo <fragment> <n>` fails the first n
writes to URLs containing the fragment (`/bookmarks/`, `/feeds/`), and `-uiCollectionFixtures` adds the account's own
collection "Reading list", holding the feed's first post, to the fake Nexus and the fake homeserver. The fake
homeserver lists what is PUT and forgets what is DELETEd for saved feeds, posts and `profile.json`.

To reproduce a feed issue with real data in the simulator (where Ring cannot sign in), launch with
`-uiFixture restored -uiLiveViewer <pubky>`: the app reads the real Nexus and link-preview proxy as that account,
while writes still go to the fake homeserver, so nothing is published. Add `-uiLiveMutes <pubky,…> <seconds>` to
have those accounts muted, with the mutes arriving after that delay (as they can when signing in). UI tests never
use either; they stay offline.

A Debug build launched with `-stagingNexus` and no `-uiFixture` is live, but reads profiles (the session's and the
sign-in screen's) and the Nexus repository from `https://nexus.staging.pubky.app` (CDN `/static`), for an end-to-end
run with a Ring pubky on the staging homeserver. The onboarding's Nexus ingest then goes to staging too. The web app,
Homegate, the sign-up homeserver and moderation stay production, so use only the sign-in in this mode, not "New here?".
Release builds have no such switch.

## Layout

```
project.yml                 XcodeGen spec; regenerate PubkyApp.xcodeproj with `xcodegen generate`
Config/                     Shared.xcconfig (committed) includes Local.xcconfig (ignored, team id)
scripts/bootstrap.sh        SDK fetch + verification (Dependencies.lock = revision + SHA-256 per artifact), then specs build
scripts/import-lucide-icons.mjs  Adds Lucide icons to Assets.xcassets as template SVGs (Image(.iconName))
scripts/generate-licence-notices.sh  Licence notices: Settings.bundle (Acknowledgements) and THIRD_PARTY_NOTICES.md
scripts/upload-dsyms-to-sentry.sh  Release build phase: uploads dSYMs to Sentry (skips with a warning without a token)
rust/pubky-app-specs-ffi/   UniFFI crate over pubky-app-specs; build_ios.sh produces PubkyAppSpecsKit's framework
Packages/PubkyCoreKit/      Swift 5-mode package wrapping the vendored pubky-core-ffi xcframework and bindings
Packages/PubkyAppSpecsKit/  Swift 5-mode package wrapping the vendored pubky-app-specs dynamic framework
PubkyApp/                   App target (Swift 6 language mode, strict concurrency)
  PubkyApp.entitlements     Keychain access groups: the app's own first, then Pubky Ring's `pubky.shared`
  App/                      @main, AppDependencies (live wiring; fixtures in Debug)
  Configuration/            AppConfiguration (Nexus, CDN, web app and Homegate URLs, the sign-up homeserver), FeatureFlags
  SDK/                      PubkySDKClient over pubky-core-ffi: auth, session, homeserver PUT/DELETE, public reads
  Auth/                     PubkyAuthService, x-callback URL builder, callback validation, deadline clock, SignupLink
  Session/                  SessionStore, KeychainSessionStore, InMemorySessionStore, SharedPubkyKeychain (the
                            pubkys Ring shares, read-only)
  Nexus/                    Models, endpoints, client (lossy arrays), TTL cache, repository, FeedFilter, custom feeds
  Social/                   SocialWriteService: specs object -> PUT/DELETE with the Keychain session
  Media/                    Binary uploads: homeserver resolution, URLSession blob transport with anchored trust,
                            image preparation, the scratch directory, the attachment publish and its rollback
  Compose/                  Composer sheet and model (posts, articles, edits, the saved draft), mentions, post write
                            flow, overlays of just-published and just-edited posts
  Collections/              Collection rules, writes, the viewer's collections overlay, the New Collection flow
  Settings/                 LocalPreferences (web SettingsState shape), homeserver sync of settings.json and mutes
  Support/                  Report post and feedback: the web app's support routes, their sheets and models
  Signup/                   Fair Access's phone step: Homegate, the number rule, the saved invite code, the steps
  Profile/                  Edit profile (form, rules, avatar crop, the profile saved this session), ProfileService
  Onboarding/               A new account's onboarding: profile, tags of interest and follow steps, the welcome
  Legal/                    The Terms of Service and Privacy Policy: their pubky.app pages, the in-app browser sheet
  Model/                    Observable models: session state machine, Ring's pubkys, feeds, profile tabs, hot, search,
                            notifications, follows, tags, custom feeds, deleted posts, moderation
  DesignSystem/             Figma tokens: fonts, spacing, button styles, tag colours (web hash)
  Views/                    SwiftUI screens; Components/ holds cards, chips, editors, drawers
  Resources/                Asset catalogue (base/* colours, Lucide icons, logo), Inter Tight fonts, ISRG roots
  Debug/                    #if DEBUG fakes (SDK, HTTP, Nexus fixtures) and -uiFixture journeys
PubkyAppTests/              Swift Testing unit tests (app-hosted; includes the real-Keychain test)
PubkyAppUITests/            XCUITest journeys over the fixtures
PubkyAppLiveTests/          Live contract checks against Nexus, the homeserver, pubky.app and Homegate (PubkyAppLive scheme)
docs/                       Architecture notes and the device acceptance record
```

## How it maps to the web app

The web app is the reference for behaviour and data: Nexus endpoints and query parameters follow its `*.api.ts`
files, the homeserver paths and JSON follow `pubky-app-specs`, feed filters mirror its `REACH` / `SORT` / `CONTENT`,
notifications reuse its copy, tag colours use the same hash, and settings use its `SettingsState` document and
"newer wins" rule. When in doubt about a behaviour, read the corresponding franky component first.

Design comes from the "Pubky SHADCN" Figma library: colours are the `base/*` variables as named colour sets,
type is Inter Tight at the design's sizes, icons are Lucide (same as the web), spacing is the 4pt scale
(`Spacing`). New icons go through `scripts/import-lucide-icons.mjs` so they stay template images.

See [`docs/architecture.md`](docs/architecture.md) for how sign-in works, why the await is lazy, how two Rust
libraries coexist in one process, and the limitations inherited from the pinned SDK.
[`docs/acceptance.md`](docs/acceptance.md) is the physical-iPhone acceptance record.

## Bumping the SDK pin

1. Edit the `revision` line in `Dependencies.lock` to the new `pubky-core-ffi` commit.
2. `rm -rf Packages/PubkyCoreKit/Vendor && scripts/bootstrap.sh --write-lock` (or `--from-local <checkout> --write-lock`).
3. Run the `PubkyCoreKitContract` scheme tests (UniFFI contract gate) on a simulator and `build-for-testing` for a
   device.
4. Re-verify the revalidation error strings in `RevalidationFailure` against the new `src/lib.rs`
   (`revalidate_session`), the `get_homeserver` / `resolve_https` strings in `HomeserverStorageResolver`, the
   `"Server responded with an error: "` marker in `FFIHTTPStatus`, the response shape
   `[error.to_string(), payload]` in `src/utils.rs`, and that `start_cookie_auth_flow` still returns
   `pubkyauth://signin?caps=…&relay=…&secret=…` (`SignupLink` rewrites it into a sign-up link and refuses any other
   shape); run `PubkyCoreKitContractTests`, which parse the rewritten link with the real parser.
5. If the UniFFI version changed, match it in `rust/pubky-app-specs-ffi/Cargo.toml` and rebuild the specs kit.
6. Run `scripts/generate-licence-notices.sh` for the new crate graph's notices, then commit them with `Dependencies.lock`.

## License

Application code: see the repository license. Third-party code and assets (the Rust crates of both kits, the Swift
packages, Lucide, Inter Tight): see `THIRD_PARTY_NOTICES.md`, shown in the app under iOS Settings > Pubky >
Acknowledgements. After changing a pin, regenerate both with `scripts/generate-licence-notices.sh`
(needs `cargo install --locked cargo-about --features cli` and `brew install licenseplist`).
