# Android rules

Rules for changing the Android app (`android/`) and the Android scripts in `scripts/` (the files named in
`ANDROID_ONLY_EXACT_FILES` in `scripts/ci-plan.py`). `CLAUDE.md` is a symlink to this file. The repository-wide rules
in [`../AGENTS.md`](../AGENTS.md) apply too; this file holds Android's own.

Paths in this file are from the repository root, and the scripts run from there; the Gradle commands run from
`android/`.

[`README.md`](README.md) has the layout, the pins and where each came from, and the identity
(application ID, minimum Android version) the maintainer decided.

## Android setup

- Linux x86_64: `scripts/bootstrap-android.sh` installs the pinned JDK, Android command-line tools, SDK platform,
  build tools and NDK into your home directory, checking every download against a pinned checksum; then
  `eval "$(scripts/bootstrap-android.sh --print-env)"` sets `JAVA_HOME`, `ANDROID_HOME` and `ANDROID_NDK_HOME`. Apple
  Silicon: the manual steps in `android/README.md` ("Setup on Apple Silicon"), with an ARM64 emulator.
- `scripts/build-android-rust.sh` builds the shared crate for arm64-v8a and x86_64, generates its Kotlin bindings and
  checks the libraries, into the git-ignored `android/rust-adapter/generated/`. The Gradle build needs it: run it once
  per checkout and again after any change under `rust/`.
- Every version is in `android/gradle/libs.versions.toml` (and the JDK release and command-line tools in the script).
  Change a version there, never in a module's build file, then regenerate `android/gradle/verification-metadata.xml`
  as `android/README.md` ("Dependency verification") says and review its diff, and the licence notices ("Licence notices" there).

## Android commands

From `android/`:

| What | Command |
|------|---------|
| Debug build | `./gradlew assembleDebug` |
| Minified build (R8, signed with the debug key) | `./gradlew assembleMinified` |
| Unit tests only (the fast loop) | `./gradlew testDebugUnitTest` |
| Android lint (any warning fails) | `./gradlew lint` |
| Compile the UI tests | `./gradlew assembleDebugAndroidTest` |
| UI tests and `rust-adapter`'s instrumented tests (needs a running emulator) | `./gradlew connectedDebugAndroidTest` |
| Minified Rust smoke test and Nexus tests (needs a running emulator) | `./gradlew -Ppubky.testBuildType=minified connectedMinifiedAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=app.pubky.RustCrateSmokeTest,app.pubky.nexus.CrateV1MediaNamesTest,app.pubky.nexus.NexusDecodingTest` |
| The features under R8 (needs the script's own emulator, `testnet-build` and PostgreSQL: `android/README.md`, "The features under R8") | `./gradlew :app:assembleShrunk`, then `../scripts/ci-android-emulator.sh features app/build/outputs/apk/shrunk/app-shrunk.apk` |
| An update and a recovery build, installed over each other's data (needs what the row above does) | `../scripts/ci-android-emulator.sh upgrade-build build/upgrade`, then `../scripts/ci-android-emulator.sh upgrade build/upgrade` |
| `rust-adapter`'s instrumented tests with R8 over its test APK (needs a running emulator) | `./gradlew -Ppubky.testBuildType=minified :rust-adapter:connectedReleaseAndroidTest` |

CI's `android-build` job runs all of these except the five that need an emulator, whose APKs it builds, and its `android-emulator` job runs
those five on an x86_64 emulator with 16 KiB pages (`scripts/ci-android-emulator.sh`), and the account code against a
disposable testnet (`android/README.md`, "The account against a testnet"); the `android` job is their stable status
check.

## Android done means and tests

- The debug and minified builds succeed, lint passes and the unit tests pass. When anything a user can see or touch
  changed, the UI tests pass on an emulator too, and the emulator check below is done.
- Unit tests are JUnit tests in `android/app/src/test/` (or the module's own `src/test/`); UI tests are Compose tests in
  `src/androidTest/`. The same rules as iOS: one test per behaviour, a bug fix starts with a failing test, a UI test
  covers a whole journey.
- Every element a UI test touches has a test tag in `app.pubky.ui.TestTags`, and the test queries that constant,
  never visible copy. Copy is a string resource, never a literal in Kotlin.
- Debug-only code and dependencies live in `src/debug/` or `debugImplementation`, never in `src/main/`. The synthetic
  feed, which the `benchmark` build shares, lives in `src/synthetic/`.

## Emulator check before an Android PR is ready

There is no physical Android phone: every Android result is an emulator result and is recorded as one. This
repository's Linux server cannot run an emulator (no KVM); use the maintainer's MacBook (ARM64 image) or CI.

1. Install the debug build (or the minified build when the change touches R8 or the Rust integration) on an emulator.
2. Drive the changed flow by hand, including its failure path.
3. Attach a screenshot, or a video for anything that moves, to the PR, with the emulator image and variant.
4. List in the PR what an emulator cannot show (wallet hand-offs on real hardware, the hardware-backed Keystore, real
   radios, camera and pickers). Record runs in [`docs/acceptance-android.md`](../docs/acceptance-android.md); never
   record anything there that was not run.

## Android: never committed

`android/local.properties`, keystores (`*.jks`, `*.keystore`, `*.p12`) and signing properties, build output
(`build/`, `.gradle/`, `.kotlin/`), generated UniFFI bindings (`uniffi/`), native libraries (`jniLibs/`, `*.so`) and
everything in `android/rust-adapter/generated/`.
`.gitignore` lists them; never force-add one. The Android build never needs Xcode or the iOS Rust build, and
`scripts/bootstrap.sh` never needs anything `scripts/bootstrap-android.sh` installs.
