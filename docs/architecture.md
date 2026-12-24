# Architecture

## Layers

```
SwiftUI views ──▶ AppSessionModel (@MainActor, @Observable)
                     ├──▶ PubkyAuthService ──▶ SessionStore (KeychainSessionStore), PendingFlowStore
                     │          ├──────────▶ GrantAuthClient (LiveGrantAuthClient) ──▶ PubkyAppSpecsKit (rust/pubky-app-specs-ffi)
                     │          ├──────────▶ SessionHolder (the one live session)
                     │          └──────────▶ PubkySDKClient (LivePubkySDKClient) ──▶ PubkyAppSpecsKit (public reads)
                     └──▶ ProfileService ──▶ HTTPClient (URLSession) ──▶ Nexus

Writes:  SocialWriteService ──▶ PubkyAppSpecsKit (objects) + SessionHolder (PUT/DELETE, media HEAD and PUT) ──▶ homeserver
         MediaWriteService ──▶ ImagePreparer, SocialWriteService (the file's HEAD and PUT, in the pinned login) ──▶ homeserver
         FeedWriteService, CollectionWriteService ──▶ SocialWriteService (saved feeds; collections, whose cover goes
                                                       through MediaWriteService)
Support: SupportService ──▶ HTTPClient (URLSession) ──▶ pubky.app /api/report, /api/feedback (the web app files them in Chatwoot)
Sign-up: HomegateService ──▶ HTTPClient (URLSession) ──▶ homegate.pubky.app /sms_verification/* (the web's Fair Access)
```

- **Views** render `AppSessionState` and call model methods. No IO.
- **AppSessionModel** owns the state machine `launching | signedOut | starting | waitingForRing | restoring |
  restoreFailed | unsupportedSession | onboarding | authenticated`. Every transition happens on the main actor.
  `waitingForRing` covers both signers (see "Signing in with Bitkit").
- **PubkyAuthService** owns attempts, the pending flow, restore, the cookie migration, persist-before-publish and sign-out.
- **GrantAuthClient** is the only place that touches the crate's auth objects; **SessionHolder** owns the one live session,
  and every authenticated call runs through it (see "Grant sessions").
- **PubkySDKClient** is the boundary for the public reads, which need no session: typed values, or a `PublicReadError`
  whose four fixed cases are all that its callers tell apart (see "Execution").
- **SessionStore** persists `{ schema: 1, strategy: "grant", pubky, sessionSecret }` in the Keychain
  (`kSecAttrAccessibleWhenUnlockedThisDeviceOnly`); a `"cookie"` record is from an older build and is only ever migrated.
- **ProfileService** reads `GET {nexus}/v1/user/{pubky}/details` and builds `{cdn}/avatar/{pubky}?v={indexed_at}`
  only when `image` is non-null.
- **SocialWriteService** builds social v1 objects with `pubky-social-specs` and writes them through the held session,
  all but `settings.json`, the mutes and `last_read.json`, which **PreferencesSyncService** writes under
  `/priv/app.pubky/v1/` and `/priv/social/v1/mutes/`; **MediaWriteService** adds the single-step v1 file uploads under
  `/pub/social/v1/files/{hash}.{ext}` (see "Binary uploads"). Bookmarks, saved feeds and collections add
  their writes as extensions of it in files of their own (`SocialWriteService+Bookmarks`, `+Feeds`, `+Collections`),
  with **FeedWriteService** and **CollectionWriteService** over them.
- **SupportService** posts a report or feedback to the web app's own routes; it is not a homeserver write and holds no
  credential (see "Reports, feedback and moderation").
- **HomegateService** asks Homegate, the web's Fair Access service, whether the phone path is offered here, sends a code
  to a phone number and checks it; it is plain HTTP like `SupportService` and holds no credential (see "Joining through
  Ring").

Everything is constructor-injected (`AppDependencies.live()`); tests and `-uiFixture` journeys swap in the fakes
under `PubkyApp/Debug/` (compiled only in Debug).

## Facts about the SDK the design depends on

`pubky` 0.20.0 (`rust/pubky-app-specs-ffi`, exact pin, with `pubky-testnet` and `pubky-homeserver` at the same version):

- Restoring a grant secret mints a new bearer (`POST /auth/grant/session`), and **each exchange replaces the previous
  bearer for that grant**. A held session refreshes its own bearer before it expires, single-flight. A request whose body
  can be cloned is resent once by the SDK on a 401: under the credential lock it refreshes only if the refused bearer is
  still the current one, else it reuses the newer one. A streamed body cannot be cloned and is never resent by the SDK.
- Saved secrets keep their prefixes (`pubky-grant-credential-v1`/`-v2`; 0.20 adds `-v3`), so records an earlier build
  saved restore unchanged and export back byte for byte. The app's flows never ask for a signed approval (no `af=v1`), so
  every build so far saved `-v1` credentials and bare-grant pending flows. `-v2` and the 0.17.1 pending-flow forms are
  tested anyway, from records built in memory the way 0.17.1 wrote them (`auth::testnet`,
  `records_saved_by_an_earlier_build_restore` and `pending_flows_saved_by_an_earlier_build_reopen`); no record from a
  real 0.17.1 install is tested, and `-v3` (child grants) is never produced by this app.
- A grant session is bound to the homeserver that issued it (`session_info().homeserver`). Owned storage requests go to
  that issuer by its key, whatever the owner's PKARR record says now: the crate stores the issuer when it takes a session
  and rewrites only the host of the SDK's transport URL. A session that is not a grant session is a `Validation` error.
- A `/pub/` read ignores a bearer the homeserver does not know and answers as for anyone; a `/priv/` read and every write
  answer 401.
- Paths (`ResourcePath`) hold plain names and are percent-encoded once, when the transport URL is built.
- There is no redirect control: the client follows redirects. The crate compares the final URL of every write with the one
  it asked for and fails one that changed (see "Grant sessions").
- `force_refresh` is `#[doc(hidden)]`, so the crate pins `pubky` exactly and keeps tests for it. Only the streamed upload
  uses it. See "Maintenance".
- A sign-up link is `pubkyauth://signup_grant?…&hs=<homeserver>&st=<invite>`. The exchange resolves the new user's
  homeserver through PKARR.
- The relay inbox message is deleted once it is delivered, so saved flow state holds keys, not the approval.
- The storage `put` takes no headers; the homeserver works out a file's type from its bytes and path. A streamed body is
  sent chunked.
- `get` and `list` pick their route per homeserver: `/storage/<owner>/<path>` when its `/info` advertises
  `path-addressed-storage`, otherwise the legacy `/<path>`. The `GET /info` is capped at 5 s and cached for 60 s, failures
  included, per homeserver.
- Discovery and transport (DHT and relay lookups, a homeserver with no domain, the fallback from an unreachable direct
  endpoint to the domain and what the SDK then sends there, a wrong key, missing records) are tested on a local testnet in
  `auth::testnet::networking`. Results and what they leave to this repository or to the SDK: [networking.md](networking.md).
- The app's discovery policy (`network.rs`, `setNetworkPolicy`): automatic, DHT only or relays only, with an optional
  list of `https://` relays. App-wide, set by the app at start before the first client is built, and able to replace
  the client at once; sessions keep the client they were made with. The iPhone app
  sets relays only for now (`PubkyApp/SDK/DiscoveryPolicy.swift`, applied by `AppDependencies.start()` before the session
  model starts): on a phone the DHT node used a full core after a background period. Android sets nothing, so its client is
  the SDK's default, automatic. The rules, limits and measurement: [networking.md](networking.md), "Discovery policy".
- Read-only network diagnostics (`route_report.rs`): `routeReport` on the app's client, `AppSession.homeserver()` (the
  issuer's key, which it takes), and `createDiscoveryProbe`, whose probes are separate PKARR clients with one source
  each, kept by their caller. Nothing in the app calls them yet; they change nothing the app does. What they return and
  their limits: [networking.md](networking.md), "Route report and discovery probes".

The generated bindings run `uniffiEnsureInitialized()` on the first call and `fatalError` on a contract mismatch, so every
call into the crate is its own contract check. The crate is built with `panic = "abort"`: a Rust panic is a crash.

The Android app calls the same crate through UniFFI's Kotlin bindings, generated `internal` to its `rust-adapter` module
([android/README.md](../android/README.md), "The Rust crate"). Two parts are Android's own.

The first is the certificate check on PKARR relay requests (`src/relay_tls.rs`). pkarr would use reqwest's default
verifier, rustls-platform-verifier, whose revocation check on Android refuses the default relays' Let's Encrypt
certificates as revoked: they name a CRL over `http://`, which the app's cleartext policy blocks, and no OCSP responder.
So on Android every client the crate builds, the discovery probes included, asks relays through a client of its own that
trusts the Mozilla roots bundled in the library (`webpki-roots`) and checks the chain, the validity period and the host
name, but not revocation. The SDK's client for ordinary HTTPS hosts has the same policy. The cost: a revoked relay
certificate is accepted until it expires, and roots added to or removed from the device's store do not count for relays.
A relay still cannot forge a record, because pkarr verifies every packet's signature. iOS keeps the platform verifier.

The second is a gate. rustls-platform-verifier asks the system trust store through the JVM and panics if used before it
has the JVM and the application context. No client the app builds on Android uses it now, but any client left on
reqwest's default would. So no client is built (`network.rs`: neither the
first one nor a replacement for a new discovery policy) until the app's one JNI call (`RustPlatform.nativeInit`, at
application start) has handed them over, and the crate answers `AppError::Network` until then (`src/platform.rs`). On
every other platform that gate starts open. Building the client also binds the DHT node's UDP socket at once (unless the
policy is relays only), so the Android app needs the INTERNET permission (declared by `rust-adapter`) before any read
can start, even one that is refused for its address.

## Execution

The crate's calls (`GrantAuthClient`, `AuthenticatedSession`, `PubkySDKClient`) run on one crate-owned multi-thread Tokio
runtime, over one HTTP client at a time (`network.rs`: built lazily, replaced only when the app sets a different
discovery policy; a session keeps the client it was made with). They are `async`, so they use no thread of Swift's while
they wait. The authenticated calls take a cancel token that `withTaskCancellationHandler` fires: UniFFI 0.25.3 never
cancels a Rust future by itself.

The public reads (`listPublic`, `getPublic`) take no token and run concurrently, so callers sequence dependent operations themselves (`NotificationsModel.markSeen`). The specs builders
do no IO and run inline, except `v1_create_file_from_path` (see "Binary uploads"). The most expensive one, `v1CreateFile`, hashes the whole file (up to 100 MiB for a video or
document). Copying the bytes into Rust takes about twice the file size in memory. This runs in the publish task
off the main actor.

The support routes, Homegate and moderation make no FFI call: reports, feedback and Homegate's three routes are
`URLSession` requests through `HTTPClient`, and moderation is computation over the tags Nexus already returns.

A public read cannot be cancelled once it has started, so loops that make many homeserver calls check
`Task.isCancelled` between them: `CustomFeedsRepository.fetch`, `PreferencesModel.syncFromHomeserver` and
`FileDeletionService.deleteFiles`. Signing out removes `MainView`, which cancels the tasks it started; a loop stops
before its next call, writes nothing to the cache, and reports nothing (cancellation is not a failure). The call already
running still completes. The file cleanup of a deleted post runs in the post menu's own task, which leaving
the screen or signing out does not cancel: a sign-out stops it through the file table's generation instead (see
Deleting).

What a read answers (`rust/pubky-app-specs-ffi/src/public_read.rs`, mapped by `PublicReadError.init(generated:)`):

- `.notFound` is a real HTTP 404 and nothing else: it is what sends a pubky to onboarding and replaces settings and mutes.
  A failed PKARR lookup (the SDK resolves the owner's homeserver for these reads) is `.recordUnresolved`.
- `.status` is any other HTTP status, `.homeserverUnreachable` is no answer from a homeserver that was found,
  `.unreachable` any other missing answer, and `.invalid` is an address, key or listing line the SDK refused. No SDK text
  crosses the boundary.
- A body that is not valid UTF-8 comes back as `base64:` and standard base64, so a read never fails on what its bytes are.
- Known gaps, kept on purpose: a listing is the homeserver's default page (100 entries; the web asks for 500) and a read has
  no timeout.

The reads moved here from the old prebuilt library, with these accepted changes:

- A missing file is a numeric 404, not `"404"` found in a message: it matches the web, and a failure whose text merely
  contained those digits no longer counts as missing.
- Reads run concurrently instead of one at a time. Each sequence still awaits step by step, and nothing limits them.
- Reads use the SDK's route selection (see the facts above), the route the writes already use. A hung `/info` can add over
  5 s to a cold read, inside the 12 s of the profile check.
- The PKARR relay timeout is 5 s instead of 2 s, on the client the writes already use.
- A client that fails to build is a failed read instead of a crash.

## Sign-in: the grant flow

```
signIn ─▶ startGrantFlow ─▶ save flow to Keychain ─▶ approve() waits on the relay ─▶ open Ring or Bitkit
                                                               │
       x-success / manual return (Ring): "finishing" on screen │  x-cancel / x-error / Cancel / 5 min deadline:
                                                               │  cancel the flow, back to signedOut
       approval arrives ─▶ persist to Keychain ─▶ install in SessionHolder ─▶ authenticated ─▶ load profile
```

The flow's `approve` starts at once and waits, so a callback from Ring means the approval is on its way, not that it has
arrived. Ring returned by itself about 4 s before the approval landed on a real iPhone, on the same `approve` call that was
waiting while iOS had the app suspended. A callback or a manual return from Ring only moves the screen to "Finishing sign-in…".

Client id `pubky.app` and the relay (`AppConfiguration.authClientID`, `authRelay`), capabilities
`/pub/pubky.app/:rw,/pub/social/v1/:rw,/priv/social/v1/:rw,/priv/app.pubky/v1/:rw` (`AuthPolicy.defaultCapabilities`,
matching the web's `APP_CAPABILITIES` + `SOCIAL_V1_APP_CAPABILITIES`), `x-source` `Pubky App` and the
`pubkyapp://auth/<kind>?attempt=<uuid>` callbacks, which the SDK puts on the link with `encodeURIComponent` semantics.
Callback URLs carry exactly one query parameter and no `&`, so they survive Ring's repeated whole-URL decoding and Ring's
own `appendParams` on the error callback.

Rules:

- One live attempt at a time; duplicate starts are refused.
- Callbacks only navigate or cancel, and only Ring sends them. **Only the flow's approval establishes identity.**
  `errorCode` (`AUTH_FAILED`, `AUTH_ERROR`) maps to static copy; `errorMessage` is never rendered.
- The deadline is measured with `ContinuousClock`, so time spent suspended counts.
- Capability check before persist/install (`hasCapabilities`, parsed with `pubky::Capability` and matched via
  `scope_covers_path` in the crate): a restored grant missing any required scope (such as a pre-social-v1 grant from an
  earlier build) is cleared, revoked best-effort, and returns `.permissionsUpgradeRequired` (keeping local account data);
  a fresh approval missing any requested scope (trimmed scopes or an outdated signer) is revoked without persisting and
  returns `.insufficientPermissions`.
- Persist before publish: the Keychain record is written before the model becomes `authenticated`; if the write
  fails the fresh grant is revoked and an error is shown.
- A session that arrives for an attempt that already ended is discarded, never persisted or logged, and revoked best-effort.

### Signing in with Bitkit

Web parity, behind `FeatureFlags.bitkitSignIn`: a second button under Ring's, on the same flow, for sign-in only. A sign-up
stays with Ring, as on the web's Scan page, because Bitkit accepts only the sign-in route.

- **One rewrite, at the one open call.** `AuthSigner.handoffURL` is the web's `toBitkitIosAuthUrl`:
  `pubkyauth://signin_grant?…` becomes `bitkit://pubky-auth/signin?…`, the query byte for byte, with the app's x-parameters
  still on it (Bitkit ignores them). `AuthAttempt.authorizationURL` and the saved record stay `pubkyauth://`. The `bitkit://`
  link carries the same secret: never log it.
- **The signer is in memory only,** on the attempt. `PendingFlowRecord` and `StoredSession` have none. A resumed attempt has
  the default: it never opens the signer again and always shows "Finishing sign-in…". After sign-in the app does not know
  who signed, so Settings names both, and its "Open Pubky Ring" does nothing for someone without Ring.
- **No callbacks.** Bitkit never returns to the app and sends nothing on a denial or a cancel, as on the web. The user comes
  back by hand and the approval arrives over the relay as usual. A return is no evidence of approval, so the screen stays
  on "Waiting for Bitkit" until the session arrives, Cancel, the deadline or a failed wait ("Sign-in failed").
- **Not installed.** `UIApplication.open` returning false gives `.bitkitUnavailable`, with no store link, as the web has none
  on sign-in. `open` works without `bitkit` in `LSApplicationQueriesSchemes` (a real iPhone, Bitkit 3.1.0), so it is not there.

### A sign-in the app is killed during

Web parity (#2840). The guarantee is **an approval not yet received survives the app being killed**, nothing more: the SDK
acknowledges the relay message before it returns the approval.

One Keychain record (`PendingFlowRecord`, `ThisDeviceOnly`, never logged) holds the SDK's saved flow and the attempt: its id,
whether it is a sign-up, its wall-clock start, the link, and the environment it belongs to (client id, homeserver, relay,
the invite code's hash for a sign-up). It is written before the signer is opened; if the write fails the attempt fails. At launch
with no session, a record younger than 3 minutes for this environment becomes the same `AuthAttempt` (same id, deadline =
start + 3 minutes, not reset) and the flow keeps waiting; anything else is deleted. A callback that arrives while the launch
is still deciding waits for that decision (`AppSessionModel.deferredCallback`), so it finds the attempt live. The record goes
as soon as the flow returns, or expires: past that point it cannot be resumed. Dying between the relay's message and the
Keychain write means the user taps Continue or Sign in again.

## Session restore

Launch → record present → `restoring` → one mint (`restoreSession`), which is also the validation. A write-back of
`exportSecret()` if it changed.

- A malformed, locally expired or refused grant (`.authRejected`) → clear the record, signed out.
- Identity mismatch → clear, signed out.
- A network or server failure → keep the credential, `restoreFailed` with Retry and Sign Out.
- `errSecInteractionNotAllowed` → stay in `restoring`, retry on the next scene activation.
- A `"cookie"` record → the migration below.
- Unsupported `schema`/`strategy` → `unsupportedSession` with Sign Out only; never overwritten.

A Retry after the profile check failed finds the session already held and does not mint again.

Sign-out clears the Keychain and UI first and revokes remotely afterwards; the network never blocks local sign-out.

**Migration** (web parity). A cookie session is never used for I/O again: at launch a cookie record is deleted and revoked
best-effort with a short bound (`revoke_legacy_cookie`, 5 s), and the normal sign-in screen shows. Account data is kept.
There is no retry queue, where the web has one: the cookie has a server-side expiry, and a revocation that failed once is not
worth a persistent queue on a phone.

## Grant sessions

`SessionHolder` (an actor in `AppDependencies`) owns **the one live session** of the signed-in account. It is never replaced
while the user stays signed in. Services never get the session: each authenticated call runs through
`holder.perform(owner:epoch:)`.

**Login epoch.** A number that increases only when a session is installed (launch restore, sign-in) or dropped (sign-out, a
refused grant). `SocialWriteService.pinned()` pins the account and the epoch for a whole publish (file records, the post,
tags, the rollback): if the epoch changed, even for a sign-in to the same pubky, the next step stops with `.notSignedIn`.
Credential recovery does not change the epoch, so a publish spanning one continues. The phone locking does not matter: the
session is in memory and recovery never reads the Keychain.

**Stale bearers.** These rules live in the crate (`src/auth.rs`) and cover every owned call:

1. Replayable calls (text and JSON reads and writes, deletes, stats, listings, and every migration request) rely on the
   SDK's own refresh and resend. If the SDK still answers 401, the crate invokes it **once more** (`replay`): at most two
   SDK invocations, so at most four storage sends, and never a forced refresh. All owned writes are idempotent. The sends
   and refreshes are counted where they arrive, at a loopback homeserver the real SDK and `AppSession` talk to
   (`auth::fixture`): one 401 is 2 storage requests and 1 refresh; a 401 the SDK's resend did not clear is 3 and 1; a 401
   on every send is 4 and 2, then `Unauthorized`; a refused refresh is `AuthRejected` after 1 storage request.
2. A streamed upload (`put_file`, which the SDK cannot resend) keeps the crate's recovery (`recover`): a 401 is retried once
   on the same session; a second 401 forces a refresh of the same credential, under a mutex, only if the bearer is still the
   one that failed. At most one completed force and four sends; the file is re-streamed from disk. A force that got no
   usable answer (`Network`) does not end the upload: the homeserver may have closed the connection under it (see "Lost
   connections on uploads"). The next send goes on inside the same four, and the SDK refreshes again before it sends. If
   that refresh does not get through either, the upload ends there as `Network`, so a phone that lost its network makes one
   more attempt, bounded by `before_body` (60 s), and not the whole round. Repeating a refresh whose answer was lost is
   safe: each exchange carries a fresh proof and replaces the grant's bearer. A refused force is still `AuthRejected`.
3. A storage 401 is **never terminal**: the bearer a call sent may have been superseded while it was in flight. It ends in a
   retryable `Unauthorized`. In the social v1 migration it is a retryable `IO_ERROR`, never `SESSION_EXPIRED`, and the gate
   shows a temporary error instead of signing out.
4. The only terminal outcome is a refused exchange (a refresh answered 401/404), `AuthRejected`: the grant is expired or
   revoked. The holder drops the session, if the failure is for the login that is still current, and the app shows the normal
   sign-in, **keeping account data**.

**Writes reach the issuer.** Every write is sent to the issuer's transport URL, and the final URL of the answer must be the
one requested. A changed destination is checked once more against a freshly prepared request (the SDK may have switched
between path-addressed and legacy storage after its `/info` cache expired). A redirect the client followed (a 303 that
became a `GET` answered 200, say) is `Server{status: 300}`, never a success. This is found after the fact: the client has
already followed the redirect. Refusing redirects needs SDK support.

The recheck covers one change of route, and only narrowly. The crate resolves the URL just before the SDK resolves it for
its own send, and once more after the answer. If the route changes between the first two (a cache entry expiring at that
moment) and changes again before the third, which a long upload makes possible (the SDK caches a transport choice and a
homeserver's `/info` for 60 s each), the answered URL matches neither resolution and a write that may have been stored is
reported as a redirect. That fails closed: the caller sees an error and retries the identical, idempotent write; it never
reports a success for a write that went elsewhere.

**Lost connections on uploads.** The homeserver authenticates before reading a body, answers 401 and closes with unread data,
so the client can see the reset instead of the answer. The 401 does not say `Connection: close`: a client that had already
written the whole body reuses the connection, and its next request, the forced refresh or the next send, can go out just as
it closes. In `put_file` only, a transport error whose source chain holds an `io::Error` of kind `BrokenPipe`,
`ConnectionReset`, `ConnectionAborted` or `UnexpectedEof`, or hyper's `IncompleteMessage` (closed cleanly before any
answer), takes the 401's path, inside the same budget, and ends as `Network` at the cap. Replayable calls have no such
recovery: a large text write whose SDK refresh is lost this way still ends as `Network`. A failed lookup or connect returns
at once (`RecordUnresolved` or `HomeserverUnreachable`), so a phone without a network makes no extra round of attempts.

**Errors.** Typed per operation in the crate, from fixed text only: `Network`, `Unauthorized`, `AuthRejected`,
`Forbidden`, `NotFound`, `RateLimited`, `Server{status}`, `Validation{message}`, `Cancelled`, `RecordUnresolved`,
`HomeserverUnreachable`. The last two are connection failures split out of `Network`
([networking.md](networking.md#typed-errors)), and are handled and shown exactly as it is. Restoring maps a malformed or
expired stored token and a refused exchange to `AuthRejected`; a storage 401 is `Unauthorized`. `Network`,
`RecordUnresolved`, `HomeserverUnreachable`, `Forbidden`, `RateLimited` and `Server` never sign out. A refresh that failed
without a non-success status (no status, a 2xx with a malformed or truncated body, an oversized answer) is `Network`, and
the session stays. The services map them to `SocialWriteError` and `BlobTransportError`, where a retryable 401 has no HTTP
status: the composer says "try again" and a retry re-sends.

**Account data** (drafts, cached preferences, recent searches) is removed only on an explicit sign-out. A lost session, a
migration, a rejected restore or a relaunch with no session keep it; the keys are per pubky.

## Maintenance

The session layer is this app's responsibility on native: secret-safe errors and logging, HTTP transport configuration,
cancellation, and recovery concurrency. The per-release checks below are the standing procedure; their owner is Orlando.

For each `pubky` SDK release:

1. Bump the exact pin in `rust/pubky-app-specs-ffi/Cargo.toml` and the lockfile (`pubky`, `pubky-testnet`, `pubky-homeserver`).
2. Review the SDK's changes to refresh, errors, serialization and transport. On every bump also read the matching upgrade
   PR in pubky-core-ffi and follow its open issues; it stays the reference for binding patterns (client setup, record shaping).
3. Confirm the hidden `force_refresh` still behaves; only the streamed upload uses it. If it goes away, the fallback is
   restoring a replacement session from the grant secret, with its in-flight coordination designed then. Check whether the
   SDK now refreshes and resends streamed bodies or refuses redirects; either would replace crate code.
4. Run the crate's integration tests, in `rust/pubky-app-specs-ffi`:
   `TEST_PUBKY_CONNECTION_STRING=postgres://… CARGO_BUILD_JOBS=2 cargo test --locked -- --test-threads=1 --nocapture` (a
   local Postgres on loopback with a CREATEDB role, and no proxy variable set: the networking tests fail on one, see
   [networking.md](networking.md)), and the memory test alone in a fresh process:
   `cargo test --locked --lib auth::tests::memory_sink_100mib -- --exact --test-threads=1 --nocapture`. The legacy cookie
   test makes its cookie with a grant sign-up and a signed `AuthToken` sent to `POST /session` (the SDK no longer has a
   cookie sign-up). `auth::fixture` needs neither Postgres nor a testnet: it serves PubkyTLS on loopback with its own key,
   found through a PKARR record primed in the client's cache, and is the check that the SDK's refresh and resend still send
   what "Stale bearers" says. `networking::device::serve` is ignored on purpose: it is not a test but the testnet Android's
   account code runs against ([android/README.md](../android/README.md#the-account-against-a-testnet)); run that on every
   bump too.
5. Build (`scripts/bootstrap.sh`, the app, the device link) and run the device check: Ring sign-in and sign-up with an invite,
   kill the app while Ring is open then approve and relaunch within 3 minutes, a large upload.
6. Regenerate the licence notices when the crate graph changed; Android's own (`android/README.md`, "Licence notices") whenever `Cargo.lock` did.

Upstream path: file the session-holder requirements and the Phase 0 evidence on pubky-core-ffi (#40/#41) and switch back
only if it ships maintained session handles, concurrent refresh and recovery, cancellable flows and streaming uploads with a
dependable release pipeline. This layer is the wrong call if it grows into protocol code, hidden APIs keep forcing
workarounds, or nobody owns these checks.

## Sign-up and onboarding

Behind two flags. `FeatureFlags.phoneSignup` is the way in: the sign-in screen's "New here?", the phone step behind it
and Ring's sign-up link (below). It needs `onboarding`, which is the `profile.json` check after a sign-in or a restore
and the steps for a pubky without one. With `phoneSignup` off, "New here?" is not offered; with `onboarding` off,
nothing reads `profile.json` and a pubky without a profile lands on Home as before.

### Joining through Ring

"New here?" opens the web's Fair Access (`/onboarding/human`) on its SMS path, as state in `FairAccessModel`, not as
routes. It ends with an invite code, and then Install (`JoinView`, the web's `/onboarding/install`) asks Ring for a
pubky made with it.

- **Selection** ("Prove you're not a Robot.", `FairAccessScreen`). The SMS card is a skeleton while Homegate's
  `GET /sms_verification/info` is out. A 2xx is available, a 403 is nginx refusing the device's country, anything else is
  "Service temporarily unavailable". A refused card is blurred with an alert, and its Receive Code is disabled. The check
  is retried as the web's query client retries it: three more tries, after 1 s, 2 s and 4 s. It is asked again each time
  Selection appears after a failure, and an answer, a 403 included, is kept for the model. A cancelled check is no answer
  and is never kept. The legal footer is text with links: Terms of Service and Privacy Policy open pubky.app's pages in
  the in-app browser (see "Terms of Service and Privacy Policy").
- **Phone** (web `HumanPhoneInput`). One field, with no country picker. `PhoneNumberRules` is the web's rule
  (`libs/phone/phone.ts`) over PhoneNumberKit: trim, drop ASCII spaces, then one `+` and ASCII digits only, a valid
  mobile number, and Argentina's mobile `9` added when it is missing. The number sent is E.164. The check runs on Send
  Code, and its error ("Enter a valid mobile number including country code.") goes when the field is edited.
- **Code** (web `HumanPhoneCode`). Six boxes over one field (`.oneTimeCode`), Resend, locked for 60 s, and Verify Code.
  Resend returns to the phone step with the number filled in and sends nothing, as the web's does; there is no Back,
  as on the web.
- **Install.** The existing join screen, now reached only through Fair Access. Back starts over with a new code. Continue
  asks Ring for a pubky.

`HomegateService` makes one request per call and never retries a send or a check: a second send may text the phone again,
and every check uses up one of the session's five tries. Only the info check is retried. Homegate's error bodies are
plain text and are never shown; the copy is the web's ("This phone number cannot be used for verification.", "Too many
verification attempts", "Could not send verification code. Try again later.", "Phone verification failed. Try again.",
"Verification Code Invalid. Try again.", "Could not verify code. Try again later."). A 429 never gives the seconds to wait:
the web cannot read `Retry-After` across origins either. The request carries the number alone, with no Prelude `dispatchId`
(optional on the server; the web sends none when its SDK fails).

**The invite code's life.** A verified session cannot be validated a second time, so a code the app forgets is lost, and a
number gets only so many verifications (Homegate's defaults are 2 a week and 4 a year; production's limits are not
confirmed). `PendingInviteStore` keeps the code in `UserDefaults` (`signup.pendingInvite.v1`, outside the account keys,
which a sign-out clears) from the valid check until a session starts, for at most seven days and only for
the configured homeserver. A sign-up attempt that ends without a
session (Ring missing, an error, a cancel, the deadline) comes back to Install with the same code, as the web's Scan page
keeps its code. So does an app the system ended while the user was getting Ring: "New here?" then opens Install directly.
The code goes at the start of any session ("onboarding" or "authenticated"; `FairAccessModel.sessionStarted`, not
"restoring", which a failed restore passes through again) and at Install's Back, the user's own way to a new code. It is
never logged.

**The link.** The flow is a grant sign-up, `AuthFlowKind.signup(homeserver, invite)`, so the SDK builds the web's own
`signup_grant` link, with the x-callbacks. `hs` is the configured homeserver (`AppConfiguration.homeserver`, the web's
runtime config and Ring's production homeserver), not Homegate's `homeserverPubky`, as on the web; a Debug build logs a
mismatch.

**After Ring approves.** The grant exchange still resolves the new user's homeserver through PKARR (`require_homeserver_of`).
Ring publishes the record before it asks the user to Authorize, and whether the app's lookup finds it in time is the one
assumption a device has to confirm. If it fails, Continue again with the same code: Ring reuses the pubky it saved under
that code and goes straight to Authorize.

**What Ring sends back.** Ring's sign-up error codes (`SIGNUP_FAILED`, `SIGNUP_ERROR`, `OFFLINE`) land in
`.ringDeclined(.unknown)`, "Ring ran into an error while authorizing. Try again from the start.", which Install shows in
the sign-in screen's style, with "Pubky Ring isn't available" and its link when Ring is missing. A cancel says nothing on
Install, as the web's cancels and timeouts are silent, and "No changes were made" would be wrong once Ring has made the
pubky. The notice leaves with Install's Back and with Back out of Fair Access, so it reaches neither the sign-in screen nor
the next code's Install. The capabilities stay `AuthPolicy.defaultCapabilities` (the four social v0/v1 scopes), as for
sign-in; the web's sign-up adds Locks and Shop scopes that iOS has no use for. The app never creates or holds a secret key:
Ring makes the pubky.

### A pubky without a profile

After a sign-in or a restore, `AppSessionModel` asks whether the pubky has a profile (web `userIsSignedUp`):
`PubkyAuthService.profilePresence` checks `/pub/social/v1/profile.json` and falls back to `/pub/pubky.app/profile.json`
when 404 (unmigrated legacy accounts). A file is `exists`, both 404 is `missing`, and anything else is `unknown`.

- `exists` is remembered per account (`profile.exists.<pubky>`, `AccountDefaults`, as the web persists `hasProfile`), so
  it is not read again. The mark goes with the rest on sign-out and at a launch with no session.
- `missing` is the state `onboarding(pubky:)` (web `NEEDS_PROFILE_CREATION`). It has no sign-out, as the web's has none,
  and every launch starts it again until the first profile is saved (after that the pubky has a `profile.json`).
- `unknown` is `restoreFailed("Could not determine the account profile. Try again.")` with Retry, which checks again
  (a session already held is not minted again), and Sign Out. The web retries a restore's read three times; the app reads once.

The wait is "Restoring your session…", for at most 12 seconds (web `bounded`), and then
`restoreFailed("Your session is saved, but account data is still loading. Try again.")`. The read is one task shared by
every Retry until its answer is used: a read that has started cannot be cancelled, so a Retry waits for the read already
out instead of starting a second. An answer that arrives after the deadline, or after the session ended, is
dropped (a generation counter, bumped by every wait, by the deadline and when the session ends: a sign-out, or a restore
that finds no session or a rejected one) and writes no mark; the next sign-in reads again. The web moves on by
itself when a late answer arrives; here the next Retry reads the finished answer with no second request, unless that
read failed, which Retry does again.

Nexus learns of a new account from `PUT {nexus}/v1/ingest/{pubky}` (web `NexusBootstrapService.ingest`, best-effort: a
Nexus that is down holds up nothing). It is sent when the profile is created, and again whenever a session starts and
Nexus has no details for the account (the web's bootstrap does the same), so a first ingest that failed is repaired. With
the flag on, a signed-in account has a `profile.json`, so a 404 from Nexus means it has not indexed the account yet.

### The three steps

`OnboardingModel` runs the profile, tags of interest and follow steps as state, not routes, so Back and Continue keep each
step as it was left; it creates one `LocalProfileModel` and one `FollowModel` and hands them to the shell at Finish.

- **Profile** (web `/onboarding/profile`). `EditProfileModel` in `.create` mode: a random Adjective-Noun-Noun name (the
  web's word lists, two different nouns), the WEBSITE and X (TWITTER) rows, no avatar, no Nexus read. The first Continue
  uploads a picked avatar, then, holding the profile lock, PUTs the whole `profile.json` once with no read first (there
  is nothing to merge into, and no status), records it in `LocalProfileModel`, and asks Nexus to index the account. A
  failure says "Could not refresh profile" (the web's create message; a lost session and a 403 keep their copy) and the
  button "Try again!". After the create the form is the revisit: an edit of what was sent, still saying "Continue". It is
  seeded again from every save it sends, as the web mounts the revisit from the saved user each time, so a Continue with
  nothing changed since the last save sends nothing and moves on, a change is saved merged into the file as under
  "Profile editing" with a "Profile updated" notice, and going back to an earlier value is a change.
- **Tags of interest** (`/onboarding/tags`, `InterestsModel`). The popular interests are the month's 21 hot tags
  (`v0/tags/hot?limit=21&timeframe=this_month`) without the labels Nexus reserves for the starter pack (`hatespeech`,
  `harassement`, `terrorism`, `violence`, `illegal_activities`, `il_adult_nu_sex_act`); the field takes the viewer's own,
  cleaned as it is typed like the web's tag input (lower case, no spaces, commas or colons, at most 20 characters), and
  Return drops a reserved label and empties the field. At most five, canonical (trimmed, lower-cased), valid by specs'
  rules (the label `SocialWriteService.sanitizedLabel` returns for it), without repeats, in the order picked: the order
  is part of the request below. Nothing is written. A failed fetch of the popular interests is made again when the step
  is shown again.
- **Follow your best matches** (`/onboarding/follow`, `SuggestionsModel`). With interests,
  `v0/stream/users/ids?source=starter_pack&tags=a,b&viewer_id=…&limit=10` (Nexus leaves out the viewer and everyone they
  follow), then one `users/by_ids` with the viewer, in the ids' order; with none, the most active users this month
  (`v0/stream/users?source=influencers&timeframe=this_month`). A card shows the person's counts and up to two of their
  tags that are among the interests. The list is filtered once, when it loads, so a person followed during the visit
  stays. Follows, "Follow all" included, go one at a time through `FollowModel`, so the optimistic state, its rollback
  and the cache invalidation are the app's; "Follow all" ends with one summary notice instead of a banner per follow.
  Back and Finish wait while the list loads, "Follow all" runs, any follow is in flight and Finish is under way.

Finish hands a `SessionCarryOver` (the local profile, the follow model, the landing feed, the welcome) to `RootView`,
which keeps it across the change of state and gives it to `MainView`; `AppSessionModel.finishOnboarding` records the
mark and signs the account in. Home opens on All unless a follow was made here (an empty My network is a dead end; the
web counts its own follow writes too), and the shell shows the welcome (web `DialogWelcome`) once, over Home, from the
profile that was just saved: Nexus does not know the account for a few seconds, and `LocalProfileModel` stands in.

### Where it differs from the web

- **Only the SMS path** of Fair Access: no Lightning card or "small payment", no typed invite code ("invite code." link
  and its step), no Dev Mode. Selection's subtitle is cut down to "Verify quickly using your phone number.". No Passport,
  browser keys or recovery backup. No `/invite/<code>` links: the app does not claim pubky.app's universal links, so they
  open the web, and Ring takes the code directly.
- **The sign-up link carries the x-callbacks** (the web sends none and relies on the relay) and asks for the four social
  v0/v1 scopes (`AuthPolicy.defaultCapabilities`, not the web's Locks and Shop scopes).
- **The invite code is kept in `UserDefaults` for at most seven days**; the web keeps it in localStorage with no limit.
  As on the web it survives a failed or cancelled attempt and an app kill, and goes at Install's Back and when a session
  starts. Unlike the web, "New here?" with a saved code opens Install directly: the web's "Join" goes to Fair Access,
  which resets on mount, and its user gets back to the code through the Install or Scan page still open in the browser,
  which an app the system ended does not have.
- **Toasts are a message under the field**, as Report post and Feedback show the web's toasts. The success toast
  "Verification code valid" is not shown: the step moves on. A toast goes by itself, so the message goes as soon as the
  number or the code is edited.
- **A 429 reads "Too many verification attempts", never "Retry in Ns"**, which is what pubky.app shows too: it cannot
  read `Retry-After`.
- **The info check is the web's, with no 30-minute cache across visits.** It is kept only for the model, and "New here?"
  makes a new model.
- **Back waits while a send is out, and Resend while a check is out**; the web leaves both enabled, and a late answer then
  lands on whatever step is showing.
- **A Homegate code with characters a link cannot carry raw is refused** ("Could not verify code. Try again later."); the
  web hands any string to its SDK, which encodes it. Homeserver codes never have such characters.
- **`.oneTimeCode` on the code field**, so iOS offers a code from Messages; the web has no `autocomplete="one-time-code"`.
  Nothing is filled in for the number: autofill would bring punctuation the web's rule refuses.
- **Selection has a Back to the sign-in screen**, and the code step has no Back (Resend leads back to the number once its 60 s are up), as the web has none; Terms and
  Privacy open pubky.app's pages in the in-app browser, and "over 18 years old." is text.
- **Install** drops "Create keys in browser" and ends with the Scan page's footer.
- **No old join path.** With `phoneSignup` off there is no "New here?" at all, rather than a join screen whose Continue
  sends a sign-in link, which Ring cannot make a pubky from. No Scan step: Install's Continue opens Ring directly. No
  step titles or progress header, and text-only navigation buttons, as the onboarding has.
- The check waits on the restoring screen, not the web's "Signing in." list, reads once, and leaves a late answer to
  Retry (above).
- The steps run in the session that created the profile. A relaunch after the profile exists goes Home; the web can reach
  the tags and follow steps by URL until Finish.
- No five-second wait after the create (the web waits for its Nexus bootstrap); the ingest is sent, and sent again.
- No step titles or progress bar (the app skips the web's first two steps, so "2 of 4" would be wrong), text-only
  navigation buttons, and no API suggestions or emoji button in the interest field.
- The web creates an "Interests" custom feed from the tags at Finish; the app does not yet (saved feed writes exist since PR #20; a follow-up).
- No moderation auto-follow, which the app does not have.

## Nexus read side

Nexus is a public, unauthenticated JSON API, so the read side needs no FFI at all (`PubkyApp/Nexus/`):

- `NexusModels`: `Codable` mirrors of the web app's `nexus.types.ts` with explicit snake_case keys. `NexusFileDetails.urls`
  accepts both the JSON-string and object encodings Nexus has shipped.
- `NexusEndpoints`: URL builders for streams (`v1/stream/posts` with `PostStreamQuery`), post view, user details,
  `bootstrap`, the `by_ids` batch endpoints and the CDN (`avatar/{pubky}?v=`, `files/{owner}/{id}/{variant}`, and
  `v1/static/files/{owner}/{hash}.{ext}/{variant}` for v1 media: see "Social v1 data").
- `NexusClient`: typed GET/POST over `HTTPClient` with `NexusError` (`network`, `notFound`, `badStatus`, `decoding`).
- `NexusCache`: actor-backed TTL cache (memory + JSON files in Caches). `localFirst(key, ttl)` answers
  `fresh | stale | miss`; a fresh hit is never refreshed, a stale hit is shown while the refresh runs. TTLs mirror the
  web runtime defaults (`NexusPolicy`: posts and streams 5 min, users 10 min). It also holds the file table in memory
  (see Deleting).
- `NexusRepository`: local-first reads that hydrate posts with author details (cached per user, otherwise one
  `users/by_ids` call), attachment metadata (one `files/by_ids` call for 0.x URIs; v1 media synthesised from the URI)
  and reposted originals (one `posts/by_ids` batch). A cold following feed is filled from `v1/bootstrap/{pubky}`,
  reusing the returned posts, authors and files and fetching only missing repost originals, 0.x files or authors. Bookmarks
  and followed collections are read from the viewer's private homeserver `/priv/social/v1/bookmarks/` directory and
  hydrated via `v1/stream/posts/by_ids`. Older pages use `start=<smallest indexed_at listed> - 1` and are deduplicated by composite id.
  An edit raises the `indexed_at` a post reports but leaves the post in its place, so the last post's own can be too high.
  When a full page brings only repeats (every post of it was edited, as collections often are), the next one starts where
  Nexus says that page ends: `last_post_score` of `v1/stream/posts/keys`.
  Only a short page from Nexus ends a list (posts, users, notifications). A failed request keeps it pageable (the next
  row that asks asks again, and post lists, search tag posts, user lists and notifications show a "Try again" row) and so does a full page that repeats what is listed; offset paging
  (popularity feeds, user lists) skips by what Nexus has returned, repeats included, and a filtered notifications list
  that pages on by itself stops on a page that brought nothing new instead of asking for it forever.

Models (`HomeTimelineModel`, `PostDetailModel`) own phase/refresh/paging state; views (`MainView` → `HomeTimelineView`,
`PostDetailView`, `PostCardView`) render design tokens only.

## Social v1 data

Since 2026-12-01 the web (pubky.app 1.15.x) migrates every user to the "social v1" layout at sign-in
(`pubky-social-migrator` 1.0.0-rc.2): the data is copied to `/pub/social/v1/` (and private parts to `/priv/social/v1/`,
`/priv/app.pubky/v1/`), `/pub/social/v1/profile.json` is written last, and the 0.x copies stay. Nexus keeps an `epoch` per
user and flips it to `v1` on that `profile.json` PUT; for a `v1` user it ignores every `pubky.app` event. This app reads
Nexus `/v1/`, writes social v1 natively, and runs the blocking in-app migration gate (`FeatureFlags.socialV1Migration = true`)
for unmigrated accounts:

- **URIs** (`SocialURI`, a port of the web's `parsePubkyUri`, `buildCompositeIdFromPubkyUri` and `isV1Address`). A post
  reference of either layout, a v1 version `posts/{id}/{editId}.json` included, is `author:id`
  (`NexusRepository.compositeIDs(fromPostURIs:)`), so repost originals, reply parents, tags, collections and
  notifications find their post whichever spelling Nexus sends. In-app links open a v1 or 0.x post or profile. Every
  new write canonicalizes social post/profile targets to `/pub/social/v1/` URIs while leaving foreign namespaces untouched.
- **Media.** A v1 file is `/pub/social/v1/files/{hash}.{ext}` with no separate metadata node: `files/by_ids` answers
  nothing for it, so `NexusRepository` asks it for 0.x URIs only (no request when none are left) and synthesises the row
  of a v1 URI from the URI (`NexusFileDetails.v1Media`, web `toV1FileDetails`): `v1MediaFilename` (the crate, over
  `pubky-social-specs`' parser) must accept it as public media, the type comes from its extension (`mediaTypeForFilename`,
  a first-wins reverse of the specs' table, else `application/octet-stream`), the name is the filename, size and timestamps
  are 0, and the variants are `main`, plus `feed` and `small` for images (v1 video and audio have no others). A v1 URI the
  crate refuses, a private one included, is dropped like any URI without details. `NexusEndpoints.fileURL` serves a file
  id with a dot from `{cdn without /static}/v1/static/files/…` (web `getFileUrl`). Uploads write bytes directly to
  `/pub/social/v1/files/{hash}.{ext}` in one step (no separate blob/file-record split).
- **Collections.** Content is stored as a v1 collection post (`kind: collection`, `{name, description, items: [{uri, note?}],
  cover_image, layout}`). Every reader goes through `CollectionContent.parse` (accepting both `{uri, note}` objects and
  legacy strings) and compares members by composite id (`CollectionContent.memberIDs`). Edits write a new immutable version
  file under `/pub/social/v1/posts/{id}/{editId}.json` via `v1EditCollectionPost`, preserving per-item notes and tri-state
  `cover_image`.
- **Tombstones.** Nexus sends a deleted post as `deleted: true` with empty content. `NexusPostDetails.deleted` is
  optional (cached rows decode), and `isTombstone` is the flag or the older `[DELETED]` (web `isPostDeleted`). A deleted
  plain repost is its own action target: it shows the placeholder and opens itself (web `isContentlessRepost`).
- **Articles.** Articles write `kind: article` with `{title, body, cover_image}` via `v1ArticleContent` (title max 100,
  body max 50,000, envelope max 104,000). `ArticleContent.parse` reads `cover_image` from the v1 article envelope, and
  `ArticleCardView.coverURL` resolves it first (a v1 public image through the v1 route, or a hydrated attachment; a private
  or non-image `cover_image` renders no cover and does not fall back to slot 0). Legacy `kind: long` articles without
  `cover_image` keep the slot-0 rule.
- **Migration gate** (`AppSessionModel`, `SocialMigrationView`, `rust/pubky-app-specs-ffi/src/social_v1_engine.rs`).
  After sign-in or restore (once profile presence is confirmed), `AppSessionModel` checks the local migration record
  (`AccountDefaults.socialMigrationRecordKey`) and the homeserver migration flag (`/priv/social/v1/_migrated.json`,
  `transform_rev`). Accounts that already hold the current flag or have no legacy `/pub/pubky.app/` data proceed directly
  to Home. Unmigrated accounts with legacy data enter the blocking migration gate (confirm → progress with auto-retry on
  transient failures → summary → Home), refusing to open Home until migration completes or the user signs out.
  Definitively refused PUTs (HTTP 400/422) are counted as `put_rejected` skips rather than aborting the whole migration.
- **Live checks.** `PubkyAppLiveTests` exercises read-only contracts against real Nexus `/v1/` and homeserver endpoints
  (public `/pub/social/v1/profile.json` and 401 auth enforcement on `/priv/social/v1/` and `/priv/app.pubky/v1/`).

## Links in posts

Author-written links are untrusted (`PostContentParser`, `ExternalLinks.swift`). Only `http`/`https` URLs and links that
resolve to a Pubky screen (`pubky.app` URLs, `pubky://` URIs) are tappable; every other scheme (`pubkyauth:`, `tel:`,
`mailto:`, other apps' deep links, schemeless targets) renders as plain text, and an article link shows its raw
destination after the text. An article link whose text looks like a different address (`[paypal.com](https://evil.example)`)
gets the real host appended in muted text. Behind the parsers, the app-wide `openURL` action (`ExternalLinkPolicy`)
discards anything but web links, which ask "Leave Pubky?" with the full URL when the privacy setting is on, and the app's
own `pubkyapp://` routes. One place opens more, as the web's `shouldBypassLinkConfirmation`: a profile's Links section
opens its `mailto:` and `tel:` links, and links to pubky.app itself (the host, ignoring `www.`), without the question
(`ExternalLinkPolicy.bypassesConfirmation`). The web opens its own links in a new tab of the app; on iOS a pubky.app
link to a profile (`/profile/<pubky>`) or a post (`/post/<author>/<id>`) opens that screen in the app
(`ExternalLinkPolicy.appScreen`), and any other pubky.app page opens in Safari. On the web, article links follow the
same `shouldBypassLinkConfirmation` rule, and links in a short post's text never ask; on iOS both ask like every web
link outside a profile's Links section.

Link previews (`PubkyApp/LinkPreview/`, `LinkPreviewView`) go through the web app's first-party proxy,
`GET https://pubky.app/api/og-metadata?url=<encodeURIComponent(url)>`, like the web's `useOgMetadata`, so the device never
fetches the linked page and its author learns nothing about the reader. Results are cached in memory (200 links, one hour;
failures one minute); any failure shows the compact host link, never a direct fetch. The card is a SwiftUI `Button` over
the environment `openURL`. The page image loads directly from its host, as the web's `<img src>` does; audio and video
links are not fetched (the web plays them inline) and YouTube/Vimeo get the same card instead of the web's inline player.

## Terms of Service and Privacy Policy

The texts live on pubky.app's public pages, `/terms-of-use` and `/privacy-policy` (`LegalDocument.pageURL`, on
`AppConfiguration.webURL`); the app keeps no copy. Settings ▸ Terms of Service & Privacy (web `SettingsInfo`) opens them
from its buttons, and Fair Access's footer (web `HumanFooter`) from its links, `pubky-legal://terms` and
`pubky-legal://privacy`, which `legalLinks()` catches; no URL type claims the scheme. Both open the page in
`SFSafariViewController`, Apple's in-app browser, as a sheet that its own Done (Close on iOS 26) dismisses: the reader
never leaves the app, so nothing asks "Leave Pubky?". The pages must be live before an App Store submission.

## Write side: pubky-social-specs through the crate

Writes need two things: the object to PUT (validated JSON, id, homeserver path) and the transport. Every JSON object
(follows, mutes, tags, posts, file records, `profile.json`, `settings.json`) and every blob goes through the held
session (`SessionHolder`, see "Grant sessions"). The objects come from `pubky-social-specs`, wrapped by UniFFI in
`Packages/PubkyAppSpecsKit`: the social v1 builders the app writes with (`v1Create*`, `v1Edit*`, below), and the 0.x
(`/pub/pubky.app/`) ones (`createFollow`, `createMute`, `createTag`, `createPost`, `createUser`, `createBlob`,
`createFile`, `editPost`, `createBookmark`, `createFeed`, `createCollectionPost`, `editCollectionPost`, the URI
builders, `parseUri`, `validationLimitsJson`), plus `articleContent`, so ids and sanitization are byte-identical to the
web app (verified against the npm package in `PubkyAppSpecsKitContractTests`). The one JSON object specs does not define
is `settings.json`, the web's `SettingsNormalizer` document, which `PreferencesSyncService` encodes itself (see
"Settings and mutes"); that service also writes the mutes and `last_read` (`{"timestamp": ms}`, which specs does not
wrap), and `SocialWriteService` writes the rest.

The crate is a `cdylib`: `build_ios.sh` wraps the dylib in a framework and generates the bindings from it. It stays on
UniFFI 0.25.3 until an upgrade is done on its own: the generated Swift needs Swift 5 mode, and cancellation is written
around what that version does.

The framework's module is named after the framework (`ffi_module_name = "PubkyAppSpecs"`) so Clang's framework lookup
finds it. The crate lives in `rust/pubky-app-specs-ffi/`; it links the published `pubky-social-specs` crate (pinned
exactly, `=1.0.0`; no code is copied), so following a specs release is a version bump plus `bootstrap.sh`. Its default
features stay off: the default `sdk` feature only adds `PubkyId` <-> `pubky::PublicKey` conversions, over a second
`pubky` (0.19 for 1.0.0); `migrator` adds no crates.

The 0.x helpers (`src/lib.rs`, `src/composer.rs`) are built on its `legacy_v0` module, the pubky-app-specs 0.8.1 model
frozen inside `pubky-social-specs`. It replaced the `pubky-app-specs` dependency, and with it `pubky` 0.10,
`pubky-common` 0.10 and `pkarr` 7. Paths, URLs, JSON, ids, hashes, validation and `validationLimitsJson` are the same as
0.8.1's; the one difference is `PubkyId`, which is v1's: it checks the z-base32 spelling, including the final character,
and not the Ed25519 curve, where 0.8.1 on native checked the curve and rewrote a respelled key to its canonical form.
Production calls only `parseUri`, `fileUri` and `blobUri` (whether a 0.x file or blob is the viewer's, before deleting
it, which compares the rebuilt URI and so already refused a respelled owner), `postUri`, `userUri` and `createTag` (the
0.x copies `untag` deletes, always with the signed-in key as author), `blobUri` (the legacy blob path of an upload
without a v1 filename) and `validationLimitsJson` (`ComposeRules.specsLimit`'s fallback after `v1ValidationLimitsJson`).
The other 0.x builders serve the contract and fixture tests that make 0.x records. Retiring them needs those Swift tests
moved first.

It also uses `pubky-social-specs` for social v1 media/URI helpers, v1 object builders, versioned post/article/collection
editors and deletion planners (`src/social_v1.rs`), the pure 0.x → v1 migration transforms (`src/social_v1_migrate.rs`,
`V1Migration`, `v1TransformRev`, `v1HashBytes`, `v1ReadsObject`, `v1StableKey`, `v1LegacyMediaKey`), and the migration
I/O engine over `AppSession` (`src/social_v1_engine.rs`: `readMigrationFlag`, `hasLegacySocialData`,
`runSocialV1Migration`). Live app writes use social v1 (`pubky-social-specs`), Nexus reads use `/v1/`, and
`FeatureFlags.socialV1Migration` is `true`. That crate turns on serde_json's `float_roundtrip` for the whole graph;
nothing the crate builds carries a float. The crate pins Rust 1.99.1 (`rust-toolchain.toml`): Rust 1.91 builds a device
dylib Xcode 27 will not link.

### Composing

`PostWriteService` (`PubkyApp/Compose/`) is the post flow over `SocialWriteService`:

1. `prepare` builds the social v1 post with `v1CreatePost`: the trimmed text, the kind inferred like the web
   (`ComposeRules.inferKind`: a video URL in the text is `video`, any other link `link`; then by the attachments' types,
   `video`, `image` or `file`; else `note`), the canonical parent URI for a reply, the canonical embed URI for a repost
   and the v1 attachment objects (`{uri, alt?, name?}`). Ids are timestamps, so this happens once per attempt. An article
   is `article`, set by the article composer, never inferred (see "Articles"), and an edit writes a new immutable version
   file under `/pub/social/v1/posts/{id}/{editId}.json` keeping the post's id and kind (see "Editing").
2. `publish` PUTs the JSON at its URL. A failure keeps the `PreparedPost` and tapping Post again re-sends the same
   object (same id, same JSON), so a PUT that landed but whose response was lost is overwritten, not duplicated.
   Any edit to the text, the tags or the attachments drops it and the next attempt prepares a new one. A post with
   attachments goes through `MediaWriteService` instead, and its retry depends on how it failed: after a failed upload or a
   definite rejection of the post (rolled back), the next tap uploads again with new ids, reusing the sanitized files;
   after a post PUT with an unknown outcome, it re-sends the same post without uploading (see "Binary uploads").
3. Only once the post is accepted, one tag PUT per label: the explicit composer tags first, then the hashtags in the
   text, deduplicated case-insensitively and capped at 5 together. A tag that fails does not fail the post; the
   banner says "Posted, but some tags couldn't be added."

Hashtags come from `PostContentParser.hashtagLabels(in:)`, the renderer's own tokenizer, so every tag written has a
visible hashtag behind it and the other way round. Hashtags in inline code are not tags (the parser used to link
them; the web does not). The composer counts as the web does (`ComposeRules.length`, web `getEnforcedCharacterCount`):
UTF-16 units of the untrimmed text, what a browser field's `maxLength` compares, 2000 at most for a post and 50 000 for
an article body. Typing stops there: `ComposerTextView` lands an insertion only as far as it fits
(`ComposeRules.fittingReplacement`, cutting between characters so an emoji never splits), and `ComposerModel.text`
refuses any value that grows past the limit. Text that opens over the limit (an edit, a restored draft) is kept whole
and only shrinks, as in web's markdown field; Post stays disabled until it fits. The write path still validates with
specs' own count, Unicode scalars of the trimmed text (`ComposeRules.specsCharacterCount`), which is never higher, so a
post the composer allows always passes.

`ComposerModel` is one composer's state machine (`editing` → `publishing` → `failed` or `published`) and
`ComposerView` renders it as the sheet `MainView` presents from the `\.compose` environment action (entry points
hand it a `ComposeContext`: a new post, a reply to a `TimelinePost`, a repost of one, or an edit of one of the viewer's
own; a new post can become an article). Mentions follow the web's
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
the local copy: a failed refetch keeps it and a failed replies fetch shows "No replies yet." The overlay also keeps
the files of what the viewer published: `localFiles` maps each file URI to the file that was uploaded (a photo's
sanitized copy, or a video, audio or other file as uploaded, a Photos video as its MP4), for the same 15 minutes and
also once Nexus lists the post (its CDN copies can lag), and cards draw or play those files instead of the CDN's. While
the overlay keeps any of a post's files, the card shows those rather than Nexus's file records
(`shownAttachments(for:)`), as the web's local attachments win, so a fresh post that Nexus lists before all its file
records shows every picture, not "N attachments" or only some. The files are deleted when their time is up, and the
scratch directory goes at launch and sign-out.

**Reposts** (web `commitCreate` with `originalPostId`). The repost pill opens the composer on `.repost(of:)`: the
original shows under an optional comment as one read-only VoiceOver element, like the reply's parent (the web's preview
there is a "View original post" link). The post carries specs' `embed` (the original's URI and *its* kind; the post's
own kind comes from its own text and photos). Without text or photos it is a plain repost: its tags go on the original
(`PreparedPost.tagTargetURI`, web `resolveTagTargetCompositeIdForPostCreate`), its local copy carries none, and
`TagModel` shows them on the original at once (`showWritten`). On cards, `TimelinePost.actionTarget` follows the web's
`getDisplayedPostId` (`PostMain`): on the viewer's own plain repost that is not a reply, the tags, the reply and the
repost pill, with their counts, act on the original, and the card opens it, as a click on the web's card opens
`displayedPostId`; the "Reposted" banner's "View" opens it too. That repost has no tags, reply or repost pill when its
original is deleted or missing, as the web shows only "deleted" or "not found" there, or is a collection, as the web's
collection share has no actions or tags; its card then opens the repost itself. Other people's reposts and quotes keep
their own. The local overlay counts a repost on its original at once (`displayedRepostCount`, the `displayedReplyCount`
rule) and drops the original's cached post. Differences from the web that stay: iOS has no Undo (the repost's menu
Delete removes it, which is why the menu stays on the repost, also over a deleted original); the banner after a repost
offers "View" where the web's toast and repost header offer Undo; the viewer's own plain repost keeps its own header
above the original's preview instead of the web's flattened card; that repost opens itself when its original is deleted,
missing or a collection, where a click on the web's card opens the original anyway; its own detail, reached from a
notification, keeps its thread and reply bar while its pills act on the original, where the web shows the original's
thread; and when the viewer deletes a repost that Nexus already counted and nothing points at, the original keeps that
count until Nexus catches up, where the web takes it off at once.

### Deleting

`SocialWriteService.deletePost(id:)` performs a cross-epoch delete: it lists `/pub/social/v1/posts/<id>/` and
`/priv/social/v1/posts/<id>/` through the held session, plans the ordered deletions with `v1PlanPostDelete` (legacy
`/pub/pubky.app/posts/<id>` first, then v1 versions oldest-first, public before private), and deletes each path. Nexus
decides whether the post is dropped or kept as a tombstone (`deleted: true` with empty content; `[DELETED]` in older
data) because replies, reposts or tags point at it (`isPostLinked`). `DeletedPostsModel` (one per session, in the
environment) is the optimistic layer over that, in the shape of `FollowModel` and `LocalPostsModel`:

- **Prediction.** From the counts the viewer's cards show (the viewer's own replies, reposts and tags Nexus has not
  indexed yet included, as the web's local counts): linked posts become a `tombstone` entry (cards show the
  placeholder), the rest a `removed` entry (lists drop it). The overlay is in place before the request starts and is rolled back, with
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
  the post is an article or collection, delete for the viewer's own non-collection posts; a collection is deleted from
  its page, see "Collections"). Delete asks through a
  `confirmationDialog`; iOS 26 shows it as a popover that leaves out cancel-role buttons, so Cancel is a plain button
  there. `MainView` pops the detail of a post that was just deleted, plays the success haptic and announces "Post
  deleted" to VoiceOver when the homeserver accepts.
- **Files** (`FileDeletionService`, behind `FeatureFlags.deletePostFiles`; off, only the post is deleted). Like the
  web's `PostApplication.commitDelete`, once the homeserver accepted the DELETE of a post predicted `removed`, its
  attachments go too, best effort: per file, one at a time, the blob unless another file record the app knows of outside
  the post's own points at the same blob (blob ids are content hashes, so identical photos share one), then the record.
  Each DELETE is the rollback's idempotent one (three tries, 500 ms × n apart, a 404 counting as done), and a blob that
  cannot be deleted keeps its record, so the record still leads to the blob. The blob is the record's `src`: from the
  files the card was hydrated with (a just-published post's local copy included), else the file table, else a public GET
  of the record; a record that is gone or unreadable is left. A failure is logged, never shown, and never undoes the
  delete. The session is read once (`pinned()`), right after the post DELETE is accepted, so a phone that locks
  meanwhile does not stop the cleanup. Only the viewer's own `files/<id>` and `blobs/<id>` URIs, exactly as specs builds
  them, are ever sent (the web refuses such writes in `HomeserverService.request`, and the session refuses a path of another
  pubky).
  `Task.isCancelled` is checked before each file.
- **The file table** (web `FileDetailsModel`, as `FileApplication.commitDelete` reads it). `NexusCache` keeps, in
  memory, which blob each of the viewer's file records points at. It is fed by every network read of posts (streams,
  pages, post detail, replies, search, collections, reposted originals, the bootstrap), by cache hits (a fresh disk hit
  is never read from Nexus again) and by every upload right after its record PUT, the avatar included, so a post whose
  PUT outcome is unknown, or still in flight, protects its blob. A rolled-back or deleted record leaves it. It is
  emptied at sign-out and on an account switch, which also stops a cleanup under way before its next file (the cleanup
  reads the table's generation before the post DELETE, so a sign-out while that is in flight starts none), and kept on a
  memory warning: a forgotten record could let a blob another post still shows be deleted.
- **Left alone.** Tags on the post, a deleted collection's cover file (the web deletes it), and social v1
  content-addressed media files (`/pub/social/v1/files/{hash}.{ext}`), which are shared across posts, covers and avatars
  with identical bytes and are skipped on post delete until the web's fresh `profile.json` + posts-LIST reference check
  is ported (account deletion still deletes all v1 files).

Differences from the web that stay: the file table is in memory (the web's is IndexedDB until sign-out), so a record
seen only in an earlier launch does not protect its blob (cache hits narrow that); the detail pops as soon as the delete
starts, and the success haptic and the announcement come when the post DELETE is accepted, where the web's toast waits
for the file cleanup, which can take seconds; an attachment that is not one of the
viewer's own `files/<id>` URIs is skipped, where the web sends a `DELETE` for such a URI as "the record only"; and files
are deleted one at a time, not in parallel, and a file listed twice once. Two limits also leave files behind, the safe
direction: a phone that locks between the request and the moment the session is read after it is accepted skips the
cleanup (the post delete stands), and a post whose last reply the viewer just deleted, whose tag the viewer just
removed, or whose repost Nexus had counted and the viewer deleted stays a tombstone, with its files, until Nexus has
counted that change, where the web takes it off its counts at once.

### Articles

An article is a `long` post whose `content` is the JSON envelope `{"title":…,"body":…}` (web `buildArticleContent`). The
envelope comes from the specs kit (`articleContent`, `SocialWriteService.articleJSON`): both strings trimmed as
JavaScript trims (U+FEFF goes, U+0085 stays, the reverse of Rust's `trim`), the title first, escaped as `JSON.stringify`
escapes, so the bytes are the web's. "Add article" in a new post's composer (`FeatureFlags.articleWriting`; a reply,
repost or edit never offers it) turns it into the article editor, as `setIsArticle(true)`: what was typed becomes the
body, attachments are dropped with the web's "Articles support one cover image", and there is no way back to a post.

- **Parts.** Content (the markdown source), Title, Header (the cover, an image: the photo picker offers it no videos, as
  the web's cover input takes images only) and Preview, one at a time behind a segmented control pinned under the
  navigation bar, the web's phone tabs. The preview is the reader's own renderer
  (`MarkdownBlocksView`) with the card's slot-0 rule for the cover, and its links do nothing.
- **Limits** (`ArticleRules`). A title of 100 (`articleTitleMaxLength`), refused when it grows past that (the web refuses
  the keystroke); a body of 50 000 (`articleBodyMaxLength`), counted in UTF-16 as the web counts. Under 100 left a muted
  notice says the limit is near, at 0 it says it is reached. Publish Article needs a title and a body that are not blank
  once JavaScript has trimmed them.
- **Blockers.** Before anything is written, an image whose destination is an `attachment:` reference typed by hand, a
  `blob:` URL or a blobs URI, or the author's own file URI that was not uploaded with this article, stops the publish with
  the web's message in the composer's message line. They are read from the parsed markdown (Foundation's, the reader's
  own, `ArticleContent.imageDestinations(in:)`), so an example in a code block or span is not an image. An edit may keep
  `attachment:n` for the slots the post has.
- **Tags.** The explicit tags, then the hashtags of the body's paragraph text (list items and quotes included; not
  headings, code, emphasis, link labels, image alt text or the title), at most 5. They are written after the post like any
  post's.
- **Writing.** `PostWriteService.prepareArticle` builds the post (kind `long`, the envelope, the cover as its only
  attachment); a cover goes through `MediaWriteService.publish(articleTitle:)`, so the blob, the file record and the post
  go out in the order photos do, with the same retry rules.
- **After publishing.** The local copy is a `long` post; its cover shows from the file that was uploaded while
  `LocalPostsModel` keeps it (`ArticleCardView.coverURL`), also when Nexus lists the article before its file record. The
  slot-0 rule (the first attachment is the cover unless the body uses it inline) reads the parsed body, as the web does.

Differences from the web: markdown source only (the web's rich-text editor, emoji button and inline media buttons are not
here, and no inline images, video, audio or PDFs yet); the parts are a segmented control with text labels where the web's
tabs are icons with hidden labels, and the preview has no byline; the "approaching" notice uses the muted colour (the
design library has no warning colour); past the body limit the keystrokes are kept and Publish Article is disabled, as
the composer does for posts, where the web refuses them; blockers show in the message line, not a toast, cover image
destinations only (a reference definition no image uses, and file URIs inside raw HTML, are not refused, and such a
definition of `attachment:0` does not hide the cover, where the web's rule counts it, and a destination Foundation cannot
turn into a URL is not seen at all, where the web blocks an `attachment:` prefix whatever follows); "Articles support one
cover image" stays in that line until the next pick, removal or publish where the web's toast goes by, and a second cover
is refused with "Articles support one cover image. Remove it first." (the web's adds an offer to insert it inline); only
`canPublish` judges a title or body blank as JavaScript's `trim` does, so the discard question and the saved draft use
Foundation's whitespace set (a title of only U+0085 is the edge); the derived tag chips re-read the body's markdown on
every change, which has not been timed on a 50 kB article (it can be debounced, since `prepareArticle` reads the tags
again at publish); hashtags come from Foundation's markdown runs where the web reads mdast paragraph text, so edge cases
around run boundaries may differ; and "Discard article?" is the discard question where the web asks "Do you want to close
it?" for everything.

### Editing

"Edit post" (`FeatureFlags.postEditing`) is in the More menu of the viewer's own posts, between the copy items and Delete
post: short, link, image, video, file and article posts, replies, quotes and plain reposts. It is not offered for a
collection (the web has its own editor), a lock post (an edit would drop its `lock` link; `NexusPostDetails.lock` is read
for that, and `NexusCache.format` makes the first launch after the change wipe the cache once so no unlocked copy of a
locked post lingers), a deleted post, or a repost whose original is not loaded (the web would silently drop the embed).

The composer opens on the post's text, or an article's title and body ("Edit Post" / "Edit Article", the button "Edit" or
"Publish Article", "Discard changes?", which also asks when nothing changed, as the web does). An edit is content-only,
like the web's path without attachment changes: `SocialWriteService.editedPostObject` reads the latest version and calls
`v1EditPost`, which writes a new immutable version file under `/pub/social/v1/posts/{id}/{editId}.json`, sanitizes and
validates it, and keeps the stored kind (a link in the new text does not change it), parent, attachments, lock and a
repost's embed URI. It writes no tags, so the tag row and the photo
and Add article buttons are not offered. The post's files show read-only under its text; an article's Preview shows its
kept cover and `attachment:n` images. It needs text or files the post keeps, not a difference from the post.

**Showing it** (`EditedPostsModel`, one per session, in the environment like `DeletedPostsModel`). Once the homeserver
accepted the PUT, the new text shows on every card (`PostCardView` asks `shown(_:)`, the embedded original of a repost
too) and in the reply bar's parent, and the cached copies that hold the old one are dropped. `shown` is pure, so a stale
copy cannot undo an edit while its entry lives. The entry applies to a copy indexed at or before the moment the homeserver
accepted the edit, and fifteen minutes at most: Nexus bumps `indexed_at` on an edit, so a copy indexed after it is Nexus's
answer, this edit or another client's later one, and wins. Comparing with the copy the composer opened on would let a fresh
post's first indexing (the old text) undo an edit made while the card still showed the local copy. A tombstone always wins:
a deletion is read from the content alone, and swapping `[DELETED]` for the edit would show a deleted post with Edit post
in its menu. The banner says "Post updated" with nothing to view; a failure says "Could not update post. Try again." (or
to sign in again) and a retry re-sends the same object.

Differences from the web: no adding, removing or replacing files, no cover change, no editing collections or lock posts;
the tag row is hidden where the web shows it disabled; the edit shows once the homeserver accepted it (as iOS's posts do)
where the web writes its local row first and rolls it back; an article title another client wrote past 100 units opens as
written and may be cut down.

### Drafts

iOS keeps one composer draft per account, which the web does not (its composer state is lost on a reload).
`ComposerDraft` holds the target (a new post, or a reply or repost with the `TimelinePost` it points at), the text, an
article's flag and title, the tags and the half-typed tag. It never holds photos (the scratch directory is emptied at
launch, and a kept original can carry GPS) and is never made from an edit. It is saved when the app leaves the foreground
(`scenePhase` not active: the app switcher, the home gesture, the lock), not per keystroke, as the system ends apps in the
background and an article is up to 50 kB; a crash in the foreground loses what was typed since. `UserDefaultsComposerDraftStore`
keeps it as JSON under `AccountDefaults.composerDraftKey`, so the sign-out sweep removes it with the account's other
defaults.

At the next launch `MainView` reopens the composer that was open, by itself, with the draft (`FeatureFlags.composerDrafts`;
with it off nothing is saved or reopened). It is forgotten when the homeserver accepts the post (right after the PUT of a text post, before its tags; for a post with
photos when the publish returns), on Discard, when an empty
composer is cancelled and when the sheet closes empty; a composer closed with something in it, as when the session ends
under it, keeps what was saved. A composer with only photos saves nothing and removes an older draft, so no sheet reopens
empty. A publish cut short by a kill reopens too: if the PUT had landed, Post makes a second post that the user can delete.

### Settings and mutes

`PreferencesModel` keeps the toggles and the mute list on the device and mirrors them the way the web does.
`settings.json` holds the notification and privacy toggles only, with a version and an `updatedAt` stamp: on sign-in
and foreground the newer document wins (a higher version, or the same version with a newer stamp), and a full-document
push carries a remote-only `moderationBot` so it is never erased. Mutes are one object each under `mutes/`, and the web
leaves them out of the document (`SettingsNormalizer.to`), so a mute never touches the stamp: it would make a device
with stale toggles look newer than the one that just changed them, and the next sync would push the stale ones back.
The sync takes the `mutes/` listing as the truth except for the targets the viewer muted or unmuted since it started
reading it, in flight or already written: the listing predates those, and their own write confirms or rolls them back.
The notifications read mark is shared the same way: `/priv/app.pubky/v1/last_read.json` (`PubkyAppLastRead`, Unix ms) is
what the web's `markAllAsRead` writes and its bootstrap reads. `NotificationsModel` reads it when it loads, on refresh
and when the app comes back to the foreground, and keeps whichever mark is later, its own (`UserDefaults`) or the
homeserver's. Opening the list writes the newest notification's timestamp, unless the homeserver's mark is already
later or cannot be read; a failed read or write keeps this device's mark for the next one to carry. The web only reads
the mark when it starts, so a list cleared here clears there on its next load. `settings.json` lives at
`/priv/app.pubky/v1/settings.json` and mutes at `/priv/social/v1/mutes/{userId}.json`, read and written through the
authenticated session.
Signing out (and launching with no session, or one the homeserver rejected) removes every account's preferences, recent
searches, notification marks, profile marks and saved composer draft, and the saved flagged users, from `UserDefaults`
(`AccountDefaults` names the keys), next to the Nexus cache, and empties the scratch directory of photos (`MediaScratch`,
emptied at every launch too): nothing recorded for an account stays on the device. The next sign-in reads the toggles
and mutes from the homeserver again.

### Profile editing

Edit profile (web `/settings/edit`, `useProfileForm` in edit mode) opens from the own profile's Edit profile pill and
Add Link, and from Settings ▸ Account. Each push gets its own `EditProfileModel`; `ProfileFormRules` holds the web's
rules (lengths in code points, the X handle rewrite, the URL scheme check, the Add link dialog). The refusal to recreate
a deleted profile below is for edits: the onboarding's create mode writes the first file (see "Sign-up and onboarding").

- **Seed.** The form is filled once, for display and to tell an edit from an untouched field: from a fresh cached user,
  else one fetch (falling back to a stale cached copy only when it fails), with the profile saved this session laid
  over it. The seed runs in a task the model keeps, so a screen that leaves mid-fetch does not stop it and a `.task`
  that runs again never seeds over edits.
- **Avatar.** A pick (the photo picker, HEIC as JPEG) is downsampled to at most 2048 px with its orientation applied,
  and the picked file deleted (`AvatarCrop.downsample`); TOCropViewController crops a square from that, written as JPEG
  or PNG into the scratch directory (`AvatarCrop.square`). Save waits while a pick loads or a crop is written. The save
  uploads the crop like a photo (`MediaWriteService.uploadImage`: prepared again, blob, file record) and writes its file
  URI as `image`.
- **Save** (web `ProfileApplication.commitChanges`, pubky-app #2709). It sends only what changed against the seed
  (`EditProfileModel.changes`, web `getProfileChanges`): the name and bio when they differ, the links when the rows were
  edited and save something else, the image only when the avatar was picked or deleted. Holding the session's profile
  lock (`LocalProfileModel.withWriteLock`, web `withProfileLock`), so two saves from two forms never read the same copy,
  it reads `profile.json` fresh, applies the changes to it, and PUTs the result: the status and
  every field the form left alone stay as the homeserver has them (except an empty `image`, which is left out, where the
  web passes it to specs and its save fails). A failed or unreadable read sends no `profile.json`; a 404 (a deleted
  profile) is refused rather than recreated. The messages are the web's: "Session expired. Please sign in." (no session,
  401), "Could not save profile" (403), "Could not update profile" (anything else, the 404 included). No retry, no
  rollback: a picked avatar's blob and file record go up before the lock and the read, as on the web, so they stay after
  a failed read or PUT, and "Try again!" uploads it again.
- **Lifetime.** The save runs in a task the model keeps, inside a background activity, and reports through `MainView`
  ("Profile updated", then the profile) after the screen is gone too. Only the background time running out cancels it,
  before the PUT. One session read per save (`pinned()`).
- **Local profile.** `LocalProfileModel` (one per signed-in session, in the environment) records the `profile.json`
  that was sent and lays its name, bio, links and image over the viewer's details everywhere: cards, avatars (the
  uploaded file for a new picture, the initial after a removal), the profile and the next form's seed. An untouched
  avatar keeps this session's file only while the published image is still that one (the web's local avatar stays
  until its own next avatar change, even when the picture was changed elsewhere). It drops the viewer's user cache
  entries so the next read goes to Nexus. Unlike the web's local user row (IndexedDB, reconciled with Nexus) it is not
  persisted and has no expiry: an accepted difference, since iOS has no local user database.

### Profile status

Setting a status (web `StatusPickerWrapper`, `useProfileActions.onStatusChange`) is on the own profile: the header ends
with a button showing the status's emoji, its text and a chevron, which opens a "Select Status" sheet with the eight
predefined statuses (a check on the current one) and a custom field ("Add status", cut to the specs' 50 UTF-16 units
like the web's `maxLength`). Choosing one closes the sheet and saves; Done on the keyboard saves the custom text,
trimmed. Behind `FeatureFlags.profileStatus`; with it off, the profile shows the status line below.

- **Reading** (`ProfileStatus`, web `parseStatus`, shown on every profile whatever the flag). A predefined key reads as
  its emoji and label (`away` is "🕓 Away", `loading` is read but not offered); in anything else the first emoji
  (`EMOJI_REGEX`: a flag, or a pictograph with skin tones, variation selectors and joined pictographs) is the status's
  emoji and the text is the rest, trimmed, or "No Status" when nothing is left; text without an emoji is a text-only
  custom status. No status, or `noStatus`, shows no line. Only a predefined key selects its option in the sheet.
- **Save** (`ProfileStatusModel`, web `commitUpdateStatus`). It takes the session's profile lock (the one Edit profile
  saves and the account deletion take), reads `profile.json` fresh, changes only `status` and
  PUTs the result, so the name, bio, links and image stay as the homeserver has them; the PUT is not recorded in
  `LocalProfileModel`. A failed or unreadable read sends nothing; a 404 (a deleted profile) is refused rather than
  recreated. The messages are the web's: "Could not update status. Try again." (anything but the next two), "Cannot
  update the status of a deleted profile" (404) and "Could not load profile. Try again." (no session), shown in the
  profile-error banner; a success shows nothing. Overlapping choices wait for the lock and are written in order, and a
  failure does not stop the next.
- **What shows.** The status being written shows at once. Once saved it shows until Nexus serves a profile indexed
  after the one it was chosen over (`ProfileStatusModel.saved`, compared by Nexus's own `indexedAt`, never the device
  clock), so a status set on another client since then wins. The saved status lives in `ProfileStatusModel` and not in
  `LocalProfileModel`, whose "Local profile" entry lasts the session with no reconcile: a status stored there would hide
  a status set elsewhere for the rest of the session, and an Edit profile save would do the same.
- **Differences from the web.** No emoji-picker button: the iOS keyboard has its own emoji key, an emoji typed anywhere
  in the field is the status's emoji (as `parseStatus` reads it), and the 50-unit cap counts the emoji, so a save never
  exceeds specs' 50 characters (the web caps the text alone and can fail). A failed save rolls the shown status back,
  where the web's picker keeps its `localStatus` until the next reload; and where the web keeps its local row until
  Nexus confirms the same fields or for 5 minutes, a saved status here gives way to the first newer Nexus profile, so two
  choices made before Nexus indexes the first can show the first for a moment. "No session" is a Keychain miss, mapped to
  the web's "Could not load profile. Try again.". The line under another profile's pills stays (an existing iOS layout),
  now read by `parseStatus`; the web shows the emoji beside the name with a tooltip, and in post headers, which iOS does
  not.

### Deleting the account

Settings ▸ Account ▸ Delete Account (web `DialogDeleteAccount`, `useDeleteAccount`, `ProfileApplication.commitDelete`)
opens a bottom sheet: "Delete Account", "Are you sure? Your account information cannot be recovered.", the destructive
confirm and Cancel. Behind `FeatureFlags.accountDeletion`; with it off the row stays the disabled "coming soon" button.
It deletes the app's data on the homeserver; like the web it deletes neither the homeserver account nor the key, and
then signs out.

- **Lock and cache.** `DeleteAccountModel` runs the deletion in a task it keeps, inside a background activity, holding
  the session's profile lock from start to end: a status write or profile save already in flight finishes first, and one
  made during the deletion waits, then reads a 404 and is refused (nothing recreates `profile.json`). Inside the lock the
  Nexus cache is wiped first (the web's `LocalProfileService.deleteAll()`), then the files go. One session read.
- **Listing** (`AccountDeletionService.listAll`). Every file across all four app trees (`/pub/pubky.app/`,
  `/pub/social/v1/`, `/priv/social/v1/`, `/priv/app.pubky/v1/`) is listed through the authenticated session (`session.listAll`),
  paginating 500 entries at a time so private trees are included too. A 404 is an empty directory. A URL outside the
  owner's app trees stops the deletion before the first DELETE.
- **Order** (`deletionOrder`). Drop both `/pub/social/v1/profile.json` and `/pub/pubky.app/profile.json` to the very end
  (deleting `/pub/pubky.app/profile.json` before `/pub/social/v1/profile.json`), sort the rest by UTF-16 code units
  (JavaScript's `sort()`, not Swift's scalar order) and reverse it. Tags go before posts and newer posts (replies) before
  older ones (their parents), because Nexus keeps a deleted post that something still points at as a tombstone.
- **Deleting.** One DELETE per file through the held session, up to 3 attempts 500 ms × attempt apart, a 404 counting as done; the
  last error stops the deletion. Progress is the web's `Math.round(done / total * 100)` with `profile.json` in the
  total, and the confirm reads "Deleting... N%" with both buttons off and the sheet undismissable while it runs.
- **Ending.** Success calls `AppSessionModel.signOut()`, so the app shows the sign-in screen, and the dialog stays busy
  until then. A failure shows "Failed to delete account. Please try again." at the top of the sheet and the button is
  ready again; nothing is rolled back, and a retry lists what is left. If the background time runs out the deletion
  stops before its next DELETE and reports the same failure.
- **Differences from the web.** The listing is checked, where the web trusts the homeserver: a URL outside the app
  trees stops the deletion before the first DELETE, and a page whose last URL was a cursor before ends that tree's
  listing. The failure shows in the sheet, because
  the app's banners are underneath it. After a deletion the app shows the sign-in screen, as Sign out does; there is no
  "See you soon!" page. Writes made outside the profile lock (a settings sync or a mute in flight, an avatar uploaded
  before an Edit profile save takes the lock) can land after their file was listed or deleted, as on the web; the sheet
  covers Settings, so none can start once the deletion runs. Others' replies and tags on your posts still make Nexus
  keep those posts as `[DELETED]`.

### Reports, feedback and moderation

Three web features sit behind a `FeatureFlags` constant each: `reportPost`, `sendFeedback` and `moderationBlur`. With
one off, its entry points are not drawn (or, for the drawer's Feedback card, stay the picture they were) and nothing
blurs, whatever the Privacy setting says.

- **Report a post** (web `DialogReportPost`, `useReportPost`). "Report post" in the More menu of somebody else's post
  (`PostMenuActions.canReport`: not your own, not a deleted one, whatever the kind, as `usePostMenuActions`; collection
  cards draw no menu on either app) opens a sheet. Entry points call `\.support` and `MainView` presents it from
  `SupportPresenter`, the composer's pattern. Steps: one of nine issues (`ReportIssue`: the web's ids, labels and order),
  a reason (the field stops at 1000 UTF-16 units; the counter counts code points, like `getCharacterCount`), then "Report
  Sent". The report is one POST of `{pubky, postUrl, issueType, reason, name}`: the viewer's key and profile name,
  `PostMenuActions.link`, the issue and the trimmed reason. A refusal shows the route's message under the field and keeps
  the text; a second tap while sending does nothing. Copyright Infringement sends nothing: the sheet closes and the web's
  `/copyright` opens through `openURL`, so "Leave Pubky?" asks while that setting is on.
- **Feedback** (web `DialogFeedback`, `useFeedback`). Settings ▸ FAQ has the web's Feedback section between the FAQ and the
  User Guide, and the discovery drawer's Feedback card opens the same sheet. The text field, a counter once something is
  typed, a Send button that appears with the first non-blank text, and "Feedback Received". Closing with unsent text asks
  "Do you want to close it?". One POST of `{pubky, comment, name}`.
- **SupportService.** `POST <web>/api/report` and `/api/feedback` through the app's `HTTPClient`, the origin of the
  og-metadata proxy. The routes file the message in Pubky's support desk (Chatwoot) with a server-side token, so the app
  holds no support credential. One POST with `Content-Type: application/json` and nothing else: no cookie, session or
  auth, no retry, no queue. A 2xx is sent. Otherwise the message is the route's `error` string, else "Request failed with
  status <n>", and a request that gets no response shows the form's own fallback ("Could not submit report. Try again.",
  "Could not submit feedback. Try again."). With no profile name known the sheet asks Nexus once (`ViewerNameLookup`), then
  says "Could not load profile" and sends nothing. What leaves the device is declared in `PrivacyInfo.xcprivacy`
  (`NSPrivacyCollectedDataTypeCustomerSupport`). Fixture runs always get a fake web app, also with `-uiLiveViewer`, so a
  simulator run never files a real report (`-uiFailSupportRequests <n>` refuses the first n).
- **Moderation** (web `detectModerationFromTags`, `ModerationController`). A post, collection or profile the moderation
  account tagged with a moderated label is blurred while "Blur censored posts or profile pictures" is on, until the viewer
  taps it. `ModerationRules` is the web's detection: a tag whose label is in `moderatedTags` (exactly) and whose taggers
  include `moderationId`. Both are production's values, compiled into `AppConfiguration` and checked against the web
  app's runtime config by `WebAppLiveContractTests`. `ModerationModel` (one per session, in the environment) answers
  `isBlurred` for posts and `isAvatarBlurred` for profile pictures and remembers what the viewer showed, for the session
  and wherever the same post or profile is drawn. A blurred post shows `ModeratedContentView` ("Post content moderated."
  or "Collection content moderated.") in place of its text, media, link preview, article or collection card, builds
  none of it (so fetches none of it), and keeps the header and actions; a quote and the preview of its original blur on
  their own. VoiceOver reads only the placeholder, and the composer's preview of a moderated reply parent or repost
  original says the same.
- **Profile pictures.** Avatars are drawn from details, which carry no tags, and cached pages return no user read, so
  `ModeratedUsers` keeps the flagged profiles apart, like the web's `moderation` table. `NexusRepository` tells it which
  users it decodes are flagged (through `remember`), avatars observe it (a flag that lands later reaches the avatars
  already on screen), and every change is written to `UserDefaults` at once, so a relaunch that shows cached pages still
  blurs. A user the moderator no longer flags is dropped. A blurred picture gets the blur, an eye-off icon and a tap
  that shows it without opening the profile; only a blurred one takes the tap. Sign-out removes the saved set with the
  account's other defaults (`AccountDefaults`), as the web's logout empties its table; the set in memory stays until the
  app quits, since it belongs to the app's one repository, and is saved again by the next record.
  With the flag off the live repository is given no registry, so nothing about flagged users is kept.

Deliberate differences from the web:

1. There is no "Report user": the web has none.
2. Copyright Infringement opens `https://pubky.app/copyright` through `openURL` instead of routing inside the app, as iOS
   has no copyright form.
3. Errors show under the field in the sheet and are announced, instead of a toast. A request with no response shows the
   form's fallback where the web shows the browser's fetch error.
4. When no name is known for the viewer yet, Nexus is asked once before "Could not load profile" (the web reads its local
   database only).
5. The viewer's own plain repost keeps its menu on the repost (the existing iOS rule), so it offers no Report; on the web
   its menu acts on the original. Open the original to report it.
6. The forms are sheets with the web's steps and copy; the web's button variants map to `PubkyButtonStyle` (`default` to
   `.action`, `outline` and `dark-outline` to `.outline`, `secondary` to `.secondary`).
7. The drawer's Feedback card keeps its inbox icon (Figma) where the web shows the viewer's avatar.
8. Showing a blurred item lasts for the app session, in memory, for posts and profiles; the web keeps it in IndexedDB until
   its next sync of that item blurs it again.
9. Moderation is read from the tags Nexus returns now: a post or profile the moderator untags stops blurring when Nexus
   says so; the web keeps its record forever.
10. The moderation account and labels are compiled in (production's values); the web reads them at runtime. The live test
    catches a change, which then needs an app update.
11. A blurred profile picture has no VoiceOver control (the web's overlay is a focusable button): avatars are hidden from
    VoiceOver in this app and say nothing, so a blurred one hides nothing from it, and the author button keeps its one
    action, opening the profile.
12. The blurred collection is a plain placeholder card, without the web's skeleton bars.
13. A sign-out removes the saved set of flagged users, but the set in memory stays until the app quits, and the next record
    saves it again, so a relaunch after signing back in still blurs a flagged user's cached avatar. It holds only the
    moderation account's public flags, the same for every account.
14. The onboarding's follow suggestions show a flagged profile picture unblurred, where the web blurs it: the onboarding
    is drawn before `MainView`, so no `ModerationModel` reaches its avatars, and its reads skip `remember`.

### Feature flags for bookmarks, feeds and collections

Bookmarks, saved feed writes and collection writes sit behind `FeatureFlags.bookmarks`, `customFeedWrites` and
`collectionWrites`. With a flag off what the user can do is what they could before: the card's save pill is inert,
Create Feed and New Collection are the disabled "coming soon" elements, collections cannot be deleted. Five changes are
not behind a flag: a saved feed's tab is selected by its id (see "Saved feeds"), a cached `CustomFeed` now holds its
config (an older entry reads as a miss), `counts.collections` is decoded when Nexus sends it, a deleted collection's
card says it is a collection, and a post page without a reply bar (a collection, a deleted post) keeps the floating
bar's room under its last post.

### Bookmarks

A bookmark is one private object per bookmarked post, `PUT /priv/social/v1/bookmarks/{hash(uri)}.json`, built by
`v1CreateBookmark` (the id is the hash of the canonical v1 post URI; deleting cleans up both v1 and legacy bookmark
paths via `v1DeletionPaths`). Because bookmarks are private in social v1, Nexus no longer indexes them: `NexusRepository`
lists `/priv/social/v1/bookmarks/` through the authenticated session, extracts target URIs, and hydrates the posts via
`v1/stream/posts/by_ids`. The save pill on every non-collection card opens the web's "Save post" sheet, whose first row
is Bookmarks; following a collection is bookmarking it, so the collection page's Follow / Unfollow is the same toggle
with other copy ("You are now following this collection."). The pill acts on the card's own post, not the displayed
original of a flattened repost.

`BookmarkModel` (one per session, in the environment) lays the viewer's choices over Nexus:

- **Toggle.** The choice is set before the request starts and put back if the homeserver refuses, with the web's "Could
  not add bookmark" / "Could not remove bookmark"; one toggle runs at a time per post. The choice holds for the session,
  like `FollowModel`'s overrides, so a stale Home card (`bookmark: nil`) and a fresh Bookmarks card agree. Difference:
  the web writes a local row first and, when the sync fails, keeps the bookmark "on this device"; iOS has no persisted
  rows, so a refused write is rolled back. A change made on another client meanwhile shows after the next launch.
- **Lists.** Bookmarks drops a post the viewer unbookmarked, but only once its Save post sheet closes (the web's card does
  not move while the picker is open); a bookmarked collection is not in Bookmarks but in Followed Collections (the web
  filters `kind: collection` out of the bookmark stream). A post just saved is listed on top of Bookmarks for up to 15
  minutes, until Nexus lists it.
- **Count.** The Bookmarks card shows the cached `counts.bookmarks` plus the viewer's toggles (collections excluded) for 15
  minutes after the last one, then Nexus's. The web has no such window (its next Nexus read replaces the local ±1).
- **Caches.** An accepted write drops the post, the viewer's profile and both bookmark lists.

Sheets report inside the sheet: the app's banners sit behind a sheet, so Save post shows its own banner at the bottom,
where the web's toasts float over its dialogs, clear of the sheet's Close button and rows.

### Saved feeds

A saved feed is `/priv/social/v1/feeds/{hash(config)}.json`, built by `v1CreateFeed` and read/deleted through the
authenticated session (delete removes both `/pub/social/v1/feeds/{id}.json` and `/priv/social/v1/feeds/{id}.json` via
`v1DeletionPaths`). The id hashes the feed's config
only, so a new name or icon keeps the file and a changed config is a new one. `CustomFeed` keeps its config exactly as
the homeserver has it (`CustomFeedConfig`: raw reach, layout, sort, content, post and profile tags), and the tab filter
is derived from it with the same lenient mapping as before; the cache holds the config, and an entry cached before it did
reads as a miss.

- **Rules.** `CustomFeedRules` is the web's `FeedNormalizer` and `FeedValidators`: tags trimmed, lower-cased,
  deduplicated, always an array; profile tags sorted, left out when empty; the icon coerced to `activity` when specs would
  refuse it; "At least one tag is required", "Maximum 5 tags allowed" and "Profile tags are not supported for this feed
  reach".
- **Writes.** `FeedWriteService` PUTs a new feed; an update with the same id PUTs the same URL, and one with a new id PUTs
  the new file and then DELETEs the old one, its failure ignored (the old file is the one the listing found, `existing.id`;
  the web re-derives a hash id on read). Delete is a DELETE without a question. Writes are not optimistic: the tab appears
  when the PUT succeeded, which is what the web user sees too, since its dialog covers the strip until it closes.
- **List.** `CustomFeedsModel` upserts by the written id (the same config created twice is one tab, and an edit can land
  on another feed's id) and caches the list. A listing that began before a write may predate it, so `fetch` drops its
  result and writes the list back to the cache, which the listing had overwritten (a 404 included).
- **Selection.** The selected tab is the saved feed whose id was chosen (`HomeTimelineModel.selectedFeedID`), as the web's
  route `/feed/<id>` selects it, not the first whose filter equals the list's: two feeds can list the same posts (layout
  and profile tags are not in a filter), and a feed can equal the drawer's filter. Tapping a feed whose filter is already
  shown moves only the selection. This is not behind a flag.
- **Form.** Create Feed and the pencil on the selected tab open the web's dialog as a sheet. Differences: no icon picker
  (new feeds get `activity`, an edit keeps the stored icon); "Tagged as" cannot be authored, since Home has no profile-tag
  reach, but a Tagged-as feed made elsewhere is edited with its profile tags kept; a reach or content the form has no entry
  for shows as "Unsupported (set elsewhere)" and is written back as it was (a sort or layout the menus have no entry for
  starts from the default, and an edit writes that); the Layout field is written for the web's sake but iOS shows every
  feed in one column, so the web's layout hint is left out; no tag suggestions, as in the composer.

### Collections

A collection is a post of kind `collection` whose `content` is the JSON envelope `{name, description, items, cover_image,
layout}`, `items` being member post URIs, newest first. `CollectionRules` is the web's `CollectionPostContent`: trimming,
deduplication, the `pubky`/`http`/`https` scheme check, an unknown layout becoming Cards (`grid` on the wire), lengths in
Unicode scalars as specs counts them, and the web's messages. The JSON itself is written by Rust (`create_collection_post`,
`edit_collection_post`), never by Swift, so its key order is serde's.

- **Create.** `CollectionWriteService` uploads the cover first (a blob, then its file record: `cover_image` is the file's
  URI), then PUTs the post. Nothing is rolled back when the post is refused, as on the web. The rules run before the upload,
  so a form they refuse uploads nothing.
- **Membership.** Adding or removing a post reads the collection fresh from the homeserver, changes its members and PUTs it
  back under the same id through `edit_collection_post`, which replaces only the content: the kind, a `lock` and anything else
  iOS does not model stay. Nothing is sent when the fresh read already has the change. Difference: the web reads its local
  row; iOS has none, and Nexus lags (a second add read from there would drop the first).
- **One at a time.** Every collection write of a session, deleting included, runs under one lock
  (`LocalCollectionsModel.withWriteLock`), so two quick toggles read each other's result and a DELETE never lands between a
  write's read and its PUT (the late PUT would bring the collection back).
- **Overlay.** `LocalCollectionsModel` keeps, for the session, the envelope last written for each collection (every card,
  list and page shows it whatever snapshot they hold), the posts the viewer added (for the page), the collections created
  this session (still listed after Home returned them but the collections list has not reloaded) and the ones deleted. It
  has no reconcile and no expiry, as `FollowModel` and `TagModel`. `ownCollections` is the one source for My Collections,
  Save post, the pill's saved state and New Collection's intro, and the collections list is loaded when the session starts,
  so a card of a post already in one of them shows saved at launch.
- **Counts.** A post's `counts.collections` shows the viewer's change for five minutes after their last write on that post
  (the web's `recentCollectionCounts` window), then Nexus's: the displayed count ±1, never below 0, for each post a write
  adds or drops and only when the write changed the envelope.
- **Save post.** The sheet lists the viewer's collections under Bookmarks with a spinner, a check, "Loading
  collections..." and "Load more", and a "New Collection" field that makes a collection of Cards holding the post. When
  the session's load of them failed or is still running, the sheet loads them again as it opens (the web's picker reads
  them each time) and says "Failed to load collections." when that fails. The pill is `SquareLibrary` in brand colour
  when the post is bookmarked or in one of the viewer's collections, in the foreground colour when only others'
  collections hold it, with the count next to it. The web's "Also in collections:" sample (a separate Nexus stream) is
  not there.
- **New Collection.** From the Collections screen: the first-time intro, then the form (title, description, layout, background
  image), with the web's copy and cover checks (an image, at most 20 MiB). A picked original is deleted when replaced, removed,
  discarded and after a save, and a pick that lands after a newer pick, Remove image, a discard or a save started changes
  nothing.
- **Delete.** The page of the viewer's own collection has Delete, which asks ("Delete collection?") and then sends the
  same DELETE as for a post; Nexus keeps a tombstone when something points at the collection, whose card says "This
  collection has been deleted by its author." The page is left with the haptic and the announcement "Your collection has
  been deleted"; the web toasts and opens /collections, and a refused delete shows the existing write-error banner instead of
  "Failed to delete collection. Please try again.", as posts already do. The cover file stays on the homeserver; the web
  deletes it.
- **Not there.** Editing a collection's name, description, cover or layout, reordering, "Add content" on its page, the context
  button on /collections and sharing it; layouts other than one column.

### Cards as buttons

A post card is a `Button` (`CardOpenButton`) laid behind its content, so VoiceOver, Switch Control and Full Keyboard
Access see "button" semantics and an activation that opens the post; the author, links, hashtags, tag chips, pills and
the menu are siblings above it, never nested inside it. A tap gesture on the card's content (`tapOpens`) backs it up for
touches on selectable text, which would otherwise never reach the button behind; it stops short of the tag editor and the
pills, so a control that changes the view under the finger (the tag editor's "+") cannot also open the post. The same
applies to collection cards and to the repost preview (which opens the original).

## Binary uploads

Photos, avatars and collection covers use one social v1 file per attachment. Videos, audio and documents use the
same path when `postFileAttachments` is enabled. The app computes the BLAKE3 hash with `v1CreateFile` and stores
the bytes at `/pub/social/v1/files/{hash}.{ext}`. Identical files can share a URI. The post, profile or collection
references that URI after upload.

**Order and routing**. `MediaWriteService` pins the login once with `SocialWriteService.pinned()`. Before sending
anything it prepares the originals, computes each file URI and builds the post in attachment order. At most two
uploads run at once. Each runs a HEAD followed by a PUT through the held session. The SDK routes both to the
homeserver that issued the session, even if the owner's PKARR record changes. A direct PubkyTLS endpoint is
sufficient. The app no longer needs its own HTTPS lookup, host policy or pinned roots. Account deletion likewise
uses the held session for directory listings (`session.listAll`, see Deleting the account).

**The HEAD**. `SocialWriteService.mediaFilePresence` uses the SDK's authenticated existence check. Only 404 and 410
establish absence (previously only 404 did). A successful response or an inconclusive check protects the file from
rollback. Cancellation or a login change between the check and upload stops the PUT. The check and the write are
separate requests. If another device stores the same file between them, a subsequent rollback could delete it.

**The PUT**. `SocialWriteService.putMediaFile` calls `put_file` once per attachment. Rust reopens the staged file
for each send and streams the bytes from disk. Earlier hashing still loads the whole file into memory. The crate's
`v1_create_file_from_path` gives the same descriptor from a path without doing that, and can be cancelled; it is for
Android's uploads (`android/README.md`, "Attachments"), and iOS still hashes in memory. The homeserver infers the content type
from the bytes and path. The watchdog allows 60 seconds for the first body poll (including PKARR and connection
setup), 60 seconds between polls and 60 seconds for the response after the last byte. The crate checks the final URL
after the request, so it can detect a changed destination only after a redirect has been followed.

`BlobTransportError(sessionFailure:)` maps 507 to the storage-limit message, a refused grant to a lost session,
and a retryable 401 to “try again”. A failed file upload stops the publish and leaves other uploads in place.
Once all uploads succeed, the app sends the post, then its tags.

**Rollback and retry** follow the result of the post PUT.

- A definite rejection on the first attempt (4xx except 408, a 507, or nothing sent) triggers best-effort deletion
  of files the HEAD found absent. Each file gets up to three DELETE attempts with 500 ms × attempt backoff.
  A 404 counts as success. The app removes a file from its local table only after successful deletion.
- With no status, a 408 or another 5xx, the post may already be stored. The composer keeps the post and its
  uploads. Retry sends the same post without uploading again. A retry never rolls back the files, even if the
  homeserver rejects it.

The app checks cancellation before every HEAD, PUT, tag and rollback DELETE. Closing the sheet or running out of
background time cancels the in-flight call. Data already stored stays in place.

**Image preparation** (`ImagePreparer`, web `stripImageMetadata.ts`, with ImageIO instead of a canvas). The type is
read from the bytes: JPEG, PNG, GIF, WebP or HEIC/HEIF; anything else is refused, and so is an original over 20 MiB.
A GIF is uploaded unchanged, as on the web, and refused over 5 MiB. An animated WebP is refused (keeping its frames
would need the web's chunk stripping). Everything else is drawn from its primary image into an 8-bit sRGB context with
its orientation applied, and written with no source property (no EXIF, GPS, TIFF, IPTC or XMP, and never the source's
colour profile, which can name the device): PNG stays PNG, HEIC/HEIF or WebP with transparency becomes PNG, the rest
JPEG (ImageIO cannot write WebP). The longest edge steps 2048 → 1536 → 1280 → 1024 → 768, never upscaled, with JPEG
qualities 0.82 → 0.52 at each edge, and the first result of at most 5 MiB wins. The photo picker hands HEIC and
ProRAW over as JPEG (`.compatible`).

**Video, audio and files** (`postFileAttachments`). With the flag off the composer attaches photos only: Add image is
a plain photo button, the photo picker shows photos, and anything else is refused. With it on, Add image is a menu with
Photo Library (photos and videos) and Choose File (`fileImporter`), the two items iPhone Safari offers for the web's
file input. There is no Take Photo or Video: the app has no camera.

The types are the specs list (`AttachmentTypes`), each matched by exact `UTType` and sent under the MIME name browsers
use. Never by conformance (`.md`, `.swift` and `.csv` conform to plain text, and the web refuses them) and never by
`preferredMIMEType` (iOS says `audio/vnd.wave` for a WAV and `text/javascript` for JavaScript, neither of which specs
takes). Left out are `application/octet-stream`, `application/x-www-form-urlencoded` and `multipart/form-data` (no iOS
file type maps to them; the octet-stream type is `public.data`, which would admit everything), `application/xml` (XML
goes as `text/xml`, what browsers send) and `image/svg+xml` (iOS has no SVG sanitizer, and the web sanitizes before it
uploads). QuickTime, M4V, M4A, HEIC and Markdown are not specs types, so they are refused, as on the web. The
"Supported:" line lists the types the composer takes, in specs order and the web's format.

The add-time checks are the web's, in its order: a slot (`ComposerModel.addPicks`: a refused file takes none, and the
rest of a pick is not examined once ten are in), the type, then the size (`AttachmentIntake`), images at most 20 MB and
any other file at most 100 MB (specs `maxFileSizeBytes`), with the web's copy ("File exceeds the 100MB limit."). A
file from Files is checked by its name and size before it is copied (`AttachmentPick.document`), as the web checks
`File.type` and `File.size` when it is picked, and again after the copy by its bytes. `fileImporter` selects by
conformance (Markdown is plain text, so Files lets it be chosen), and the exact-type check on the name then refuses
what the table does not name. An image under any allowed name is sanitized like a photo (the web sniffs magic bytes too,
and HEIC is sanitized where the web uploads it as named), so it becomes an `image` post, where the web takes the kind
from the name's type first. An SVG or an animated WebP under any name is refused: the web sanitizes and posts them, iOS
can sanitize neither, and uploading them raw would send what the web strips. Everything else is uploaded byte for byte
under the file's own name (the file record's `name`) and its table MIME type. A pick refused only after it
loads (a failed copy, an image's bytes over 20 MiB, an SVG or an animated WebP under another name) held its slot
meanwhile, since iOS knows only the name and the size when it is picked, and its line comes after the pick-time ones in
the message. A file that cannot be loaded or converted has iOS's own line, "A file could not be loaded."

A video from Photos is a QuickTime movie, which specs has no type for, so `VideoRemuxer` exports it as an MP4 with the
passthrough preset: the same tracks in another container, nothing re-encoded. The export carries
`AVMetadataItemFilter.forSharing()`: without it the movie's location survives into the MP4, with it the output has no
metadata items. Every Photos video is remuxed, an MP4 too, so every one loses its location and device; a file from
Files is uploaded as it is, as on the web, and a `.mov` from Files is refused. The size is checked before the remux,
the one costly step, and the MP4's after it. On iOS 17 the export cannot be cancelled (`AVAssetExportSession` is not
`Sendable`), which that check bounds.

The bytes are mapped for the hash (`BlobFile`) and streamed for the PUT, so neither holds a copy of a file of up to 100 MiB.
What still copies is `createBlob(author:data:)`: UniFFI lowers the `Data` into a `[UInt8]` and Rust lifts it into a
`Vec<u8>`, so about twice the file is in memory at once, for one file at a time (minting is sequential), in the publish
task. That is accepted until measured on a device; the contingency is a streaming `create_blob_from_file` in the
Rust crate. A publish that outlasts the ~30 s of background time is cancelled and shows the generic copy, with the draft
kept; a browser tab keeps uploading.

A post's images and videos follow the web's default layout (`PostAttachmentsImagesAndVideos`): a single picture whole
at its own shape, at most 384 pt tall, and several in two columns of 208 pt tiles that crop to fill, an odd last one
across both; a card shows four and badges the last with the rest. Tapping a picture opens `MediaViewer`, the web's
carousel dialog: every image and video of the post, swiped through, the card's picture first and then `main` (decoded
at most 2048 px), a "2/3" counter and a close button. A picture zooms with a pinch or a double tap (a `UIScrollView`,
the phone's version of the web's Fullscreen button), and pulling it down at full size closes the viewer.

Tapping a profile's avatar opens `AvatarZoomView` (the web's `AvatarZoomModal`), not `MediaViewer`: the same `AvatarView`
at `min(362 pt, 90% of the width)` over a 60% black backdrop, closed by a tap outside it, with no close button or zoom.

A video or audio file just posted plays from its uploaded file (`MediaAttachmentsView.playbackURL` asks
`LocalPostsModel.localFileURL`), as the web plays its object URLs, and the player is rebuilt when the overlay lets the
file go. A document is still opened from the CDN, since `openURL` refuses `file:` URLs where the web opens a `blob:`
URL. The composer shows a video as a play glyph on black and audio and other files as an icon and their name, not
as players or cards. iOS lists every file that is not an image, video or audio as a row, where the web shows only PDFs.

**Scratch directory.** `MediaScratch` (`tmp/PubkyMedia/`) holds the picks (copied out of the picker), their sanitized
copies and the avatar crops. A picked original is deleted once it is prepared (it can carry GPS); a sanitized file is
kept for retries until the publish succeeds, the photo is removed or the draft is discarded. The directory is emptied
at launch (`AppDependencies.forCurrentProcess`) and at sign-out (`AppSessionModel`), and iOS may clear `tmp` as well.

**Local display.** After a publish the post's photos show, and its video and audio play, from the uploaded files (see
"Local overlay" under Composing), and a saved avatar from its uploaded file for the session (`LocalProfileModel`). `ImageLoader` reads a
`file:` URL only inside the scratch directory and never hands one to its URL session.

## Crash reporting

Sentry (`sentry-cocoa`, pinned in `project.yml`) is the error sink, as on the web. `CrashReporting.start()` runs first
in `PubkyApp.init`, before the dependencies are built, and does nothing unless the build carries a DSN: `SENTRY_DSN`,
written into Info.plist as `SentryDSN`. A DSN can only send events, so `Config/Shared.xcconfig` commits it for Release
builds; Debug builds have none unless `Config/Local.xcconfig` sets one. It also stays off while the process hosts unit
tests or runs a debug fixture, which covers every UI test.

The options keep events to what diagnosing a crash needs: `sendDefaultPii` off, no tracing, no network breadcrumbs and
no failed-request events (their URLs carry homeserver hosts and pubkys), no screenshots or view hierarchy. The app sets
no Sentry user; release-health sessions carry only the random install ID the SDK creates. `beforeSend` and `beforeBreadcrumb` pass messages, exception values, breadcrumb data and extras through
`TelemetryScrubber`, the web's `sentry.utils.ts` patterns: pubky URIs, `_pubky.` hosts and keys, emails and phone
numbers become placeholders, and values under identifying keys (`name`, `pubky`, `author`, ...) are dropped whole.
The callbacks are static nonisolated functions because the SDK calls them off the main thread.

Release builds report under the `production` environment, and a Debug build given a DSN under `debug`. The app
target's last build phase, `scripts/upload-dsyms-to-sentry.sh`, uploads a Release build's dSYMs with `sentry-cli` so
its stack traces arrive symbolicated. It needs `sentry-cli` and an auth token on the Mac that archives (one-time setup
in the script's header); without them it skips with a build warning and never fails the build. Script sandboxing is
off for the app target's Release builds so it can read the dSYM folder and `~/.sentryclirc`.

## Later upgrade path

`AppSession.list` in the crate already pages (`limit`, `cursor`, `reverse` and `shallow`), for the user's own files, and
the account deletion uses it. When a public read gains the same options, the other listings (custom feeds, mutes, which
see at most the first 100 entries today) can page too.
