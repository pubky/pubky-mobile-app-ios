# Architecture

## Layers

```
SwiftUI views ──▶ AppSessionModel (@MainActor, @Observable)
                     ├──▶ PubkyAuthService ──▶ SessionStore (KeychainSessionStore)
                     │          ├──────────▶ SharedPubkyKeys (SharedPubkyKeychain, read-only) ──▶ Ring's keychain records
                     │          └──────────▶ PubkySDKClient (LivePubkySDKClient) ──▶ PubkyCoreKit (uniffi bindings)
                     └──▶ ProfileService ──▶ HTTPClient (URLSession) ──▶ Nexus
Ring's pubkys: RingKeysModel ──▶ SharedPubkyKeys (account names only), ProfileService, PubkySDKClient (profile.json)

Writes:  SocialWriteService ──▶ PubkyAppSpecsKit (objects) + PubkySDKClient (JSON PUT/DELETE) ──▶ homeserver
         MediaWriteService ──▶ ImagePreparer, HomeserverStorageResolver, URLSessionBlobTransport (blobs) ──▶ homeserver
         FeedWriteService, CollectionWriteService ──▶ SocialWriteService (saved feeds; collections, whose cover goes
                                                       through MediaWriteService)
Support: SupportService ──▶ HTTPClient (URLSession) ──▶ pubky.app /api/report, /api/feedback (the web app files them in Chatwoot)
Sign-up: HomegateService ──▶ HTTPClient (URLSession) ──▶ homegate.pubky.app /sms_verification/* (the web's Fair Access)
```

- **Views** render `AppSessionState` and call model methods. No IO.
- **AppSessionModel** owns the state machine `launching | signedOut | starting | waitingForRing | signingInWithRing |
  finishingPrevious | restoring | restoreFailed | unsupportedSession | onboarding | authenticated`. Every transition
  happens on the main actor.
- **PubkyAuthService** owns attempts, the lazy await, the sign-in with a key Ring shares, restore,
  persist-before-publish and sign-out.
- **SharedPubkyKeychain** reads the pubkys Pubky Ring shares through the keychain, and one secret key just in time for a
  sign-in. It has no write API. **RingKeysModel** lists those pubkys on the sign-in screen with their public profiles
  (see "Signing in with a key Ring shares").
- **PubkySDKClient** is the only place that touches the generated bindings. It returns the SDK's raw
  `[flag, payload]` arrays; **SDKResponseDecoder** turns them into `Session`, `URL` or `SDKFailure`.
- **SessionStore** persists `{ schema: 1, strategy: "cookie", pubky, sessionSecret }` in the Keychain
  (`kSecAttrAccessibleWhenUnlockedThisDeviceOnly`), in the app's own access group (see "The entitlement").
- **ProfileService** reads `GET {nexus}/v0/user/{pubky}/details` and builds `{cdn}/avatar/{pubky}?v={indexed_at}`
  only when `image` is non-null.
- **SocialWriteService** builds the objects with `pubky-app-specs` and writes them through the FFI, all but
  `settings.json`, the mutes and `last_read`, which **PreferencesSyncService** writes; **MediaWriteService** adds the attachment
  uploads, whose bytes take their own transport (see "Binary uploads"). Bookmarks, saved feeds and collections add
  their writes as extensions of it in files of their own (`SocialWriteService+Bookmarks`, `+Feeds`, `+Collections`),
  with **FeedWriteService** and **CollectionWriteService** over them.
- **SupportService** posts a report or feedback to the web app's own routes; it is not a homeserver write and holds no
  credential (see "Reports, feedback and moderation").
- **HomegateService** asks Homegate, the web's Fair Access service, whether the phone path is offered here, sends a code
  to a phone number and checks it; it is plain HTTP like `SupportService` and holds no credential (see "Joining through
  Ring").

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
- `auth(url, secretKey)` parses a `pubkyauth://` link, signs an auth token for the capabilities the link names with the
  key, encrypts it and posts it to the link's relay channel. It answers `["false", "Authorization success"]`, or
  `"true"` with `Authorization failure: …` or the secret key's decoding error. It approves whatever the link asks for.
- `getPublicKeyFromSecretKey` answers `{"public_key": <bare z32>, "uri": "pubky://…"}`, with no network.
- A sign-up link is the sign-in link with the host `signup` and `hs` (the homeserver, raw z-base32) and `st` (the invite
  code) after its parameters (pubky 0.10 `append_signup_params`). Ring approves either kind on the same relay channel,
  so the stored cookie flow's await gets the session. That flow has no homeserver, so `/session` resolves the new
  pubky's `_pubky` record through PKARR.

## Execution lanes

Every pubky-core-ffi call runs on a `Thread`, never on the main actor or the cooperative pool. The
`pubky-app-specs` builders (`PubkyAppSpecsKit`) do no IO and run inline wherever they are called; the costliest is
`createBlob`, which hashes the whole file (up to 100 MiB for a video or a document; it copies the bytes into Rust, about
twice the file at a time, and runs in the publish task, never on the main actor):

- **General lane** (`SerialLane`): one thread, FIFO, for the auth calls: `startCookieAuthFlow`, `auth`
  (`approveAuthorization`), `revalidateSession`, `signOut`, and the key derivation `getPublicKeyFromSecretKey`
  (`publicKey`). Nothing else runs here.
- **Homeserver lane** (`SerialLane`): one thread, FIFO, for the data calls: `putWithSession`, `deleteWithSession`,
  `listPublic`, `getPublic`, and the PKARR resolution calls `getHomeserver` and `resolveHttps` (where uploads go).
  Each is PKARR resolution, plus a homeserver round trip for the data calls, with no app-side timeout, and a screen
  can queue many (the custom feeds are one `list` and N `get`s, settings sync a few more), so they must not sit in
  front of a sign-in or a sign-out.
- **Detached workers** (`DetachedBlockingWorker`): one throwaway thread per `awaitCookieAuthApproval`.

The support routes, Homegate and moderation make no FFI call: reports, feedback and Homegate's three routes are
`URLSession` requests through `HTTPClient`, and moderation is computation over the tags Nexus already returns.

Concurrent `block_on` calls on the FFI's multi-thread Tokio runtime are supported, so a blocked await never delays
restore, sign-out or late-session revocation, and a slow homeserver never delays a sign-in.

A job cannot be cancelled once it is queued (nor once it runs), so loops that make many homeserver calls check
`Task.isCancelled` between them: `CustomFeedsRepository.fetch`, `PreferencesModel.syncFromHomeserver` and
`FileDeletionService.deleteFiles`. Signing out removes `MainView`, which cancels the tasks it started; a loop stops
before its next call, writes nothing to the cache, and reports nothing (cancellation is not a failure). The call already
queued or running still completes. The file cleanup of a deleted post runs in the post menu's own task, which leaving
the screen or signing out does not cancel: a sign-out stops it through the file table's generation instead (see
Deleting).

## Sign-in: lazy await

This is the sign-in that hands Ring a link, behind `FeatureFlags.ringDeepLinkSignIn` (see "The deep-link sign-in,
kept"). The sign-in screen's list signs in without it (see "Signing in with a key Ring shares").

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

Sign-up gives it more ways in: dismissing Ring's "Configuring Pubky" or error sheet sends no callback, and a manual return
then starts an await that may never end. Plain sign-in has one too: a sign-in link reaches Ring only when it holds a pubky,
and with none Ring drops it ("No Pubkys exist") and calls nothing back, which leaves the lazy await running.

Never spawn extra workers to bypass the cap, and never claim `Task.cancel()` cancels Rust work.

## Signing in with a key Ring shares

The sign-in screen lists the pubkys Pubky Ring shares through the keychain. A tap on one signs in without leaving the
app: the app starts the cookie flow, approves it itself with the key Ring shares, and awaits the session. Nothing is
sent to Ring. Pubky Ring v2.0 is the first release that shares its pubkys; Bitkit uses the same group.

```
tap ─▶ getHomeserver (homeserver lane) ────────────────────── no homeserver ─▶ "This pubky isn't set up yet"
    ─▶ startCookieAuthFlow (general lane), check the link
    ─▶ read the secret, publicKey (general lane) == pubky ─── no ─▶ "Couldn't use that pubky"
    ─▶ approveAuthorization (general lane) ────────────────── failure ─▶ "Sign-in failed", no await
    ─▶ awaitCookieAuthApproval (detached worker)
    ─▶ session.pubky == pubky ─────────────────────────────── no ─▶ revoke, "Sign-in failed"
    ─▶ persist to Keychain ─▶ authenticated (or onboarding) ─▶ load profile
```

**The records.** Ring (`SharedPubky.m`) writes one generic password per pubky it owns: access group
`KYH47R284B.pubky.shared`, service `pubky.shared.v1`, account `app.pubkyring:<bare z32 pubky>`, data the secret key as
64 lowercase hex characters in UTF-8, `kSecAttrAccessibleWhenUnlockedThisDeviceOnly`, not synchronised. It writes a
record when it saves a pubky and again for every pubky at each cold start, and deletes it first when the pubky is
deleted. Ring hard-codes the group with its team id, so `SharedPubkyKeychain` does too: only a build signed by team
`KYH47R284B` can read it. Any other build gets `errSecMissingEntitlement` (-34018).

**Read only.** `SharedPubkyKeychain` has no add, update or delete. The list asks for attributes only
(`kSecReturnAttributes`, `kSecMatchLimitAll`), never data, so listing reads no secret. Only accounts with Ring's prefix
and a valid z32 pubky are kept, deduplicated and sorted; another app's records in the group (Bitkit's `to.bitkit:`) are
skipped. A miss is an empty list, `errSecInteractionNotAllowed` is `.locked`, and any other status is `.unavailable`,
never a crash. `RingKeysModel` runs the query off the main actor, and shows the empty card for an empty list and for
an unreadable keychain alike: Get Pubky Ring (its App Store page) when `pubkyring://` cannot be opened, Open Pubky Ring
when it can. Ring publishes a pubky when it saves it and republishes all of them only on a cold start, so Open Pubky
Ring shares nothing new when Ring was only suspended.

**Just-in-time read.** `PubkyAuthService.signIn(withRingKeyOf:)` reads the secret of the tapped pubky alone
(`kSecReturnData`, `kSecMatchLimitOne`), after the flow has started, and hands it to the SDK twice: to derive its
public key, then to approve. It is a local of that one function, wrapped in `SharedSecretKey`, whose description, debug
description and mirror are redacted and which is not `Codable`, `Equatable` or `Hashable`. It is never stored, put in
state, an outcome, an error or a log (nothing on this path is logged), or captured by an escaping closure. A Swift
`String` cannot be zeroised, and neither can the copies the keychain, UniFFI and Rust make, so the key stays in freed
memory until it is overwritten. The app's Swift packages share the process with it.

**Validation.** Every app on Ring's team can write to the group, so nothing read from it is trusted:

- the account carries Ring's prefix and a valid z32 pubky;
- the data is UTF-8 and exactly 64 characters of `[0-9a-f]`, else `.malformed`;
- the secret derives the account's pubky (`getPublicKeyFromSecretKey`; a `pubky` prefix on a 57-character key is
  dropped, as some builds of the FFI add one);
- after the await, the session's pubky is the tapped pubky, else the session is revoked.

A read that finds no well-formed record (missing, malformed, locked, unavailable), or a key that derives another pubky,
is `.keyUnreadable`, "Couldn't use that pubky", with no approval.

**The order.** One live attempt at a time and the blocked-worker cap hold as for the deep-link sign-in; the state is
`signingInWithRing(pubky:)`, whose card shows "Signing in…" and Cancel, and the attempt deadline (5 minutes) runs from
the tap.

1. `getHomeserver(pubky)`. A pubky with no homeserver (`.homeserverNotFound`) has no account: `.notSignedUp`, "This
   pubky isn't set up yet", before any secret is read. Any other failure carries on, for the session exchange to
   report. The call is on the homeserver lane, so it can queue behind the list's `profile.json` reads.
2. `startCookieAuthFlow`. The link must be `pubkyauth://signin` with exactly one `caps`, equal to
   `AuthPolicy.capabilities`, or the sign-in fails closed: `auth` signs whatever the link names. The attempt keeps the
   bare SDK link, with no x-callbacks.
3. Read the secret and check that it derives the pubky.
4. `approveAuthorization` with that link only, never one from `onOpenURL` or anywhere else.
5. `awaitApproval`, the deep-link sign-in's await. The poller that `startCookieAuthFlow` spawned delivers the token into
   a one-slot channel, and the relay inbox keeps it, so start, approve, await cannot race.
6. The session-pubky check, then persist before publish, as for every sign-in.

No await follows a failed approval: nothing would answer it, and the await has no timeout and no cancel, so it would
block a worker for good and count toward the cap. A successful approval means the token is on its way, so the await
returns. Cancel and the deadline invalidate the attempt: a step that finishes later returns `.discarded`, and a session
it produced is revoked. `handle(url:)` and scene activation act on `waitingForRing` only, so they never approve or
await for this attempt.

**Capabilities.** The token grants exactly the link's capabilities, `/pub/pubky.app/:rw`, the scope the deep-link
sign-in asks Ring to approve, to this app's flow on the SDK's relay.

**Profile lookups.** `RingKeysModel` looks up each listed pubky while signed out only, concurrently: Nexus's
`/v0/user/{pubky}/details` through `ProfileService`, and for a pubky Nexus does not know, `profile.json` on its
homeserver (`getPublic`), of which only `name` is read. These are unauthenticated public GETs, and nothing is cached for
an account (`NexusRepository`'s cache is not used). They tell Nexus and the homeservers which pubkys sit on this device,
which they can correlate by IP: an accepted trade-off, the same as Bitkit's picker. A generation counter drops a
refresh that a newer one overtook, and a card keeps the profile it shows until a lookup answers. The list is read when
the app reaches the signed-out screen (at launch, after a sign-out), which also looks every profile up again, and
whenever the scene becomes active while signed out, so a pubky Ring adds or deletes shows on the next return to the
app. A return to the app looks up only pubkys whose lookup has not answered yet.

### The entitlement

`PubkyApp.entitlements` (from `project.yml`) lists `keychain-access-groups`
`$(AppIdentifierPrefix)app.pubky.mobile`, then `$(AppIdentifierPrefix)pubky.shared`. The first group is the default for
new items, and `KeychainSessionStore` sets no access group, so the session record lands in the app's own group. With
`pubky.shared` first, the session secret would be written where Ring and Bitkit can read it.
`KeychainSessionStoreTests.sessionRecordStaysOutOfTheSharedGroup` checks the group on the real keychain.

### The deep-link sign-in, kept

`FeatureFlags.ringDeepLinkSignIn` (`false`) hides the "Sign in with Pubky Ring" button, which hands Ring a link
(`PubkyAuthService.beginAttempt`, the x-callbacks, `WaitingForRingView`; see "Sign-in: lazy await"). The code stays
live: `true` shows the button under the list, `handle(url:)` still answers Ring's callbacks, and "New here?" still sends
Ring a sign-up link. In Debug, `AppDependencies.showsRingDeepLinkSignIn` lets a fixture show it (`-uiRingDeepLink`);
Release uses the flag. With the button hidden, a build that cannot read Ring's group (another team, a Ring older than
v2.0) has no way to sign in to an existing account; only "New here?" works.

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
which a launch with no session clears) from the valid check until a session starts, for at most seven days and only for
the configured homeserver. A sign-up attempt that ends without a
session (Ring missing, an error, a cancel, the deadline) comes back to Install with the same code, as the web's Scan page
keeps its code. So does an app the system ended while the user was getting Ring: "New here?" then opens Install directly.
The code goes at the start of any session ("onboarding" or "authenticated"; `FairAccessModel.sessionStarted`, not
"restoring", which a failed restore passes through again) and at Install's Back, the user's own way to a new code. It is
never logged.

**The link.** The pinned FFI only starts sign-in links. `SignupLink` rewrites one into a sign-up link: the host `signup`,
then `&hs=<homeserver>&st=<invite code>` after `caps`, `relay` and `secret`, which are kept byte for byte, and the
x-callbacks after those, in the SDK's order. It refuses any other shape (a different scheme or host, a missing, repeated
or extra key, an empty value, a fragment): an unexpected link is never sent to Ring, and a later SDK that changes the
link has to be looked at, not guessed. `hs` is the configured homeserver (`AppConfiguration.homeserver`, the web's
runtime config and Ring's production homeserver), not Homegate's `homeserverPubky`, as on the web; a Debug build logs a
mismatch. The invite and the homeserver are checked to be characters that need no encoding, so the link survives Ring
decoding it up to three times. `PubkyCoreKitContractTests` runs the real parser over the rewritten link.

**Why the await still works.** Ring answers a sign-up link on the same relay channel as a sign-in link, so the cookie
flow the SDK stored still gets the approval; the lazy await, the deadline and persist-before-publish are unchanged. That
flow has no homeserver, so the session exchange resolves the new pubky's `_pubky` record through PKARR. Ring publishes it
before it asks the user to Authorize, and whether the app's lookup finds it in time is the one assumption a device has to
confirm. If it fails, Continue again with the same code: Ring reuses the pubky it saved under that code and goes straight to
Authorize. If that fails too, the fallback is the grant flow, which binds the session to `hs` with no PKARR lookup and
sends the web's own `signup_grant` link: bump the pin to pubky-core-ffi `cecd67c` and start sign-ups with
`startGrantAuthFlowWithConfig`. It needs a session of a new kind in the store, and it is not built.

**What Ring sends back.** Ring's sign-up error codes (`SIGNUP_FAILED`, `SIGNUP_ERROR`, `OFFLINE`) land in
`.ringDeclined(.unknown)`, "Ring ran into an error while authorizing. Try again from the start.", which Install shows in
the sign-in screen's style, with "Pubky Ring isn't available" and its link when Ring is missing. A cancel says nothing on
Install, as the web's cancels and timeouts are silent, and "No changes were made" would be wrong once Ring has made the
pubky. The notice leaves with Install's Back and with Back out of Fair Access, so it reaches neither the sign-in screen nor
the next code's Install. The capabilities stay `/pub/pubky.app/:rw`, as for sign-in; the web's sign-up adds Locks and Shop
scopes that iOS has no use for. The app never creates or stores a secret key: Ring makes the pubky. It holds one only
for a sign-in with a key Ring shares, and only for that one sign-in (see "Signing in with a key Ring shares").

### A pubky without a profile

After a sign-in or a restore, `AppSessionModel` asks whether the pubky has a profile (web `userIsSignedUp`):
`PubkyAuthService.profilePresence` reads `pubky://<pubky>/pub/pubky.app/profile.json` on the homeserver lane. A file is
`exists`, a 404 (`FFIHTTPStatus`) is `missing`, and anything else, a malformed answer included, is `unknown`.

- `exists` is remembered per account (`profile.exists.<pubky>`, `AccountDefaults`, as the web persists `hasProfile`), so
  it is not read again. The mark goes with the rest on sign-out and at a launch with no session.
- `missing` is the state `onboarding(pubky:)` (web `NEEDS_PROFILE_CREATION`). It has no sign-out, as the web's has none,
  and every launch starts it again until the first profile is saved (after that the pubky has a `profile.json`).
- `unknown` is `restoreFailed("Could not determine the account profile. Try again.")` with Retry, which revalidates the
  session and checks again, and Sign Out. The web retries a restore's read three times; the app reads once.

The wait is "Restoring your session…", for at most 12 seconds (web `bounded`), and then
`restoreFailed("Your session is saved, but account data is still loading. Try again.")`. The read is one task shared by
every Retry until its answer is used: a job queued on the homeserver lane cannot be cancelled, so a Retry waits for the
read already out instead of queueing a second. An answer that arrives after the deadline, or after the session ended, is
dropped (a generation counter, bumped by every wait, by the deadline and when the session ends: a sign-out, or a restore
that finds no session or a rejected one) and writes no mark; the next sign-in reads again. The web moves on by
itself when a late answer arrives; here the next Retry reads the finished answer with no second request, unless that
read failed, which Retry does again.

Nexus learns of a new account from `PUT {nexus}/v0/ingest/{pubky}` (web `NexusBootstrapService.ingest`, best-effort: a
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
- **The sign-up link is the pinned SDK's sign-in link rewritten** (kind `signup`, a cookie flow); the web sends a
  `signup_grant` link from a grant flow. So the app's link carries the x-callbacks (the web sends none and relies on the
  relay), asks for `/pub/pubky.app/:rw` (not the web's app, Locks and Shop), and finds its session through the new
  pubky's PKARR record, not straight on `hs`.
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
- `NexusEndpoints`: URL builders for streams (`v0/stream/posts` with `PostStreamQuery`), post view, user details,
  `bootstrap`, the `by_ids` batch endpoints and the CDN (`avatar/{pubky}?v=`, `files/{owner}/{id}/{variant}`).
- `NexusClient`: typed GET/POST over `HTTPClient` with `NexusError` (`network`, `notFound`, `badStatus`, `decoding`).
- `NexusCache`: actor-backed TTL cache (memory + JSON files in Caches). `localFirst(key, ttl)` answers
  `fresh | stale | miss`; a fresh hit is never refreshed, a stale hit is shown while the refresh runs. TTLs mirror the
  web runtime defaults (`NexusPolicy`: posts and streams 5 min, users 10 min). It also holds the file table in memory
  (see Deleting).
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

## Write side: pubky-app-specs as a second package

Writes need two things: the object to PUT (validated JSON, id, homeserver path) and the transport. Every JSON object
(follows, mutes, tags, posts, file records, `profile.json`, `settings.json`) goes through pubky-core-ffi's
`putWithSession` / `deleteWithSession`, exposed through `PubkySDKClient`. Blob bytes are the exception: the FFI PUTs
text only, so they take `URLSessionBlobTransport` (see "Binary uploads"). The objects come from `pubky-app-specs`,
wrapped by UniFFI in `Packages/PubkyAppSpecsKit` (`createFollow`, `createMute`, `createTag`, `createPost`, `createUser`,
`createBlob`, `createFile`, `articleContent`, `editPost`, `createBookmark`, `createFeed`, `createCollectionPost`,
`editCollectionPost`, the URI builders, `parseUri`, `validationLimitsJson`), so ids and sanitization are byte-identical
to the web app (verified against the npm package in `PubkyAppSpecsKitContractTests`). The one JSON object specs does not
define is `settings.json`, the web's `SettingsNormalizer` document, which `PreferencesSyncService` encodes itself (see
"Settings and mutes"); that service also writes the mutes and `last_read` (`{"timestamp": ms}`, which the FFI does not
wrap), and `SocialWriteService` writes the rest.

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
   (`ComposeRules.inferKind`: a video URL in the text is `video`, any other link `link`; then by the attachments' types,
   `video`, `image` or `file`; else `short`. With `postFileAttachments` off the composer attaches only images, so
   `image`), the parent URI for a reply, the embed for a repost and the file URIs of its attachments. Ids
   are timestamps, so this happens once per attempt. An article is `long`, set by the article composer, never inferred
   (see "Articles"), and an edit keeps its post's id and kind (see "Editing").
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
them; the web does not). Length is counted as specs counts it, Unicode scalars of the trimmed text (2000 at most),
not `String.count`. Typing past the limit is allowed; Post is disabled.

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

`SocialWriteService.deletePost(id:)` is one `DELETE pubky://<viewer>/pub/pubky.app/posts/<id>`, sent whatever the post
is linked to, like the web's `PostApplication.commitDelete`: Nexus decides whether the post is dropped or kept with the
content `[DELETED]` because replies, reposts or tags point at it (`isPostLinked`). `DeletedPostsModel` (one per session,
in the environment) is the optimistic layer over that, in the shape of `FollowModel` and `LocalPostsModel`:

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
  them, are ever sent: pubky-core-ffi deletes the path after `/pub/` on the session's own homeserver whatever the URL's
  host, so a foreign or malformed URI must never reach it (the web refuses such writes in `HomeserverService.request`).
  `Task.isCancelled` is checked before each file.
- **The file table** (web `FileDetailsModel`, as `FileApplication.commitDelete` reads it). `NexusCache` keeps, in
  memory, which blob each of the viewer's file records points at. It is fed by every network read of posts (streams,
  pages, post detail, replies, search, collections, reposted originals, the bootstrap), by cache hits (a fresh disk hit
  is never read from Nexus again) and by every upload right after its record PUT, the avatar included, so a post whose
  PUT outcome is unknown, or still in flight, protects its blob. A rolled-back or deleted record leaves it. It is
  emptied at sign-out and on an account switch, which also stops a cleanup under way before its next file (the cleanup
  reads the table's generation before the post DELETE, so a sign-out while that is in flight starts none), and kept on a
  memory warning: a forgotten record could let a blob another post still shows be deleted.
- **Left alone.** Tags on the post, and a deleted collection's cover file (the web deletes it).

Differences from the web that stay: the file table is in memory (the web's is IndexedDB until sign-out), so a record
seen only in an earlier launch does not protect its blob (cache hits narrow that); the detail pops as soon as the delete
starts, and the success haptic and the announcement come when the post DELETE is accepted, where the web's toast waits
for the file cleanup, which can take seconds on the serial homeserver lane; an attachment that is not one of the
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
- **Limits** (`ArticleRules`). A title of 100 UTF-16 units, refused when it grows past that (the web refuses the
  keystroke); a body of 49 878 (`postLongContentMaxLength` less the title's 100 and 22 for the JSON), counted in UTF-16 as
  the web counts. Under 100 left a muted notice says the limit is near, at 0 it says it is reached. Publish Article needs a
  title and a body that are not blank once JavaScript has trimmed them.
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
like the web's path without attachment changes: `SocialWriteService.editedPostObject` calls the kit's `editPost`, the
counterpart of the WASM `editPost`, which rebuilds the post with the new content under its own id, sanitizes and
validates it, and keeps the stored kind (a link in the new text does not change it), parent, attachments, lock and a
repost's embed with its original's kind. It is PUT at the post's own URL and writes no tags, so the tag row and the photo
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
The notifications read mark is shared the same way: `/pub/pubky.app/last_read` (`PubkyAppLastRead`, Unix ms) is
what the web's `markAllAsRead` writes and its bootstrap reads. `NotificationsModel` reads it when it loads, on refresh
and when the app comes back to the foreground, and keeps whichever mark is later, its own (`UserDefaults`) or the
homeserver's. Opening the list writes the newest notification's timestamp, unless the homeserver's mark is already
later or cannot be read; a failed read or write keeps this device's mark for the next one to carry. The web only reads
the mark when it starts, so a list cleared here clears there on its next load. pubky-app #2990 moves the file to
`/priv/app.pubky/v1/last_read.json` with social v1; `PreferencesSyncService.lastReadURL` is the one place to change.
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
  it reads `profile.json` fresh on the homeserver lane, applies the changes to it, and PUTs the result: the status and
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
  saves and the account deletion take), reads `profile.json` fresh on the homeserver lane, changes only `status` and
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
- **Listing** (`AccountDeletionService.listAll`, web `HomeserverService.listAll`). Every file under
  `pubky://<owner>/pub/pubky.app/`, 500 at a time, deep and oldest first, each page starting after the last URL of the
  one before, over the upload session (`BlobTransport.listPage`, see "Binary uploads"). The pinned FFI's `list` sends no
  `limit` or `cursor`, so it sees the homeserver's default page of 100 and cannot ask for the next. A 404 is an empty
  directory. A URL outside the owner's app directory, or a non-empty page with nothing new in it, stops the deletion
  before the first DELETE.
- **Order** (`deletionOrder`). Drop `profile.json`, sort the rest by UTF-16 code units (JavaScript's `sort()`, not Swift's
  scalar order) and reverse it. At the top level that is tags, `settings.json`, posts (newest id first), mutes,
  `last_read`, follows, files, feeds, bookmarks and blobs, then `profile.json`. Tags go before posts and newer posts
  (replies) before older ones (their parents), because Nexus keeps a deleted post that something still points at as a
  `[DELETED]` tombstone.
- **Deleting.** One DELETE per file through the FFI, up to 3 attempts 500 ms × attempt apart, a 404 counting as done; the
  last error stops the deletion. Progress is the web's `Math.round(done / total * 100)` with `profile.json` in the
  total, and the confirm reads "Deleting... N%" with both buttons off and the sheet undismissable while it runs.
- **Ending.** Success calls `AppSessionModel.signOut()`, so the app shows the sign-in screen, and the dialog stays busy
  until then. A failure shows "Failed to delete account. Please try again." at the top of the sheet and the button is
  ready again; nothing is rolled back, and a retry lists what is left. If the background time runs out the deletion
  stops before its next DELETE and reports the same failure.
- **Differences from the web.** The listing is over the upload session, not the SDK (the FFI cannot page), and ends at
  an empty page where the web ends at a short one: one more request, and a homeserver that caps pages below 500 cannot
  cut the deletion short. The listing is checked, where the web trusts the homeserver: a URL outside the app directory,
  or a page with nothing new in it, stops the deletion before the first DELETE. The failure shows in the sheet, because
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

A bookmark is one object per bookmarked post, `PUT /pub/pubky.app/bookmarks/{hash(uri)}`, built by specs
`createBookmark` (the id is the hash of the post's URI, so the same call rebuilds the URL to DELETE). The save pill on
every non-collection card opens the web's "Save post" sheet, whose first row is Bookmarks; following a collection is
bookmarking it, so the collection page's Follow / Unfollow is the same toggle with other copy ("You are now following
this collection."). The pill acts on the card's own post, not the displayed original of a flattened repost.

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

A saved feed is `/pub/pubky.app/feeds/{hash(config)}`, built by specs `createFeed`. The id hashes the feed's config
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

Photos (and, behind `postFileAttachments`, videos, audio and files) on posts, replies and reposts, the avatar and a
collection's background are blobs on the user's homeserver, written in the web's order: the blob, then a file record
pointing at it, then the post or `profile.json` pointing at the file. The file records, posts and `profile.json` are JSON
and go through the FFI like every other write; only the blob bytes do not.

**Why URLSession.** The pinned FFI's `putWithSession` PUTs UTF-8 text only (a bytes PUT is pubky-core-ffi #25), so blob
bytes go out through `URLSessionBlobTransport` (`PubkyApp/Media/`), a small transport built around the one secret it
carries, the session cookie. Its session is its own: ephemeral, no cookie storage, credential store or URL cache, the
User-Agent its only shared header, 60 s idle and 3600 s per task (the largest file specs allows, 100 MiB, over a slow
uplink; the idle timeout catches a stall), TLS 1.2 or later, two connections per host. It is
never `.shared`, the Nexus session or a background session.

**Where the bytes go.** `HomeserverStorageResolver` resolves once per publish or save, uncached: `getHomeserver` gives
the owner's homeserver key and `resolveHttps` its signed HTTPS records, both on the homeserver lane.
`HTTPSRecordSelector` picks the endpoint the way pubky 0.10 does for ICANN hosts: the records of the homeserver's own
name, lowest priority first; the direct (PubkyTLS) record skipped; a port that is absent, 0 or 443 is the default and
any other in range is used as given; an alias target is followed at most 3 hops (the SDK allows 7), with cycles refused.
The endpoint keeps the homeserver key, which the cookie belongs to. Then `GET /info`, with no cookie and a 5 s timeout:
when its features list `path-addressed-storage` the blob goes to `PUT /storage/<owner>/pub/pubky.app/blobs/<id>`,
otherwise (a failed `/info` included, as in the SDK) to the legacy `PUT /pub/pubky.app/blobs/<id>` with
`pubky-host: <owner>`.

**Which hosts.** `HostPolicy` accepts a plain public DNS name (ASCII labels of `[a-z0-9-]`, at least one dot, a last
label that is not all digits, no special-use suffix such as `local`, `internal`, `onion` or `test`) or a public
dotted-quad IPv4, always over `https`. Loose IPv4 forms, IPv6 and `localhost` are refused; only DEBUG test policies
allow `http://localhost:<port>`. Endpoints can only be made by the selector (their initialisers are file-private), the
request builder (`StorageRequestBuilder`) is the only place a cookie goes on a request and checks scheme, host, port
and the exact path, and the transport checks the host once more right before the request leaves.

**The PUT.** One unconditional attempt per blob, as the web's `putBlob`. The file is mapped (`BlobFile`), not read, and
sent as the `httpBody` of a data task, so `Content-Length` is the file size, nothing is chunked and a 100 MiB body is
never copied into memory.
Never an upload task: from a file URLSession makes a resumable upload (`Upload-Draft-Interop-Version`,
`Upload-Complete`), which a server can hand to another URL with a `104` that URLSession follows with the cookie before
any delegate can stop it. Redirects are refused (`willPerformHTTPRedirection` answers nil, and a 3xx is an error), and
so is every 1xx but 100: the delegate cancels the task and the status is reported as a refused hand-off. Response
bodies are capped: a PUT keeps 256 bytes and is cancelled past 64 KiB, `/info` keeps 16 KiB, a HEAD nothing. A 201 is
created, another 2xx accepted, anything else an HTTP error whose body is never shown.

**Listing.** Like `GET /info` and the blob HEAD, the app directory's listing goes over URLSession, not the FFI
(`BlobTransport.listPage`, used by the account deletion): an unauthenticated `GET` of the directory on the same session,
trust and redirect refusal as the uploads, with no cookie, `limit=500` and the last URL of the previous page
form-encoded as `cursor`, deep and oldest first as pubky 0.10's `ListBuilder` asks. The path follows `/info` like the
blob's (`/storage/<owner>/pub/pubky.app/` or the legacy `/pub/pubky.app/` with `pubky-host`). The cursor must be a URL
inside the owner's app directory. A 200's body is `pubky://` lines (trimmed, empty ones skipped); the body is capped at
1 MiB and a page cut there is an error, never a short listing; anything else is an HTTP error, a missing directory being
a 404.

**Trust.** `HomeserverTrust` evaluates `homeserver.pubky.app` against the ISRG roots only (X1, X2, YE and YR, bundled
in `Resources/ISRG` with their SHA-256 pinned by a test, through `SecTrustSetAnchorCertificatesOnly`), so a
TLS-inspection root installed by MDM or the user cannot read the cookie; a rejected chain is reported as an untrusted
certificate. Every other homeserver gets iOS system trust. That is the residual: the app cannot know which roots another
homeserver uses. No other kind of challenge gets a credential.

**The cookie.** `SessionCookie` turns the Keychain secret `<owner>:<cookie>` into `Cookie: <owner>=<cookie>`, as the SDK
derives it, and refuses a malformed value or another owner; every textual form of it is `<redacted>`. The cookie is a
bearer credential bound to no homeserver, so any host it reached could replay it, which is why the host rules above
are strict. The FFI's own text writes send the same cookie the same way; binding it is upstream (pubky-core #578).

**Order and rollback** (`MediaWriteService`, web `PostController.commitCreate` → `FileApplication.commitCreate` →
`PostApplication.commitCreate`). The session is read once (`SocialWriteService.pinned()`: the Keychain item is
`WhenUnlockedThisDeviceOnly`, and a publish can outlast the lock). Before any network each attachment's blob and file
record are minted (a file id is a microsecond timestamp; a duplicate is minted again), a picked photo prepared first,
and the post is built with the file URIs in order. The storage is resolved once. Uploads run two at a time (URLSession
runs a task's timeouts while it waits for one of its two connections): an unauthenticated HEAD (anything but a 404
marks the blob as there before), the blob PUT, then the file record PUT through the FFI. A failed upload ends the
publish without rolling back the others, as on the web's create path. Then the post PUT and its tags.

- A **definite rejection** of the post (a 4xx but 408, a 507, or nothing sent) rolls the uploads back, best effort,
  like the web's `commitDeleteUploaded`: per attachment the blob, then its record, which is kept when the blob DELETE
  failed; three tries, 500 ms × n apart, a 404 counting as done. A blob the HEAD found there before is never
  deleted: the web skips a blob that another of its cached file records uses, and iOS's file table (see Deleting)
  knows only the records it has seen since launch (uploaded, or read from Nexus or its cache).
- Anything else (no status, a 408, another 5xx: a gateway 502 or 504 can follow a committed write) is **ambiguous**:
  nothing is rolled back, the composer keeps the post and its uploads, and the next tap re-sends that same post
  without uploading. A re-send never rolls back. This is a deliberate difference: the web rolls back after any failed
  post PUT, which can delete the files of a post that did land.

Cancellation (the sheet closing, the background time running out) is checked before every PUT, tag and rollback
DELETE; a call already on the SDK lane still lands, and what landed stays.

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

The bytes are mapped for the hash and the PUT body (`BlobFile`), so neither holds a copy of a file of up to 100 MiB.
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

## Usage analytics (Pubky Pulse)

Pubky Pulse (`pubky-pulse-swift`, pinned in `project.yml`) is opt-in, as on the web (`pulse-consent.ts`). It needs a
client key in the build (`PULSE_CLIENT_KEY`, written into Info.plist). The key is public and write-only, like the
web's, so `Config/Shared.xcconfig` commits it for Release builds; Debug builds have none unless `Config/Local.xcconfig`
sets one, which keeps the team's own runs out of the analytics. Without a key, or while the process runs tests,
`PulseSettings.forCurrentProcess()` is nil and the SDK, the consent prompt and the Settings switch are all absent.

`PulseConsentModel` keeps the choice under the web's key, `pubky-pulse-consent-v1`, in `UserDefaults`. Until it is
answered, `PulseConsentPrompt` sits over the bottom of every screen with Decline and Accept and no way to close it.
Settings ▸ Privacy and Safety has a switch for changing the choice later. The SDK is configured only when consent
stands: at launch for an earlier Accept, or when Accept is tapped.

The Swift SDK differs from the web one in two ways that shape this:
- **No `beforeSend` hook.** It is configured to collect nothing on its own beyond its session event:
  `networkTrackingEnabled` off (request URLs carry homeserver hosts and pubkys), `attributionEnabled` off (no Apple
  Search Ads token), console echo off. The app sets no Pulse user. Any event the app sends later must check the consent
  and pass its text through `TelemetryScrubber` itself.
- **No way to stop or purge.** Withdrawing calls `Pulse.clearUser(newAnonymousId: true)`, which replaces the
  Keychain anonymous ID, then `Pulse.shutdown()`, which stops the flush timer and the lifecycle observer. Shutdown
  sends what is already buffered, all of it recorded before the withdrawal; the web deletes those events instead.

## Later upgrade path

When pubky-core-ffi gains `try_poll_cookie_auth_once` / `cancel_cookie_auth_flow`, only `LivePubkySDKClient`
changes (a poll loop with real cancellation). `PubkyAuthService`, the state machine and the views stay as they are.

When pubky-core-ffi gains a paged `list` (with `limit`, `cursor`, `reverse` and `shallow`), it replaces
`BlobTransport.listPage`, and only `AccountDeletionService` and the other listings (custom feeds, mutes, which see at
most the first 100 entries today) change with it.
