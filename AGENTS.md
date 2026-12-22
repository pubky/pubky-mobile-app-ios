# AGENTS.md

Rules for anyone, human or agent, changing this repository. `CLAUDE.md` is a symlink to this file.

Open a document when the task needs it, not all of them up front. [`README.md`](README.md) says what the iPhone app
does and what works today. [`docs/architecture.md`](docs/architecture.md) is how it is built (sign-in, sessions, the
Rust crate, the write side); it is long, so find the section for the area you are changing by its headings and read
that, not the whole file. [`docs/fixtures.md`](docs/fixtures.md) has the debug fixtures and `-ui*` launch flags, for UI
tests and the simulator check. Behaviour and data follow the web app (`pubky/pubky-app`); design follows the "Pubky
SHADCN" Figma library. When those docs and this file disagree with the code, the code wins: fix the doc.

**Android:** before changing anything under `android/` or the Android scripts in `scripts/` (`ANDROID_ONLY_EXACT_FILES`
in `scripts/ci-plan.py`), read [`android/AGENTS.md`](android/AGENTS.md). The Android rules are there, not here.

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
  today", `docs/fixtures.md`, `Config/Local.xcconfig`, `Vendor/`) are the iOS ones. Android's are in
  [`android/AGENTS.md`](android/AGENTS.md).
- Android follows the iPhone app for behaviour, the web app for product meaning and the Figma library for visual
  intent. It uses Android's own navigation, system controls and accessibility, not a copy of iOS chrome.
- A change under `rust/` or `shared/` is a change to every app that consumes it. For `rust/`, run the crate's own
  tests first (the commands are in `docs/architecture.md`, under "Maintenance"). For both, run each consuming app's
  build and unit tests, and its UI tests when behaviour a user sees changed. A platform you could not run locally is
  listed under "Not verified" with what CI covered for it.
- Each platform builds without the other's toolchain: `scripts/bootstrap.sh` and
  `rust/pubky-app-specs-ffi/build_ios.sh` never need the Android NDK, and the Android build never needs Xcode.
  Generated bindings and compiled libraries stay git-ignored, as `Packages/PubkyAppSpecsKit/Vendor/` is.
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

Before pushing Swift changes, run `swiftformat .` with the version pinned in `.github/workflows/lint.yml`, matching
`--minversion` in `.swiftformat`.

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

## Merging

Whoever merges, and the independent reviewer (below), reads [`docs/merging.md`](docs/merging.md) first: which checks
must pass for which paths, and when the iOS `ui-test (…)` shards may be left running.

## Independent review

Before merge, a reviewer who has not seen the author's reasoning reads the diff: a person, or an agent started fresh
with only the requirement, this file, the applicable rules it links to and the diff. The reviewer reads
[`docs/merging.md`](docs/merging.md), and [`android/AGENTS.md`](android/AGENTS.md) for a change that affects Android,
including one under `rust/` or `shared/`. Address what it finds or answer it in the PR. A self-review is not an
independent review and is not described as one.
