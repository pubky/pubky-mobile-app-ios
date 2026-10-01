# Pubky App iOS

Native SwiftUI iPhone app for [Pubky](https://pubky.app), built to reach feature parity with the web app
([`pubky/franky`](https://github.com/pubky/franky)) while reusing its data model and design system. It signs in
with [Pubky Ring](https://pubkyring.app/), reads the social graph from Nexus, and writes to the user's homeserver
through the pinned, unmodified [`pubky-core-ffi`](https://github.com/pubky/pubky-core-ffi) with objects built by
[`pubky-app-specs`](https://github.com/pubky/pubky-app-specs).

## What works today

**Reading (Nexus, local-first with a TTL cache)**

- Home feed with the web's filters (reach, sort, content kind), infinite scroll, pull to refresh, and the user's
  saved custom feeds as tabs (read from the homeserver `feeds/` directory; read-only).
- Posts: rich text with links, hashtags and mentions routed in-app; link previews; images, video, audio and file
  attachments; articles (`kind: long`) with a markdown body; collections with their member posts; reposts with the
  embedded original; replies.
- Profiles for everyone (the signed-in user's included): overview with "Tagged as" and links, posts, replies,
  followers, following, friends, tagged, collections, and notifications on your own profile with an unread badge.
- Hot (tags, active users, trending posts with reach and timeframe filters), Search (full text, or multi-tag with
  chips), Collections (bookmarks, yours, followed, discover), tag feeds.
- Settings to the web's layout: account, notification and privacy toggles, muted users, FAQ, legal.

**Writing (homeserver, through `pubky-app-specs` + `pubky-core-ffi`)**

- Compose posts and replies: the Home "+" button, the reply pill on any post and the reply bar on a post's detail
  open one composer sheet. Text up to 2000 characters (typing past it is allowed, Post is not), `@` mention
  autocomplete that writes `pubky<id>` like the web, up to five tags plus the hashtags in the text, and the post
  kind (short, link, video) inferred like the web. The homeserver has to accept the post before it shows up; a
  failure keeps the text and Post retries the same object.
- Repost and quote: the repost pill on any post opens the same composer with the post shown under an optional
  comment, like the web's repost dialog. Without text it is a plain repost (tags then go on the original), with text
  a quote. A plain repost's pill reposts its original.
- Your new post or reply appears at once in the feed, on your profile and in its thread while Nexus catches up,
  with a "Post published" banner that opens it.
- The "More" menu of a post: copy its link, copy its text (not for articles and collections, whose content is
  JSON) and, on your own posts, delete. Deleting asks first and is optimistic: the post is gone at once (or turns
  into a "deleted by its author" placeholder when replies, reposts or tags still point at it, as Nexus keeps it),
  the parent's reply count drops, and a refused delete is undone with a notice.
- Follow / unfollow, tag / untag posts and profiles, mute / unmute.
- Settings sync: `settings.json` and `mutes/` mirror the web's format and conflict rule, so preferences and mutes
  follow the account across devices.

Follows, tags, mutes, settings and deletes are optimistic, rolled back with a notice if the homeserver refuses.
Posts and replies are shown once the homeserver accepted them. Either way the affected Nexus caches are invalidated
because Nexus indexes the homeserver with a lag.

Deleted posts that Nexus keeps show the placeholder on cards, in the detail and in repost previews. Post cards are
buttons for VoiceOver, Switch Control and Full Keyboard Access; links, hashtags, tag chips, action pills and the
menu on them stay separate controls.

**Not yet**: editing posts, deleting collections and the files of a deleted post, attachments
and media upload, articles, drafts that survive an app kill, bookmarks, editing the profile, creating feeds and
collections, push notifications.

## Requirements

- Xcode 26.6 with the iOS 26.5 platform installed (simulator runtime and device support).
- iOS 17.0 or later on the device / simulator.
- A physical iPhone with [Pubky Ring](https://pubkyring.app/) installed for the end-to-end sign-in; the simulator
  can build and run every screen through debug fixtures but cannot open Ring.
- [XcodeGen](https://github.com/yonaskolb/XcodeGen) only if you change `project.yml` (`brew install xcodegen`).
- Rust via [rustup](https://rustup.rs) to build `PubkyAppSpecsKit` (`bootstrap.sh` adds the iOS targets).
- Node only if you add Lucide icons (`scripts/import-lucide-icons.mjs` reads them from a `lucide-react` install,
  e.g. the web app's `node_modules`).

## Clean checkout, in this order

```sh
git clone https://github.com/pubky/pubky-mobile-app-ios.git && cd pubky-mobile-app-ios
scripts/bootstrap.sh                 # fetch + verify the pinned SDK artifacts (~125 MB), then build the specs kit
cp Config/Local.xcconfig.example Config/Local.xcconfig   # then set DEVELOPMENT_TEAM (device builds only)
open PubkyApp.xcodeproj
```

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

# Live contract checks: read-only calls to the real Nexus and homeserver for a public account.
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
`-uiFailPostWrites <n>` makes the first n post or reply writes fail (deletes included) with a 503 before writes
succeed again, for retry journeys. `-uiDeletionFixtures` adds the posts the deleting journeys need to the feed: two
of the account's own, a tombstone with a reply under it, and a repost of that tombstone.

To reproduce a feed issue with real data in the simulator (where Ring cannot sign in), launch with
`-uiFixture restored -uiLiveViewer <pubky>`: the app reads the real Nexus and link-preview proxy as that account,
while writes still go to the fake homeserver, so nothing is published. Add `-uiLiveMutes <pubky,…> <seconds>` to
have those accounts muted, with the mutes arriving after that delay (as they can when signing in). UI tests never
use either; they stay offline.

## Layout

```
project.yml                 XcodeGen spec; regenerate PubkyApp.xcodeproj with `xcodegen generate`
Config/                     Shared.xcconfig (committed) includes Local.xcconfig (ignored, team id)
scripts/bootstrap.sh        SDK fetch + verification (Dependencies.lock = revision + SHA-256 per artifact), then specs build
scripts/import-lucide-icons.mjs  Adds Lucide icons to Assets.xcassets as template SVGs (Image(.iconName))
rust/pubky-app-specs-ffi/   UniFFI crate over pubky-app-specs; build_ios.sh produces PubkyAppSpecsKit's framework
Packages/PubkyCoreKit/      Swift 5-mode package wrapping the vendored pubky-core-ffi xcframework and bindings
Packages/PubkyAppSpecsKit/  Swift 5-mode package wrapping the vendored pubky-app-specs dynamic framework
PubkyApp/                   App target (Swift 6 language mode, strict concurrency)
  App/                      @main, AppDependencies (live wiring; fixtures in Debug)
  SDK/                      PubkySDKClient over pubky-core-ffi: auth, session, homeserver PUT/DELETE, public reads
  Auth/                     PubkyAuthService, x-callback URL builder, callback validation, deadline clock
  Session/                  SessionStore, KeychainSessionStore, InMemorySessionStore
  Nexus/                    Models, endpoints, client (lossy arrays), TTL cache, repository, FeedFilter, custom feeds
  Social/                   SocialWriteService: specs object -> PUT/DELETE with the Keychain session
  Compose/                  Composer sheet and model, mentions, post write flow, overlay of just-published posts
  Settings/                 LocalPreferences (web SettingsState shape), homeserver sync of settings.json and mutes
  Profile/                  ProfileService (Nexus details + avatar URL for the signed-in user)
  Model/                    Observable models: session state machine, feeds, profile tabs, hot, search,
                            notifications, follows, tags, custom feeds, deleted posts
  DesignSystem/             Figma tokens: fonts, spacing, button styles, tag colours (web hash)
  Views/                    SwiftUI screens; Components/ holds cards, chips, editors, drawers
  Resources/                Asset catalogue (base/* colours, Lucide icons, logo), Inter Tight fonts
  Debug/                    #if DEBUG fakes (SDK, HTTP, Nexus fixtures) and -uiFixture journeys
PubkyAppTests/              Swift Testing unit tests (app-hosted; includes the real-Keychain test)
PubkyAppUITests/            XCUITest journeys over the fixtures
PubkyAppLiveTests/          Live contract checks against Nexus and the homeserver (PubkyAppLive scheme)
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
   (`revalidate_session`), and the response shape `[error.to_string(), payload]` in `src/utils.rs`.
5. If the UniFFI version changed, match it in `rust/pubky-app-specs-ffi/Cargo.toml` and rebuild the specs kit.
6. Update `THIRD_PARTY_NOTICES.md` if the upstream license changed, then commit `Dependencies.lock`.

## License

Application code: see the repository license. Vendored SDK artifacts and the TOCropViewController Swift package: see
`THIRD_PARTY_NOTICES.md`.
