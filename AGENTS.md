# AGENTS.md

Rules for anyone, human or agent, changing this repository. `CLAUDE.md` is a symlink to this file.

Read first: [`README.md`](README.md) for what the iPhone app does, [`docs/architecture.md`](docs/architecture.md) for how
it is built (sign-in, sessions, the Rust crate, the write side), and [`docs/fixtures.md`](docs/fixtures.md) for the
debug fixtures and `-ui*` launch flags. Behaviour and data follow the web app (`pubky/franky`); design follows the
"Pubky SHADCN" Figma library. When those docs and this file disagree with the code, the code wins: fix the doc.

## Platforms and layout

This repository holds Pubky's native apps. The iPhone app ships from it today. The Android app is being built to the
iPhone app's behaviour; [`docs/feature-parity.md`](docs/feature-parity.md) lists the journeys both must cover.

| Path | Holds |
|------|-------|
| Repository root (`PubkyApp*/`, `Packages/`, `Config/`, `project.yml`) | The iOS app. It stays at the root; moving it is a separate, reviewed change. |
| `android/` | The Android app: Kotlin, Jetpack Compose, Gradle. [`android/README.md`](android/README.md) says what exists. |
| `rust/pubky-app-specs-ffi/` | The Rust crate shared through UniFFI. The iOS app calls it; the Android app gets it through `android/rust-adapter/`, built by `scripts/build-android-rust.sh`. |
| `shared/` | Synthetic fixtures and expected results for both apps' tests. Empty so far; rules in [`shared/README.md`](shared/README.md). |
| `docs/` | Architecture, the debug fixtures, the iPhone and Android acceptance records, the feature parity matrix. |

- Setup, Commands, Done means, Tests, the simulator check and the files named under Pull requests (`README.md`'s "What works
  today", `docs/fixtures.md`, `Config/Local.xcconfig`, `Vendor/`) are the iOS ones. Android's are under
  [Android](#android) below.
- Android follows the iPhone app for behaviour, the web app for product meaning and the Figma library for visual
  intent. It uses Android's own navigation, system controls and accessibility, not a copy of iOS chrome.
- A change under `rust/` or `shared/` is a change to every app that consumes it. For `rust/`, run the crate's own
  tests first (the commands are in `docs/architecture.md`, under "Maintenance"). For both, run each consuming app's
  build and unit tests, and its UI tests when behaviour a user sees changed. A platform you could not run locally is
  listed under "Not verified" with what CI covered for it.
- Each platform builds without the other's toolchain: `scripts/bootstrap.sh` and `build_ios.sh` never need the
  Android NDK, and the Android build never needs Xcode. Generated bindings and compiled libraries stay git-ignored,
  as `Packages/PubkyAppSpecsKit/Vendor/` is.
- A change to behaviour a user sees, on either platform or both, updates that journey's row in
  `docs/feature-parity.md` in the same PR, or adds a row. A difference between the platforms is recorded there with
  an owner, as that file defines one, never left implicit.
- A PR for one platform never changes the other's identifiers, URL schemes, signing, distribution setup or version
  numbers.

## Working across web and native

The web app lives in its own repository. [`workspace.toml`](workspace.toml) names it, its default branch and the web
commit [`docs/feature-parity.md`](docs/feature-parity.md) was written against (the parity baseline).
`scripts/workspace.py` works from that file; it needs only Python 3.9 and Git.

```sh
scripts/workspace.py doctor            # what is checked out where, and which checks this machine can run
scripts/workspace.py clone web         # clone the web app beside this repository, if you have no checkout
scripts/workspace.py link web <dir>    # or point at a checkout you already have
scripts/workspace.py show web <path>   # print a web file as it was at the parity baseline
```

- Before you implement or change a journey in `docs/feature-parity.md`, read its web source at the parity baseline
  (`show`, or the row's link), and the iOS source the row links. A written brief is not a substitute for either.
- A row's web links and `parity_baseline` in `workspace.toml` name the same commit. When you compare against a newer
  web commit, move both, and recheck every row whose web source changed in between, in that PR.
- When web's behaviour and the native apps' differ and no row records it, add the difference with an owner; do not
  pick a side silently.
- `doctor` and `show` never change the web checkout. Changes to the web app are made in its repository, under its
  own rules; link that PR from the native one when a feature needs both.
- Where a checkout lives on your machine goes in `workspace.local.toml`, written by `clone` and `link`. It and the
  editor workspace `scripts/workspace.py editor` generates are git-ignored: never commit them.

## Setup

- Xcode 27 (27.2 or later) with the iOS 27.2 or later simulator runtime.
- Rust via rustup. `rust/pubky-app-specs-ffi/rust-toolchain.toml` pins 1.99.1; rustup fetches it.
- Build the app's Rust library once per checkout, and again after any change under `rust/`:

  ```sh
  scripts/bootstrap.sh
  ```

  It builds `PubkyAppSpecs.xcframework` into the git-ignored `Packages/PubkyAppSpecsKit/Vendor/`. Until it has run
  the package does not resolve and nothing builds. Offline, with the crates already fetched, prefix it with
  `CARGO_NET_OFFLINE=true`.
- `PubkyApp.xcodeproj` is generated from `project.yml` by XcodeGen and committed. Run `xcodegen generate` after
  adding, removing or renaming a source file, and after any change to `project.yml`; commit the regenerated project
  with the change. Never edit the project in Xcode's target editor: the next generate drops it. After generating,
  `git diff PubkyApp.xcodeproj` shows only what you meant to change; if build settings disappear, your XcodeGen
  cannot find its `SettingPresets` (run the binary from its install directory, not a symlink to it).

## Commands

Pick a simulator once (`xcrun simctl list devices available`; any iPhone on iOS 27.2 or later) and reuse it:

```sh
DEST='platform=iOS Simulator,name=<simulator name>'
```

| What | Command | Runs |
|------|---------|---------|
| Build | `xcodebuild -project PubkyApp.xcodeproj -scheme PubkyApp -destination "$DEST" build` | |
| Unit tests only (the fast loop) | `xcodebuild -project PubkyApp.xcodeproj -scheme PubkyAppUnit -destination "$DEST" test` | `PubkyAppUnit` = `PubkyAppTests` |
| One unit suite | add `-only-testing:PubkyAppTests/<SuiteName>` to the line above | |
| UI tests only | `xcodebuild -project PubkyApp.xcodeproj -scheme PubkyAppUI -destination "$DEST" test` | `PubkyAppUI` = `PubkyAppUITests` |
| One UI test class | add `-only-testing:PubkyAppUITests/<ClassName>` to the line above | |
| Everything offline | `xcodebuild -project PubkyApp.xcodeproj -scheme PubkyApp -destination "$DEST" test` | unit + UI |
| Live contract checks | `xcodebuild -project PubkyApp.xcodeproj -scheme PubkyAppLive -destination "$DEST" test` | `PubkyAppLiveTests` |

Unit and UI tests are offline: they run against the fakes in `PubkyApp/Debug/`. The live checks make read-only calls
to the real Nexus, a homeserver, pubky.app and Homegate for a public account. They need network but no secret; run
them when you change a Nexus model, endpoint or policy, or a homeserver or support route.

## Done means

- The build succeeds and the unit tests pass.
- When anything a user can see or touch changed, the UI tests pass too, and the simulator check below is done.
- A failure you did not cause is still reported, with the test name and message; never call it a pass.

## Tests

- Unit tests use Swift Testing (`import Testing`) in `PubkyAppTests/`. Write one test per behaviour, and the fewest
  tests that cover the change. A bug fix starts with a test that fails without the fix.
- An XCUITest (`PubkyAppUITests/`) covers a whole user journey: launch, act through several screens, see the result.
  Anything a unit test can check (formatting, rules, model state) is a unit test.
- Every control or element a UI test touches has an `accessibilityIdentifier`. Add the string to `AccessibilityID`
  (`PubkyApp/Views/AccessibilityID.swift`) and query the same string from the test; never query by visible copy
  when an identifier can be added.
- A UI test that needs new fake behaviour (a failing write, extra feed posts, a stand-in for a system picker) gets a
  new `-ui*` launch flag in `PubkyApp/Debug/` with a doc comment, and a row in `docs/fixtures.md` naming the tests
  that use it. UI tests never reach the network.
- Never weaken or delete a failing test to get green; fix the code or say why the test is wrong.

## Simulator check before a PR is ready

For any user-visible change:

1. Build the Debug app and launch it on a simulator with `-uiFixture restored` (or the fixture the flow needs) and
   the flags from `docs/fixtures.md` that set the flow up.
2. Drive the changed flow by hand, including its failure path when a `-uiFail*` flag can produce it.
3. Attach a screenshot, or a video for anything that moves, to the PR.
4. List in the PR what still needs a physical iPhone, per [`docs/acceptance.md`](docs/acceptance.md): sign-in and
   sign-up hand-offs to Pubky Ring and Bitkit, the real Keychain across launches, and anything else the fakes stand
   in for. Never record results in `docs/acceptance.md` that were not run on a phone.

## Pull requests

- Title in Conventional Commits form: `feat(compose): …`, `fix(hot): …`, `test: …`, `docs: …`, `build: …`,
  `chore: …`. Commits in the same form. One concern per PR. The scope is the feature area; a PR that only touches
  the Android app puts the platform first (`feat(android): …`, `fix(android/compose): …`), and the Rust crate keeps
  `rust` or `ffi`.
- Fill in every section of [`.github/pull_request_template.md`](.github/pull_request_template.md). "Tests" lists
  the tests added and the commands run with their results; "Not verified" says plainly what was not run and why.
  Partial verification is never described as a pass.
- Update `README.md` ("What works today") when behaviour a user sees changes, `docs/architecture.md` when a design
  decision changes, `docs/fixtures.md` when a launch flag changes, and the journey's row in
  `docs/feature-parity.md` when behaviour a user sees changes on either platform.
- Never commit `Config/Local.xcconfig`, the `Vendor/` build output, secrets or tokens.

## Android

[`android/README.md`](android/README.md) has the layout, the pins and where each came from, and the identity
(application ID, minimum Android version) the maintainer decided.

### Android setup

- Linux x86_64: `scripts/bootstrap-android.sh` installs the pinned JDK, Android command-line tools, SDK platform,
  build tools and NDK into your home directory, checking every download against a pinned checksum; then
  `eval "$(scripts/bootstrap-android.sh --print-env)"` sets `JAVA_HOME`, `ANDROID_HOME` and `ANDROID_NDK_HOME`. Apple
  Silicon: the manual steps in `android/README.md` ("Setup on Apple Silicon"), with an ARM64 emulator.
- `scripts/build-android-rust.sh` builds the shared crate for arm64-v8a and x86_64, generates its Kotlin bindings and
  checks the libraries, into the git-ignored `android/rust-adapter/generated/`. The Gradle build needs it: run it once
  per checkout and again after any change under `rust/`.
- Every version is in `android/gradle/libs.versions.toml` (and the JDK release and command-line tools in the script).
  Change a version there, never in a module's build file, then regenerate `android/gradle/verification-metadata.xml`
  as `android/README.md` ("Dependency verification") says and review its diff.

### Android commands

From `android/`:

| What | Command |
|------|---------|
| Debug build | `./gradlew assembleDebug` |
| Minified build (R8, signed with the debug key) | `./gradlew assembleMinified` |
| Unit tests only (the fast loop) | `./gradlew testDebugUnitTest` |
| Android lint (any warning fails) | `./gradlew lint` |
| Compile the UI tests | `./gradlew assembleDebugAndroidTest` |
| UI tests and `rust-adapter`'s instrumented tests (needs a running emulator) | `./gradlew connectedDebugAndroidTest` |
| Minified Rust smoke test (needs a running emulator) | `./gradlew -Ppubky.testBuildType=minified connectedMinifiedAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=app.pubky.RustCrateSmokeTest` |
| `rust-adapter`'s instrumented tests with R8 over its test APK (needs a running emulator) | `./gradlew -Ppubky.testBuildType=minified :rust-adapter:connectedReleaseAndroidTest` |

CI's `android-build` job runs all of these except the three that need an emulator, and its `android-emulator` job runs
those three on an x86_64 emulator with 16 KiB pages (`scripts/ci-android-emulator.sh`); the `android` job is their
stable status check.

### Android done means and tests

- The debug and minified builds succeed, lint passes and the unit tests pass. When anything a user can see or touch
  changed, the UI tests pass on an emulator too, and the emulator check below is done.
- Unit tests are JUnit tests in `android/app/src/test/` (or the module's own `src/test/`); UI tests are Compose tests in
  `src/androidTest/`. The same rules as iOS: one test per behaviour, a bug fix starts with a failing test, a UI test
  covers a whole journey.
- Every element a UI test touches has a test tag in `app.pubky.ui.TestTags`, and the test queries that constant,
  never visible copy. Copy is a string resource, never a literal in Kotlin.
- Debug-only code and dependencies live in `src/debug/` or `debugImplementation`, never in `src/main/`.

### Emulator check before an Android PR is ready

There is no physical Android phone: every Android result is an emulator result and is recorded as one. This
repository's Linux server cannot run an emulator (no KVM); use the maintainer's MacBook (ARM64 image) or CI.

1. Install the debug build (or the minified build when the change touches R8 or the Rust integration) on an emulator.
2. Drive the changed flow by hand, including its failure path.
3. Attach a screenshot, or a video for anything that moves, to the PR, with the emulator image and variant.
4. List in the PR what an emulator cannot show (wallet hand-offs on real hardware, the hardware-backed Keystore, real
   radios, camera and pickers). Record runs in [`docs/acceptance-android.md`](docs/acceptance-android.md); never
   record anything there that was not run.

### Android: never committed

`android/local.properties`, keystores (`*.jks`, `*.keystore`, `*.p12`) and signing properties, build output
(`build/`, `.gradle/`, `.kotlin/`), generated UniFFI bindings (`uniffi/`), native libraries (`jniLibs/`, `*.so`) and
everything in `android/rust-adapter/generated/`.
`.gitignore` lists them; never force-add one. The Android build never needs Xcode or the iOS Rust build, and
`scripts/bootstrap.sh` never needs anything `scripts/bootstrap-android.sh` installs.

## Merging: checks that must pass

`main` has no branch protection, so this is a rule whoever merges follows (a maintainer decision). Merge only when
every check CI's planner (`scripts/ci-plan.py`, run by `preflight`) selects for the PR's paths has passed. A job the
planner skips is not applicable: the `ui-test`, `rust-linux` and `android` checks pass when the plan skipped their job.
`preflight`'s job summary shows the plan and its reasons.

| Paths changed | Must pass |
|---------------|-----------|
| Docs and other non-build files only | `preflight` and lint's `SwiftFormat` |
| Apple paths (`PubkyApp*/`, `PubkyApp.xcodeproj/`, `Config/`, `Packages/`, `project.yml`, the Apple-only scripts and `.github/actions/setup/`) | `preflight`, `SwiftFormat`, `build-and-unit-test`, `project-drift` when planned, and every `ui-test (…)` shard the planner selects, then `ui-test` |
| `android/` and the files in `ANDROID_ONLY_EXACT_FILES` in `scripts/ci-plan.py`, each added, modified or deleted in place | `preflight`, `SwiftFormat`, `android-build`, `android` and the emulator job (below) |
| Shared `rust/` and `shared/` | every platform: the Apple jobs with their UI tests, `rust-linux-tests` and `rust-linux`, the Android jobs and the emulator job |
| A rename or copy (or another status than add, modify or delete) of any path outside the non-build files, an Android-only one included | every platform, plus `project-drift` when planned |
| `ci.yml`, the planner and its tests, any unknown path | every platform, plus `project-drift` when planned |

- Once the `android-emulator` job exists in `ci.yml`, it must pass for every change under `android/`, `rust/` and
  `shared/`.
- The table is what the planner schedules. Separately, the merge rule for UI tests: a change under `PubkyApp/`,
  `Config/` or `project.yml`, and a `rust/` change outside the exception below, waits for every `ui-test (…)` shard
  CI runs for it to pass, none left running. For any other Apple path (a change only to unit tests, for example),
  the requirement is whatever `scripts/ci-plan.py` schedules.
- One exception, for a `rust/` change: the iOS `ui-test (…)` shards may be left running and not waited for only when
  all three hold. (a) Every changed Rust line is test-only (`#[cfg(test)]`), Android-only
  (`cfg(target_os = "android")`), or comments and docs. (b) The independent review confirmed that the locked
  dependency and feature tree for the iOS targets (`aarch64-apple-ios` and `aarch64-apple-ios-sim`) is unchanged.
  (c) `build-and-unit-test` passed.
- A UI-test run left running is still a backstop: if it fails because of the merged change, `main` is broken, and
  fixing it comes before any other merge.

## Independent review

Before merge, a reviewer who has not seen the author's reasoning reads the diff: a person, or an agent started fresh
with only the requirement, this file and the diff. Address what it finds or answer it in the PR. A self-review is
not an independent review and is not described as one.
