# Android plan

How the Android app gets built in this repository: eight milestones, M0 to M7, each with what it delivers, what it
depends on and what must be true before it is called done. The plan was peer reviewed on 17 December 2026 and approved
by the maintainer on 21 December 2026.

Status as of 24 December 2026: **M0 and M1 are done. All planned code of M2 to M6 is merged, and none of the five is
closed, because each has an exit criterion or a check by hand that is still open. M7 has begun.** What is open, all of
it work by hand or a decision:

- M2: performance budgets. The measurements exist and ran twice on 23 December 2026
  ([#148](https://github.com/pubky/pubky-native/pull/148), [#197](https://github.com/pubky/pubky-native/pull/197),
  [`android/README.md`](../android/README.md#performance-measurements)); no budget is set.
- M3 and M4: Pubky Ring and Bitkit on an emulator, one at a time and together. Neither has been tried, nor the public
  relay or a public homeserver. The checks are listed in [`android-wallet-contracts.md`](android-wallet-contracts.md).
  M4 also repeats M2's measurements on the finished reader and composer.
- M5: a sign-up with a real SMS code and a real wallet. Homegate is a stand-in in every test.
- M6: a TalkBack run by hand and a second client against the real services; the parity rows without a milestone and the
  crash reporting decision ("Still open", below).
- For all of them: a look at the real account on an emulator, for which `android/README.md` lists the steps ("Real
  account"), each marked not run.

The instrumented tests run on an x86_64 emulator in CI, and the early ones have run on an arm64-v8a emulator on a Mac
([acceptance-android.md](acceptance-android.md)). Update the status table when a milestone or slice changes state.

Related documents: [feature-parity.md](feature-parity.md) is the backlog (the row IDs below, such as R1 or W2, are its
rows). [core-ffi-gaps.md](core-ffi-gaps.md) is a separate discussion with the SDK maintainers that this plan does not
wait for. [`android/README.md`](../android/README.md) has the Android layout, pins and identity, and
[acceptance-android.md](acceptance-android.md) is where emulator results are recorded.

## Outcome and boundaries

- The Android app is written in Kotlin and Jetpack Compose and matches the behaviour of the iPhone app. The web app
  (`pubky/pubky-app`) defines what each feature means; the "Pubky SHADCN" Figma library gives the visual intent. Android
  keeps its own navigation, controls and accessibility conventions.
- The iPhone app keeps shipping from this repository throughout. Its tree stays at the root; `android/` holds the Gradle
  project; `rust/pubky-app-specs-ffi/` is the one Rust crate both apps use; `shared/` holds synthetic fixtures and
  expected results.
- Out of scope: Pubky Market and Locks (the only web features outside native scope, decided 21 December 2026), a new
  push service, and any rewrite of the web app.
- Android does not wait for: adoption of `pubky-core-ffi`, Pubky One, Tor, or relay-free discovery. There is one
  production Rust provider (this repository's crate). Replacing it would need contract equivalence and one coordinated
  switch of session, storage and migration.

## Milestones at a glance

| Stage | What a tester can demonstrate | Depends on | Status |
|---|---|---|---|
| M0 · Foundation | A clean iOS build with passing checks, CI that routes by path, and a reviewed parity baseline | Approval | Done 21 December 2026 |
| M1 · Native integration | Install on an Android emulator and exercise the shared Rust crate in a minified build | M0, a working emulator | Done 22 December 2026 (last pieces #105 and #108) |
| M2 · Reader preview | Browse, scroll, open threads and recover offline, including posts with older attachments | M1; fixture work can start earlier | Code merged. Open: performance budgets |
| M3 · Returning accounts | Restore a session, migrate a legacy account and load viewer preferences safely | M1, Android wallet contract checks | Code merged; its testnet scenarios pass in CI (#139, #140). Open: both wallets on an emulator |
| M4 · Daily-use alpha | Sign in with either wallet, read, post and reply without duplicate writes | M2 and M3, wallet tests on the emulator | Code merged; writing passes against the testnet and a simulated Nexus (#168). Open: both real wallets, M2's measurements again |
| M5 · New users and media | Onboard, follow, edit a profile, attach media and publish articles | M4 | Code merged. Open: a sign-up with a real SMS code and wallet |
| M6 · Closed beta | Complete discovery, social, settings and account journeys against the iOS baseline | M5, a documented parity review | Code merged and audited against the iPhone app (#234, #235). Open: TalkBack by hand, a second client, rows without a milestone, crash reporting |
| M7 · Release candidate | Install, upgrade and recover with release settings | M6, release evidence | In progress: the release and minified builds show the real app, and CI runs its features after R8 in a test-only build. A CI run that installs such builds over each other, an update and a higher-version recovery build, is there; all are one source and signed with the debug key. Open: signed builds, every journey and the update on them, and an update from a released version |

M2 and M3 can run in parallel and join at M4. Forecast dates from actual delivery after M2 and again after M4, not
before.

## Devices

There is no physical Android phone. Every Android result is an emulator result and is recorded as one; nothing is
described as verified on a phone. Checks only hardware can give (real radios, vendor ROMs, the hardware-backed Keystore,
real camera and picker behaviour) stay listed as not run through M7, and the release decision in M7 states them.

The emulator runs in two places: on a Mac (ARM64 system image, hardware accelerated) for interactive and instrumentation
runs, and on GitHub's Linux runners (KVM) in CI. A Linux machine without `/dev/kvm` cannot run it; it can still build,
run JVM unit tests and cross-compile Rust.

## M0 · Foundation (done)

Delivered:

- The parity baseline, reconciled row by row with web and iOS ([#80](https://github.com/pubky/pubky-native/pull/80)).
- The monorepo layout and its rules in `AGENTS.md` and the PR template
  ([#79](https://github.com/pubky/pubky-native/pull/79)).
- Linux CI for the shared Rust crate and a CI planner that routes jobs by path
  ([#81](https://github.com/pubky/pubky-native/pull/81)): Android-only changes skip the Apple jobs, Apple-only changes
  run no other platform, shared or unknown paths run everything, and skipped jobs still report their required checks.
- The repository renamed in place to `pubky/pubky-native` ([#82](https://github.com/pubky/pubky-native/pull/82)).
- A manifest and script that point at the web app's checkout and its parity baseline
  ([#83](https://github.com/pubky/pubky-native/pull/83)).

Exit criteria, met: iOS builds and its checks pass on `main`; CI routing is covered by the planner's tests. One UI test,
`EditProfileUITests.testEditProfile`, fails intermittently on `main`; it predates this work and is not fixed.

## M1 · An installable build with the shared crate (done)

M1 is delivered in two slices so the build foundation can be reviewed without the Rust work.

### M1a · Gradle project, pinned toolchain and CI job (merged, #84)

- A Gradle project under `android/`: an `app` module with one Compose screen, feature packages and one composition
  root, and an empty `rust-adapter` library module that will hold the generated bindings. Copy lives in string
  resources.
- Exact pins for the Gradle wrapper, JDK, Android Gradle Plugin, Kotlin, Compose, SDK levels and build tools, with every
  dependency verified by checksum. The NDK and CMake versions M1b will use are recorded, not installed.
- `scripts/bootstrap-android.sh`: a repeatable setup for a clean Linux x86_64 machine, documented for Apple Silicon. It
  never accepts SDK licences silently when a person runs it.
- Build types: `debug` (its own application ID suffix), `release` (unsigned until signing is decided) and `minified`
  (the release configuration signed with the debug key, for smoke tests).
- A CI job on a Linux runner: debug and minified APKs, lint, JVM unit tests, and the instrumentation tests compiled.

Exit criteria, met: a clean clone builds with an empty Gradle cache (run on Linux x86_64); the CI job passes; the
planner routes Android paths to it and nowhere else. Not run when M1a closed: the Apple Silicon setup steps, and
anything on an emulator, which was not part of M1a. Both were run later, in M1b (see below).

### M1b · The Rust crate on Android (merged)

- Keep the versions pinned on `main`: Rust 1.99.1, `pubky` 0.20.0 (`pkarr` 9.0.0) and UniFFI 0.25.3. Build the crate
  for `arm64-v8a` and `x86_64` with target-scoped toolchains and generate the Kotlin bindings with the matching host
  bindgen. Keep symbols only in the bindgen inputs, strip the packaged copies, and leave the Apple build settings as
  they are.
- TLS: add the Android-only exact pins `rustls-platform-verifier` 0.7.0 and `jni` 0.22.4 (the versions already in the
  lockfile), stage `rustls-platform-verifier-android` 0.1.1 as a local Maven directory from the locked cargo metadata,
  and initialise it once with the application context before the first HTTP client or any TLS. A missing
  initialisation fails safely.
- Wire the JNA AAR, coroutines and R8 rules. Bridge coroutine cancellation to the crate's cancellation tokens, close
  UniFFI objects only after in-flight work, and test repeated teardown. Drive `V1MigrationProgressCallback` from an
  instrumentation-only Rust callback driver in the minified test variant. Keep debug and test hooks out of production.
- Verify: ABI contents, 16 KiB ELF and APK alignment, post bytes, media IDs, limits, typed errors, cancellation and TLS
  against a controlled server.

Merged: the crate built for both ABIs with Kotlin bindings (#88); `rust-adapter` calling it, with the TLS verifier
initialised at start (#89); the CI emulator job (#90); symbolic links reported by `check-libs` (#96); coroutine
cancellation bridged to `CancelToken` and UniFFI objects closed after in-flight calls (#98); real TLS handshakes and
Rust-to-Kotlin callbacks through a test-only Rust library (#101); post bytes, media IDs, limits and typed errors across
the bindings (#105); the production V1 media names and Nexus decoding after R8 (#108). On 22 December 2026 the setup
steps for Apple Silicon were run on a MacBook, and every instrumented test, the minified smoke test, the adapter's tests
(debug and R8) and a minified cold start passed on an arm64-v8a emulator with 16 KiB pages (`acceptance-android.md`).

Exit criteria for M1, met: a debug APK installs, and the minified build runs a smoke test that calls the crate, on an
Android emulator (`x86_64` in CI; `arm64-v8a` on a Mac). Where no ARM64 emulator is available, `arm64-v8a` is checked
statically. The iOS regression checks still pass.

Before M3 starts: verify the current Ring and Bitkit Android URI and package contracts, manifest visibility, explicit
routing with both installed, the fallback when a wallet is absent, and debug callback acceptance. Do not assume Bitkit
behaves as it does on iOS.
What the wallets' source says, and the emulator checks still owed: [`android-wallet-contracts.md`](android-wallet-contracts.md).

## M2 · Offline reader preview (R1 to R3, Q1 starts)

- Theme, navigation, accessible controls and stable test tags. Nexus v1 transport and an account-scoped persistent
  cache with expiry, invalidation and schema upgrades. Home, basic filters, profiles, post detail, threads, rich text,
  mentions, links, media previews and deletion placeholders.
- Attachment resolution as on iOS: v1 media URLs are built directly under `/v1/static/files/`; `v0/files/by_ids` is
  queried only for legacy 0.x attachments with missing metadata.
- Demonstrated on synthetic fixtures (including muted and blurred content) and controlled read-only data. Real viewer
  feeds stay gated until M3's protections exist.

Exit criteria: a mixed feed including reposts shows no v1 URI entering the legacy lookup; overlapping pages, retry,
refresh races, back position, process death, an empty or stale cache, reconnect and account isolation are tested;
performance budgets are set from a minified benchmark variant with fixed local media and repeatable cold launch,
scroll and memory measurements, on an emulator configuration representative of mid-range hardware (an emulator result,
per "Devices").

## M3 · Returning accounts (A2 to A4, reads of S4 and S5)

- Ring and Bitkit hand-offs: validate the callback route and the attempt, persist before leaving the app, trust only
  the relay's approval. Session storage uses Android Keystore-backed encryption and is excluded from backup. Credentials
  are never logged. One live session and one login generation cover all authenticated work. Capability checks,
  recovery, local-first sign-out, revocation and account data retention match iOS.
- A new approval is persisted before the blocking migration check runs on the approved or restored session. Only after
  the check passes is that session installed and account data activated. A missing v1 profile leads to onboarding (a
  holding screen until M5); an inconclusive read offers a retry.
- Migration uses the existing Rust engine: explicit confirmation, progress and summary. No ordinary write happens
  before eligibility is known.
- Before the authenticated Home appears, mutes and settings are loaded; only settings fall back to their legacy path.
  Blur defaults to on and moderation tags apply to media, avatars and collections. On failure the app keeps a safe
  cached policy for that account or withholds viewer content and offers a retry.

Exit criteria: against a disposable testnet, sign-in, kill and restore, concurrent refresh, offline retry, grant
rejection and sign-out all pass, with fake signers in CI; hand-off cancellation, expiry, process restart and stale
callbacks are exercised; policy loading is tested across reconnect and account switching; an interrupted migration
resumes, preserves edits, writes its completion flag last and writes nothing on a repeat; a legacy profile reaches
migration before any onboarding decision.
Wallet acceptance on the emulator starts here if Ring and Bitkit can be installed on it; otherwise it is marked blocked.

## M4 · Daily-use alpha (W1 to W4, W7, basic W9)

- Reader and account work join. Text, hashtags, Unicode mentions with real keyboard composition and caret restoration,
  drafts, reply, repost, quote, text edit and delete.
- Post length follows web (decided 21 December 2026, parity row W2): untrimmed UTF-16 units, and typing stops at the
  limit.

Exit criteria: both real wallets work on the emulator, one at a time and together, with dedicated approved accounts
(approval, denial, manual return, late callbacks, restart); without a safe signer environment this is marked blocked,
not passed. Publishing through a controlled homeserver and a test indexer or a deterministic Nexus double shows the same
ID and bytes after a lost response, delayed indexing, rollback and an account change, with correct parent counts and
tombstones. Simulated evidence is labelled as such. Tests make no production writes. M2's performance checks are
repeated.

## M5 · New users, media and social actions (A1, W5, W6, W8, W9, S1, S2)

- Sign-up through Pubky Ring and Bitkit only (decided 21 December 2026, parity row A1). iOS signs up through Ring
  alone, so Bitkit sign-up is new Android work. Homegate sign-up and invite links are not built for now. Profile
  creation, interests and follows; profile editing, status and tags.
- Picker, image privacy and limits, audio and video playback, bounded uploads, articles with covers, the remaining
  edit and delete behaviour and attachment cleanup. Article scope as on iOS, without inline image authoring.
- Uploads stage immutable app-private files from content URIs and compute the BLAKE3 descriptor by streaming from a
  path in Rust, cancellable, without a whole-file buffer or a JVM copy.

Exit criteria: onboarding resumes after an interruption and survives edits from another client; file ID, path, size,
URL and digest match the `v1_create_file` vectors; memory holds at 100 MiB; empty, oversize and unsupported inputs,
cancellation, low disk, process interruption, identical retries, cleanup and the playback lifecycle are tested.

## M6 · Closed beta and parity audit (R4 to R6, S3 to S6, Q1, Q2)

- Hot, search, saved feeds, notifications and read markers, private bookmarks, collections, preferences and mute
  editing, moderation, reports, feedback, legal pages and confirmed account deletion, which preserves the user's key.
- The audit covers every in-scope parity row. The rows brought into scope on 21 December 2026, which are gaps on iOS
  too, have no milestone of their own yet (see "Still open"): browsing signed out (A5), saved drafts across devices
  (W10), share into Pubky (W11) and appearance (Q4). Language switching (Q2) is tracked as a gap on both native apps;
  the web team owns the translation catalog and the shipping locales, the native apps own the wiring.
- Crash reporting is off by default on Android. Whether to enable release-only Sentry is decided before the beta; if
  enabled it needs tested scrubbing equivalent to iOS, restricted R8 mappings, native symbols matched to builds,
  explicitly authorised uploads and verified symbolication, and privacy disclosures that match what is collected.

Exit criteria: an audit against the current iPhone app, including deep links and privacy; TalkBack, large text, focus,
keyboard and touch targets tested throughout; two-client synchronisation, offline conflicts, rollback and interrupted
deletion exercised on disposable fixtures only; and for every in-scope difference either evidence or an explicit,
scoped exception.

## M7 · Release candidate

Exit criteria:

- Fresh-install and upgrade journeys on signed, minified builds: both wallets including cold and warm returns, a real
  keyboard, media, secure restart, offline recovery, accessibility and performance, on recorded emulator images. The
  missing physical-device evidence is stated in the release decision.
- No open crash, ANR, data loss, privacy leak or material regression.
- Artifact signing, Data Safety, dependency notices, store requirements, support ownership and a staged rollout with
  halt criteria are verified, and a higher-version recovery build is tested against upgraded data.
- Distribution and public release each have the maintainer's separate authorisation.

## Decisions

| Date | Decision |
|---|---|
| 21 December 2026 | The plan is approved. |
| 21 December 2026 | No physical Android phone: all testing is on an emulator, on a Mac and on GitHub's Linux runners. |
| 21 December 2026 | Pubky Market and Locks are the only web features outside native scope. |
| 21 December 2026 | Parity rows: sign-up through Ring and Bitkit only, no invite links for now (A1); post length counted as web does, typing stops at the limit (W2); embeds as web, loaded on tap (R8); the web team owns translations (Q2). |
| 21 December 2026 | Release application ID `app.pubky.mobile`, the iOS bundle ID. Pubky's Tauri app (`pubky/pubky-app-wrapped`) declares `app.pubky.apps`, so the two would install side by side. |
| 21 December 2026 | Minimum Android version: API 28 (Android 9). |

Still open:

- Who owns distribution: the Play Console account and the signing key. The approved plan confirmed this in M1; the
  maintainer deferred it on 21 December 2026 without naming an owner. Needed by M7; the release build is unsigned until
  then.
- Which milestone builds the rows brought into scope on 21 December 2026 (A5, W10, W11, Q4) and the embeds decided
  for R8. They must be done or explicitly excepted by the M6 audit; none is assigned to a milestone yet.
- Whether Android enables release-only crash reporting (decide before M6's beta).

## Delivery rules

- Small, independently reviewed PRs, one concern each, per [`AGENTS.md`](../AGENTS.md). A regression fix starts with a
  failing test.
- Per journey, track the milestone, owner, platform, test, revision and evidence. Keep three things apart: what the
  source covers, what ran on an emulator, and what was verified on hardware (nothing, on Android).
- Run Android lint, unit tests, Compose instrumentation tests and the minified smoke check, the shared Rust tests and
  the Apple checks according to what a change touches; the CI planner (`scripts/ci-plan.py`) encodes this. Run the
  repository's live read-only checks when routes change.
- Integration tests use isolated synthetic accounts and clean up servers and temporary resources. No test writes to a
  production homeserver or sends a test account to the production indexer.
