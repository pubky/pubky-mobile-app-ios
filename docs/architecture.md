# Architecture

## Layers

```
SwiftUI views ──▶ AppSessionModel (@MainActor, @Observable)
                     ├──▶ PubkyAuthService ──▶ SessionStore (KeychainSessionStore)
                     │          └──────────▶ PubkySDKClient (LivePubkySDKClient) ──▶ PubkyCoreKit (uniffi bindings)
                     └──▶ ProfileService ──▶ HTTPClient (URLSession) ──▶ Nexus
```

- **Views** render `AppSessionState` and call model methods. No IO.
- **AppSessionModel** owns the state machine `launching | signedOut | starting | waitingForRing | finishingPrevious |
  restoring | restoreFailed | unsupportedSession | authenticated`. Every transition happens on the main actor.
- **PubkyAuthService** owns attempts, the lazy await, restore, persist-before-publish and sign-out.
- **PubkySDKClient** is the only place that touches the generated bindings. It returns the SDK's raw
  `[flag, payload]` arrays; **SDKResponseDecoder** turns them into `Session`, `URL` or `SDKFailure`.
- **SessionStore** persists `{ schema: 1, strategy: "cookie", pubky, sessionSecret }` in the Keychain
  (`kSecAttrAccessibleWhenUnlockedThisDeviceOnly`).
- **ProfileService** reads `GET {nexus}/v0/user/{pubky}/details` and builds `{cdn}/avatar/{pubky}?v={indexed_at}`
  only when `image` is non-null.

Everything is constructor-injected (`AppDependencies.live()`); tests and `-uiFixture` journeys swap in the fakes
under `PubkyApp/Debug/` (compiled only in Debug).

## Facts about the pinned SDK the design depends on

pubky-core-ffi `74fea507`, `pubky` 0.10.0:

- Responses are `[error.to_string(), payload]`; `"true"` at index 0 means **error**.
- Session JSON keys are snake_case: `pubky` (z32), `capabilities`, `session_secret`.
- `startCookieAuthFlow` stores the flow in a process-wide slot and **spawns the relay poller immediately**.
  `awaitCookieAuthApproval` takes the flow and blocks the calling thread until approval or three consecutive relay
  transport failures (a 408 long-poll timeout is normal and resets the counter). There is no timeout and no cancel.
- Storing a new flow drops the previous un-awaited flow, whose `Drop` aborts its poller.
- The inbox relay (`https://httprelay.pubky.app/inbox`, the SDK default) keeps a delivered token for about five
  minutes.
- `revalidateSession` failure strings, exact: `Session is no longer valid (expired or invalidated)`,
  `Failed to import session: …`, `Failed to revalidate session: …`.
- The generated Swift wraps every call in `try!`; a Rust panic is a `fatalError`. Nothing catches it.
- `uniffiEnsureInitialized()` runs on the first call and `fatalError`s on a contract mismatch; the
  `PubkyCoreKit` test target calls `parseDeepLink` to trigger it deliberately.
- `PubkyCookieAuthFlow` is `#[deprecated]` upstream in favour of the grant flow. This app uses the cookie flow on
  purpose, like the web app; the grant migration is out of scope.

## Execution lanes

Every FFI call runs on a `Thread`, never on the main actor or the cooperative pool:

- **General lane** (`SerialLane`): one thread, FIFO, for the auth calls: `startCookieAuthFlow`, `revalidateSession`,
  `signOut`. Nothing else runs here.
- **Homeserver lane** (`SerialLane`): one thread, FIFO, for the data calls: `putWithSession`, `deleteWithSession`,
  `listPublic`, `getPublic`, and the PKARR resolution calls `getHomeserver` and `resolveHttps` (where uploads go).
  Each is PKARR resolution, plus a homeserver round trip for the data calls, with no app-side timeout, and a screen
  can queue many (the custom feeds are one `list` and N `get`s, settings sync a few more), so they must not sit in
  front of a sign-in or a sign-out.
- **Detached workers** (`DetachedBlockingWorker`): one throwaway thread per `awaitCookieAuthApproval`.

Concurrent `block_on` calls on the FFI's multi-thread Tokio runtime are supported, so a blocked await never delays
restore, sign-out or late-session revocation, and a slow homeserver never delays a sign-in.

A job cannot be cancelled once it is queued (nor once it runs), so loops that make many homeserver calls check
`Task.isCancelled` between them: `CustomFeedsRepository.fetch` and `PreferencesModel.syncFromHomeserver`. Signing out
removes `MainView`, which cancels the tasks it started; a loop stops before its next call, writes nothing to the
cache, and reports nothing (cancellation is not a failure). The call already queued or running still completes.

## Sign-in: lazy await

```
signIn ─▶ startCookieAuthFlow (general lane) ─▶ append x-callbacks ─▶ open Ring
                                                                        │
              x-success(attempt) ─────────┐                             │  x-cancel / x-error / Cancel /
              scene active (manual return)┴─▶ awaitCookieAuthApproval   │  Ring 60 s auto-deny / 5 min deadline
                                              (detached worker)         └─▶ invalidate attempt id, back to signedOut
                                                    │
                       session ─▶ persist to Keychain ─▶ authenticated ─▶ load profile
```

`awaitCookieAuthApproval` is **not** called after start. It is called only when there is evidence of approval:

1. a valid `x-success` callback for the live attempt, or
2. the scene becomes active while the attempt is live and not yet awaited (manual return from Ring).

Because the token is already sitting in the relay inbox at that point, the await returns after one relay GET plus
the homeserver exchange. Cancel, `x-cancel`, `x-error`, Ring's 60-second auto-deny and the deadline all just
invalidate the attempt id; nothing is blocked, and the next `startCookieAuthFlow` replaces the stored flow so the old
poller dies.

Rules:

- One live attempt at a time; duplicate starts are refused. This is what prevents a start from racing an await for
  the SDK's single stored flow.
- Callbacks only navigate or cancel. **Only the SDK approval establishes identity.** `errorCode` (`AUTH_FAILED`,
  `AUTH_ERROR`) maps to static copy; `errorMessage` is never rendered.
- The deadline is measured with `ContinuousClock`, so time spent suspended counts.
- Persist before publish: the Keychain record is written before the model becomes `authenticated`; if the write
  fails the fresh session is revoked and an error is shown.
- A late result for an invalidated attempt is discarded, never persisted or logged, and its session is revoked
  best-effort on the general lane.

### x-callback encoding

The SDK's own `XCallbackParams::append_to_url` uses `encodeURIComponent` semantics: unreserved plus `-_.!~*'()`
pass through, a space is `%20` (never `+`), everything else is percent-encoded. Ring decodes each value exactly once.
`URLComponents` does not produce this encoding, so `XCallbackURLBuilder` assembles the query by hand and emits keys in
the SDK's order (`x-source`, `x-success`, `x-error`, `x-cancel`). Callback URLs carry exactly one query parameter
(`attempt=<uuid>`) and no `&`, so they survive Ring's repeated whole-URL decoding and Ring's own `appendParams` on
the error callback.

## The accepted limitation: blocked workers

The only way to reach a permanently blocked worker is: return to the app manually **without** having approved (which
starts the await), then cancel. That worker stays blocked in Rust while the relay is healthy. `PubkyAuthService`
counts such abandoned workers; when `AuthPolicy.maxBlockedAwaits` (3) are outstanding, `canStartAttempt` is false and
the model shows `finishingPrevious`, whose copy says that quitting and reopening the app is how to start a new
sign-in. The state releases by itself if a worker returns (relay failure or late approval).

Never spawn extra workers to bypass the cap, and never claim `Task.cancel()` cancels Rust work.

## Session restore

Launch → record present → `restoring` (not the signed-out screen; `revalidateSession` does PKARR resolution plus a
homeserver round trip) → compare returned `pubky` with the stored one.

- `Session is no longer valid (expired or invalidated)` → clear, signed out.
- `Failed to import session: …`, `Failed to revalidate session: …`, anything unknown → keep credentials,
  `restoreFailed` with Retry and Sign Out.
- Identity mismatch → clear, signed out.
- `errSecInteractionNotAllowed` → stay in `restoring`, retry on the next scene activation.
- Unsupported `schema`/`strategy` → `unsupportedSession` with Sign Out only; never overwritten.

Sign-out clears the Keychain and UI first and revokes remotely afterwards; the network never blocks local sign-out.

## Nexus read side

Nexus is a public, unauthenticated JSON API, so the read side needs no FFI at all (`PubkyApp/Nexus/`):

- `NexusModels`: `Codable` mirrors of the web app's `nexus.types.ts` with explicit snake_case keys. `NexusFileDetails.urls`
  accepts both the JSON-string and object encodings Nexus has shipped.
- `NexusEndpoints`: URL builders for streams (`v0/stream/posts` with `PostStreamQuery`), post view, user details,
  `bootstrap`, the `by_ids` batch endpoints and the CDN (`avatar/{pubky}?v=`, `files/{owner}/{id}/{variant}`).
- `NexusClient`: typed GET/POST over `HTTPClient` with `NexusError` (`network`, `notFound`, `badStatus`, `decoding`).
- `NexusCache`: actor-backed TTL cache (memory + JSON files in Caches). `localFirst(key, ttl)` answers
  `fresh | stale | miss`; a fresh hit is never refreshed, a stale hit is shown while the refresh runs. TTLs mirror the
  web runtime defaults (`NexusPolicy`: posts and streams 5 min, users 10 min).
- `NexusRepository`: local-first reads that hydrate posts with author details (cached per user, otherwise one
  `users/by_ids` call) and attachment metadata (one `files/by_ids` call). A cold following feed is filled from
  `v0/bootstrap/{pubky}`, which returns posts, authors and files in one round trip. Older pages use `end=<oldest indexed_at>`
  and are deduplicated by composite id.
  Only a short page from Nexus ends a list (posts, users, notifications). A failed request keeps it pageable (the next
  row that asks asks again, and post lists, search tag posts, user lists and notifications show a "Try again" row) and so does a full page that repeats what is listed; offset paging
  (popularity feeds, user lists) skips by what Nexus has returned, repeats included, and a filtered notifications list
  that pages on by itself stops on a page that brought nothing new instead of asking for it forever.

Models (`HomeTimelineModel`, `PostDetailModel`) own phase/refresh/paging state; views (`MainView` → `HomeTimelineView`,
`PostDetailView`, `PostCardView`) render design tokens only.

## Links in posts

Author-written links are untrusted (`PostContentParser`, `ExternalLinks.swift`). Only `http`/`https` URLs and links that
resolve to a Pubky screen (`pubky.app` URLs, `pubky://` URIs) are tappable; every other scheme (`pubkyauth:`, `tel:`,
`mailto:`, other apps' deep links, schemeless targets) renders as plain text, and an article link shows its raw
destination after the text. An article link whose text looks like a different address (`[paypal.com](https://evil.example)`)
gets the real host appended in muted text. Behind the parsers, the app-wide `openURL` action (`ExternalLinkPolicy`)
discards anything but web links, which ask "Leave Pubky?" with the full URL when the privacy setting is on, and the app's
own `pubkyapp://` routes.

Link previews (`PubkyApp/LinkPreview/`, `LinkPreviewView`) go through the web app's first-party proxy,
`GET https://pubky.app/api/og-metadata?url=<encodeURIComponent(url)>`, like the web's `useOgMetadata`, so the device never
fetches the linked page and its author learns nothing about the reader. Results are cached in memory (200 links, one hour;
failures one minute); any failure shows the compact host link, never a direct fetch. The card is a SwiftUI `Button` over
the environment `openURL`. The page image loads directly from its host, as the web's `<img src>` does; audio and video
links are not fetched (the web plays them inline) and YouTube/Vimeo get the same card instead of the web's inline player.

## Write side: pubky-app-specs as a second package

Writes need two things: the object to PUT (validated JSON, id, homeserver path) and the transport. The transport is
pubky-core-ffi's `putWithSession` / `deleteWithSession`, exposed through `PubkySDKClient`. The objects come from
`pubky-app-specs`, wrapped by UniFFI in `Packages/PubkyAppSpecsKit` (`createFollow`, `createTag`, `createPost`,
`parseUri`, `validationLimitsJson`), so ids and sanitization are byte-identical to the web app (verified against the
npm package in `PubkyAppSpecsKitContractTests`).

Two constraints were found while proving this on device:

- **The specs framework must be a dynamic framework.** Both libraries are Rust; two static libraries would duplicate
  the Rust runtime and the `pubky` crate in one binary. A `cdylib` keeps its runtime private and exports only its
  `uniffi_*` symbols, so it coexists with `PubkyCore`'s static library.
- **Both bindings must use the same UniFFI version** (0.25.3 today). UniFFI 0.29 changed the C `struct RustBuffer`
  layout; two different definitions of that struct in one build fail to compile.

The framework's module is named after the framework (`ffi_module_name = "PubkyAppSpecs"`) so Clang's framework
lookup finds it. The crate lives in `rust/pubky-app-specs-ffi/`; it links the published `pubky-app-specs` crate
(no code is copied), so following a specs release is a version bump plus `bootstrap.sh`.

### Composing

`PostWriteService` (`PubkyApp/Compose/`) is the post flow over `SocialWriteService`:

1. `prepare` builds the object with specs `createPost`: the trimmed text, the kind inferred like the web
   (`ComposeRules.inferKind`: a video URL is `video`, any other link `link`, else `short`) and the parent URI for a
   reply. Ids are timestamps, so this happens once per attempt.
2. `publish` PUTs the JSON at its URL. A failure keeps the `PreparedPost` and tapping Post again re-sends the same
   object (same id, same JSON), so a PUT that landed but whose response was lost is overwritten, not duplicated.
   Any edit to the text or the tags drops it and the next attempt prepares a new one.
3. Only once the post is accepted, one tag PUT per label: the explicit composer tags first, then the hashtags in the
   text, deduplicated case-insensitively and capped at 5 together. A tag that fails does not fail the post; the
   banner says "Posted, but some tags couldn't be added."

Hashtags come from `PostContentParser.hashtagLabels(in:)`, the renderer's own tokenizer, so every tag written has a
visible hashtag behind it and the other way round. Hashtags in inline code are not tags (the parser used to link
them; the web does not). Length is counted as specs counts it, Unicode scalars of the trimmed text (2000 at most),
not `String.count`. Typing past the limit is allowed; Post is disabled.

`ComposerModel` is one composer's state machine (`editing` → `publishing` → `failed` or `published`) and
`ComposerView` renders it as the sheet `MainView` presents from the `\.compose` environment action (entry points
hand it a `ComposeContext`: a new post or a reply to a `TimelinePost`). Mentions follow the web's
`useMentionAutocomplete`: `MentionRules` finds the `@name` or `pubky<id>` pattern ending at the UTF-16 caret,
`MentionSearchModel` debounces 250 ms, searches `by_name` / `by_id`, hydrates through the users batch and drops stale
responses, and a selection writes `pubky<id> ` into the text (the renderer turns it into `@name` afterwards).

**Local overlay.** Nexus indexes the homeserver seconds to minutes late, so `LocalPostsModel` (one per session, in
the environment) keeps what the viewer published as synthesized `TimelinePost`s. Views merge it in: root posts on top
of any recent-first feed that admits them (`rootPosts(for:excluding:)`), replies after the loaded ones in the thread,
`displayedReplyCount` on cards (the larger of Nexus's count and the parent's count when the reply was recorded plus
the local replies, so a reply Nexus already counted is not counted twice). Views call `reconcile(with:)` when their
loaded list changes (never from `body`); an entry is forgotten once a loaded list has its id or after 15 minutes.
The same overlay serves the viewer's own profile: its Replies tab lists their local replies (`postsOnTop` answers for any
list, `rootPosts` is the name the list view calls), and the post and reply counts in its headings are Nexus's plus the
local ones, never counting twice a post Nexus already indexed (the entry keeps the counts of the cached profile from
when it was recorded), less the ones just deleted (`DeletedPostsModel.ownPostCount` / `ownReplyCount`).
Recording drops the affected cache entries. A post detail opened for a post that only exists locally is seeded with
the local copy: a failed refetch keeps it and a failed replies fetch shows "No replies yet."

### Deleting

`SocialWriteService.deletePost(id:)` is one `DELETE pubky://<viewer>/pub/pubky.app/posts/<id>`, sent whatever the post
is linked to, like the web's `PostApplication.commitDelete`: Nexus decides whether the post is dropped or kept with the
content `[DELETED]` because replies, reposts or tags point at it (`isPostLinked`). `DeletedPostsModel` (one per session,
in the environment) is the optimistic layer over that, in the shape of `FollowModel` and `LocalPostsModel`:

- **Prediction.** From the counts the viewer saw: linked posts become a `tombstone` entry (cards show the placeholder),
  the rest a `removed` entry (lists drop it). The overlay is in place before the request starts and is rolled back, with
  the write-error banner, when it fails. Views only ask: `visible(_:)` filters a list, `isDeleted(_:)` says whether a card
  is a tombstone, `replyCount(_:ofPost:)` takes a deleted reply off the parent's count (a tombstoned reply stays in the
  thread and the count). Models call `reconcile(with:)` from `onChange`, never from `body`.
- **Lifetime.** An entry stops applying when a loaded list returns the post as a tombstone (Nexus caught up, whatever
  was predicted) or after 15 minutes, checked when read. A `removed` entry cannot be observed in a list, so it only
  expires; a reply count can read one low between Nexus processing the delete and that expiry.
- **Local copies.** A just-published post that gets deleted is `markDeleted` in `LocalPostsModel`: no longer listed or
  merged into feeds, but kept as the baseline of `displayedReplyCount` so the parent's count stays right whether or not
  Nexus had indexed the reply yet.
- **Caches.** After the homeserver accepts the delete, the post's and its replies' entries, its parent's `post` and
  `replies` for a reply, and every timeline that could list it (`LocalPostsModel.listingKeys`, popularity feeds
  included) are dropped.
- **Search.** Results and the tagged-posts stream of the search screen go through `visible(_:)` like the feeds, so a
  post Nexus still returns for a while is not listed.
- **UI.** The "More" pill is a `Menu` (`PostMenuButton`; `PostMenuActions` holds the rules: copy link, copy text unless
  the post is an article or collection, delete for the viewer's own non-collection posts). Delete asks through a
  `confirmationDialog`; iOS 26 shows it as a popover that leaves out cancel-role buttons, so Cancel is a plain button
  there. `MainView` pops the detail of a post that was just deleted, plays the success haptic and announces "Post
  deleted" to VoiceOver when the homeserver accepts.
- **Left alone.** Attachment files (the web deletes them only "unless shared" by another file, which iOS cannot check
  yet), tags on the post and collections (their cover file is deleted on the web).

### Settings and mutes

`PreferencesModel` keeps the toggles and the mute list on the device and mirrors them the way the web does.
`settings.json` holds the notification and privacy toggles only, with a version and an `updatedAt` stamp: on sign-in
and foreground the newer document wins (a higher version, or the same version with a newer stamp), and a full-document
push carries a remote-only `moderationBot` so it is never erased. Mutes are one object each under `mutes/`, and the web
leaves them out of the document (`SettingsNormalizer.to`), so a mute never touches the stamp: it would make a device
with stale toggles look newer than the one that just changed them, and the next sync would push the stale ones back.
The sync takes the `mutes/` listing as the truth except for the targets the viewer muted or unmuted since it started
reading it, in flight or already written: the listing predates those, and their own write confirms or rolls them back.
Signing out (and launching with no session, or one the homeserver rejected) removes every account's preferences, recent
searches and notification marks from `UserDefaults` (`AccountDefaults` names the keys), next to the Nexus cache: nothing
recorded for an account stays on the device. The next sign-in reads the toggles and mutes from the homeserver again.

### Cards as buttons

A post card is a `Button` (`CardOpenButton`) laid behind its content, so VoiceOver, Switch Control and Full Keyboard
Access see "button" semantics and an activation that opens the post; the author, links, hashtags, tag chips, pills and
the menu are siblings above it, never nested inside it. A tap gesture on the card's content (`tapOpens`) backs it up for
touches on selectable text, which would otherwise never reach the button behind; it stops short of the tag editor and the
pills, so a control that changes the view under the finger (the tag editor's "+") cannot also open the post. The same
applies to collection cards and to the repost preview (which opens the original).

## Later upgrade path

When pubky-core-ffi gains `try_poll_cookie_auth_once` / `cancel_cookie_auth_flow`, only `LivePubkySDKClient`
changes (a poll loop with real cancellation). `PubkyAuthService`, the state machine and the views stay as they are.
