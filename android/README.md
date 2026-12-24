# Pubky for Android

The Android app: Kotlin and Jetpack Compose, built with Gradle. It calls the same Rust crate as the iPhone app
(`../rust/pubky-app-specs-ffi/`) and is to do what the iPhone app does, journey by journey, as listed in
[`../docs/feature-parity.md`](../docs/feature-parity.md). The rules for changes are in [`AGENTS.md`](AGENTS.md), and
the repository-wide ones in [`../AGENTS.md`](../AGENTS.md).

## What exists now

- A Gradle project that builds with pinned versions of every tool (see [Pins](#pins)), and a script that installs
  them on Linux.
- The app's shell: the iPhone app's six bottom bar destinations (Home, Search, Hot, Collections, Settings, Profile) in
  Material 3's navigation bar, whose labels grow with the font size as far as all six still fit whole and whose selected pill is never wider than its item, with the viewer's picture for Profile's icon where there is an account (see [The picture on Profile](#the-picture-on-profile)), one `NavHost` with a saved back stack per destination, system back and state restored
  after rotation and process death (`app.pubky.navigation`). The release and minified builds show it once an account is signed in. The debug and
  benchmark builds show it at once, over a [synthetic feed](#synthetic-feed-debug); in the benchmark build, whose feed is only read, [Settings](#settings) and [Collections](#collections)
  are a "Coming soon" screen.
- The [real account](#real-account): what the release and minified builds are, and the debug build on request. It signs in with a wallet, reads the real Nexus and
  writes to its homeserver. It has not met a real wallet, the public relay or a public homeserver yet, and under R8 it runs in CI only, as part of [the features under R8](#the-features-under-r8).
- The account's screens (`app.pubky.account`, see [Account screens](#account-screens)): signing in, waiting for the wallet,
  restoring, and what can go wrong. The debug build shows them on request, over a scripted account or the real one.
- Home's feed, a signed-in account's or, in the debug and benchmark builds, a synthetic Nexus's with a made-up viewer (see [Home feed](#home-feed)): the
  iPhone app's default stream (`HomeTimelineModel`, `HomeTimelineView`), with its loading, empty, error, refresh-error,
  page-error and paging states, pull to refresh, paging and its race rules, and a post card whose text has
  inline markdown, hashtags, mentions by name and web links that open in the browser (see [Post text](#post-text)), and
  its pictures, which open in a full-screen viewer, its videos and audio, which play, and other attachments (see
  [Pictures and attachments](#pictures-and-attachments)). Articles and collections have cards of their own, and an article
  its reading view (see [Articles and collections](#articles-and-collections)). A [real account's](#real-account) feed is under
  its own mutes and blur setting. A post's
  first web link has a card (see [Link previews](#link-previews)); players for YouTube and Vimeo, and X posts, are missing.
  The reader chooses the reach, sort and content in the filter drawer (see [Filters](#filters)), or one of their saved feeds
  in the tabs under the top bar (see [Saved feeds](#saved-feeds)).
- Hot, on the data Home reads (see [Hot](#hot)): the hot tags, the active users and the trending posts.
- Search, on the same data (see [Search](#search)): tags, people and posts for a text, and what carries the chosen tags.
- What a feed needs before it may show real people's posts: moderated posts and flagged people's pictures are blurred until the
  reader shows them, and posts by muted authors are left out (`app.pubky.moderation`, see
  [Moderation and mutes](#moderation-and-mutes)). Both are the viewer's to change.
- Another user's profile, on the same data (`app.pubky.profile`, see [Profile](#profile)): the overview
  and the tabs for posts, replies, followers, following, friends, tags and collections, opened from cards, mentions,
  links and lists of people. Where the viewer can write, people can be followed there and in the lists ([Following](#following)), and profiles and posts tagged ([Tagging](#tagging)).
- The viewer's bookmarks (`app.pubky.bookmarks`): saving a post from its card, and the list of
  what is saved, opened from Collections (see [Bookmarks](#bookmarks)).
- The Collections destination (`app.pubky.collections`), Follow and the viewer's own collections made,
  filled and deleted; and a collection's own page with its posts, wherever there is a feed (see [Collections](#collections)).
- A post's own screen (`app.pubky.post`, see [Post detail](#post-detail)): the post, the
  post it answers and its replies with paging, opened from a card, a reply, a reposted post or a link in text.
- The theme (`app.pubky.ui.theme`): the iPhone app's Pubky SHADCN colours, dark only as on iOS, and Inter Tight
  (`res/font/`, OFL licence in `app/src/main/assets/licenses/`) in Material 3's colour scheme and type scale; the
  spacing scale; the iPhone app's button styles (`PubkyButton`). Icons are the iPhone app's Lucide outlines as vector
  drawables (ISC licence beside the font's).
- The Nexus client (`app.pubky.nexus`), which reads, and asks Nexus to index the viewer after their first profile or when it does not know them, behind the screens that read Nexus, over the real
  transport or, in the debug and benchmark builds, a synthetic one: the iPhone app's Nexus v1 transport, its
  models and endpoint builders for posts, streams, users and files, post hydration and attachment resolution, and the
  iPhone app's account-scoped persistent read cache (`NexusCache`) with the local-first reads on top of it, with JVM
  tests over synthetic fixtures and real temporary directories (see [Nexus](#nexus) and [Nexus cache](#nexus-cache)).
- The shared Rust crate inside the app: `../scripts/build-android-rust.sh` cross-compiles it for arm64-v8a and x86_64
  and generates the Kotlin bindings; `rust-adapter` packages them with JNA and rustls-platform-verifier's Kotlin
  component; the application initialises the crate at start (see [The Rust crate](#the-rust-crate)). The adapter's
  public API so far is `PubkyCore` (initialisation), `PublicReads` (the crate's public reads), `V1MediaRules` (which
  v1 URIs name media, and their type), `GrantClient` (sign-in, session restore and sign-out; see
  [Grant client and session holder](#grant-client-and-session-holder)), which the account engine uses, and
  `SocialObjects` (the crate's builders of posts, tags, follows, mutes and bookmarks; see [Writing posts](#writing-posts)).
- JVM unit tests (the app container, the destinations, the Nexus client, Home's state holder, its card rules and the
  synthetic feed; the adapter's error mapping), Compose UI tests (the navigation journey, the bottom bar at twice the
  font size, and, debug only, Home's journeys), the Nexus tests on the device (`app.pubky.nexus`) and the Rust smoke test
  (`RustCrateSmokeTest`), which CI runs on an x86_64 emulator (see [Emulator check](#emulator-check)).
- CI: the `android-build` job in `../.github/workflows/ci.yml` builds the Rust crate for both ABIs and checks the
  libraries, assembles the debug and minified builds and checks their native libraries, assembles the instrumentation
  test APKs for debug and minified (the app's and `rust-adapter`'s), runs Android lint and the JVM unit tests;
  `android-emulator` runs the instrumented tests on an emulator. `android` is the required-check gate over both.
- Inside the adapter, under `GrantClient`: `withCancelToken` and `RustObjectOwner` (see
  [Cancellation and object lifetime](#cancellation-and-object-lifetime)), with their JVM unit tests, and
  `BindingLifetimeTest`, the adapter's own instrumented tests against the real library, which CI runs on the emulator.
- The crate's test library, in `rust-adapter`'s instrumented test APK: real TLS handshakes through the platform
  verifier and through the relay client against a loopback server, and Rust calling `V1MigrationProgressCallback` back
  into Kotlin, debug and with R8 (see [The test library](#the-test-library-tls-and-callbacks-on-the-device)).
- The binding contract tests, in `rust-adapter`'s instrumented test APK, debug and with R8: post and article bytes,
  media IDs, the validation limits and the crate's typed errors across the generated Kotlin bindings (see
  [Binding contract](#binding-contract-the-crates-data-rules-in-kotlin)).

- The wallet hand-off (`app.pubky.auth`): opening Pubky Ring or Bitkit with an authorization link, and receiving Ring's
  callback links (see [Wallet hand-off](#wallet-hand-off)).
- The account engine (`app.pubky.account`): sign-in, restore and sign-out over the parts above, as one observable state
  (see [Account engine](#account-engine)).
- Signing up (`app.pubky.signup`): "New here?", the phone number, the SMS code and the invite code they earn, with which Ring or Bitkit
  makes the pubky (see [Signing up](#signing-up)).
- The onboarding of an account without a profile (`app.pubky.onboarding`): the profile, tags of interest, people to follow and the welcome at
  Home (see [Onboarding](#onboarding)).
- The viewer's mutes and settings (`app.pubky.preferences`), read from their homeserver before the shell appears, and changed
  there from [Settings](#settings) and, for a mute, a profile (see [Viewer preferences](#viewer-preferences)).
- Deleting the account's data from its homeserver (`app.pubky.deletion`), from [Settings](#deleting-the-account). It has not met a real homeserver yet.
- The viewer's notifications (`app.pubky.notifications`): a tab on their own profile, a badge in the bottom bar and the
  read mark shared with web and iPhone (see [Notifications](#notifications)).
- The write core and the composer (`app.pubky.compose`): publishing, retrying, tagging, editing and deleting a post, and the screen to write
  one in, or an article with a cover. The [real account](#real-account) writes to its own homeserver; over the debug build's synthetic feed
  the homeserver is in the app's own process (see
  [Writing posts](#writing-posts)). Beside it, what the viewer just published, edited or deleted until Nexus knows it, and one draft per account.
- A run of that account code against a homeserver that exists only for the run, with a stand-in for the wallet (see
  [The account against a testnet](#the-account-against-a-testnet)).

Not yet: signing and a launcher icon.

## Layout

| Path | Holds |
|------|-------|
| `app/` | The application. Feature packages under `app.pubky` (`home/`, `post/`, `navigation/`), not a module per feature; shared UI in `ui/`, the theme in `ui/theme/`. |
| `app/src/main/kotlin/app/pubky/AppContainer.kt` | The composition root: the one place the object graph is built. `PubkyApplication` owns it. |
| `app/src/main/kotlin/app/pubky/account/` | The account: its engine and screens, and `RealAccount`, which starts the one the app is for. |
| `app/src/main/kotlin/app/pubky/acknowledgements/` | The [licence notices](#licence-notices): their list and texts, opened from Settings. |
| `app/src/main/kotlin/app/pubky/compose/` | The rules of writing a post or an article, the service that writes it, and the composer. |
| `app/src/main/kotlin/app/pubky/linkpreview/` | The cards of web links: what they are asked of, what is remembered, and the card. |
| `app/src/main/kotlin/app/pubky/media/` | The full-screen viewer of a post's pictures and videos, and its zoom as plain state; playing videos and audio: the rules, and the player over Media3. |
| `app/src/main/kotlin/app/pubky/moderation/` | What is blurred and hidden: the moderation rules, whom they flagged, and the viewer's policy. |
| `app/src/main/kotlin/app/pubky/nexus/` | The Nexus client. Its fixtures are in `app/src/test/resources/nexus/`, indexed by their README. |
| `app/src/main/kotlin/app/pubky/notifications/` | The viewer's notifications and the read mark they share with web and the iPhone. |
| `app/src/main/kotlin/app/pubky/pictures/` | Pictures: where they may come from, the client that fetches them, and their loading and caches over Coil. |
| `app/src/main/kotlin/app/pubky/posttext/` | Post text as data: the parser, its links and its cache. Plain Kotlin, no Android class. |
| `app/src/main/kotlin/app/pubky/support/` | The forms to Pubky's support desk and the service that sends them. |
| `app/src/main/kotlin/app/pubky/ui/TestTags.kt` | Every test tag a UI test queries. Tests never query visible copy. |
| `app/src/main/res/values/strings.xml` | All copy. Nothing user-visible is a literal in Kotlin. |
| `app/src/debug/` | The debug build, and the shrunk one its tests run in: `DebugPubkyApplication` (named by its manifest in place of `PubkyApplication`), the scripted account and what a launch's extras ask for, in `app.pubky.debug`. |
| `app/src/synthetic/` | The synthetic Nexus behind Home's feed, its pictures and its cache, also in `app.pubky.debug`. Compiled into the debug, benchmark and shrunk builds only. |
| `app/src/benchmark/` | The benchmark build only: `BenchmarkPubkyApplication`, whose Home shows the synthetic feed. |
| `app/src/shrunk/`, `app/proguard-shrunk.pro` | The shrunk build's manifest and the R8 rules of its test harness ([The features under R8](#the-features-under-r8)). |
| `app/src/test/` | JVM unit tests (JUnit 4). |
| `app/src/testDebug/` | JVM unit tests of `app/src/debug/` and `app/src/synthetic/`, and those that need the debug build's callback scheme (`AuthCallbackTest`). |
| `app/src/androidTest/` | Compose UI tests, the Rust smoke test and the Nexus tests on the device (`app.pubky.nexus`); they run on an emulator, against the debug build and (the smoke test and the Nexus tests) the minified one. |
| `app/src/androidTestDebug/` | Tests on the device, most of them Compose UI tests, that need the debug build's synthetic feed or scripted account, or call code R8 would have renamed; the minified test APK leaves them out, and the shrunk build holds them. |
| `app/src/sharedTest/` | Test code both `test` and `androidTest` compile: the JVM stand-in for the crate's v1 media rules and the corpus it is compared on. `androidTest` also reads `src/test/resources/`, the Nexus fixtures. |
| `app/proguard-minified.pro`, `app/proguard-minified-test.pro` | R8 rules of the `minified` build type only: what the minified tests call by name, and their test APK's rules. |
| `rust-adapter/` | The Android side of the Rust crate, and the app's only way to it: `PubkyCore`, `PublicReads`, the JNI entry point (`RustPlatform`) and the R8 rules (`consumer-rules.pro`). Its generated inputs are in `rust-adapter/generated/` (git-ignored), from `../scripts/build-android-rust.sh`; the Gradle build fails with that instruction when they are missing. |
| `rust-adapter/src/test/` | The adapter's JVM unit tests. |
| `rust-adapter/src/androidTest/` | The adapter's instrumented tests: they reach its internal API and the generated bindings, so they live in the module and run from its own test APK, which holds the module. `kotlin/app/pubky/rustadapter/testhooks/` drives the test library; the test APK's own manifest and resources (a device admin, a service in a process of its own, a network security config) are here too, never in the app. |
| `rust-adapter/proguard-test.pro` | R8 rules for that test APK in the minified run only: the test harness (runner, JUnit, test classes). |
| `macrobenchmark/` | The performance measurements, a test APK of its own over the benchmark build (see [Performance measurements](#performance-measurements)). Nothing depends on it. |
| `licences/` | The generator of the [licence notices](#licence-notices), and what it has to be told by hand. |
| `gradle/libs.versions.toml` | Every version: plugins, libraries, SDK levels, build tools and the NDK. |
| `gradle/verification-metadata.xml` | The SHA-256 of every dependency the build downloads (see [Dependency verification](#dependency-verification)). |
| `gradle/gradle-daemon-jvm.properties` | The JDK major version the build runs on. |

Package names (`namespace = "app.pubky"`) are independent of the application ID: changing the ID never moves code.

### Build types

| Build type | Application ID | R8 | Signed with | For |
|------------|----------------|----|-------------|-----|
| `debug` | `app.pubky.mobile.debug` | off | the local debug key | development, over the synthetic feed unless a launch asks for the [real account](#real-account); installs beside a release build |
| `release` | `app.pubky.mobile` | on, with resource shrinking | nothing (unsigned) | the store build, once signing is decided |
| `minified` | `app.pubky.mobile.minified` | on (copies `release`, plus `proguard-minified.pro`) | the local debug key | the minified tests: `RustCrateSmokeTest`, `CrateV1MediaNamesTest`, `NexusDecodingTest`, and the start on the sign-in screen |
| `benchmark` | `app.pubky.mobile.benchmark` | on (copies `release`) | the local debug key | the [performance measurements](#performance-measurements): the release build over the synthetic feed, profileable and not debuggable. Never distributed |
| `shrunk` | `app.pubky.mobile.shrunk` | on (copies `release`, plus `proguard-shrunk.pro`) | the local debug key | [the features under R8](#the-features-under-r8): the debug build's code and the instrumented tests as one app. Never distributed |

Debug-only code and dependencies go in `src/debug/` or `debugImplementation`, never in `src/main/`. Today that is the
synthetic feed (`src/synthetic/`, which the benchmark build shares) and the scripted account (`src/debug/`, see [Home feed](#home-feed) and
[Scripted account](#scripted-account-debug)) and two dependencies from Compose: the preview tooling
(`ui-tooling`) and the test manifest (`ui-test-manifest`). Every `assemble` of a variant runs
`check<Variant>SyntheticFeed` (`app/build.gradle.kts`), a marker-based check: it searches the APK's dex files and
manifest for strings that only one part of the code has and that R8 does not rename.

| Build | Must hold | Fails on |
|-------|-----------|----------|
| `release`, `minified` | the real account's: the relay the account engine signs in through, Homegate's address and the directory of the real feed's pictures | the synthetic feed's and the debug build's |
| `benchmark` | the synthetic feed's: its `.invalid` host, its cache directory name, a fixture author's name and its clips' | the real account's, which would make requests, and the debug build's |
| `debug` | all of them, among them the debug code's package and application class and the scripted account's directory and secret | the instrumented tests': their runner and the crate's test library |
| `shrunk` | all that `debug` must, and the instrumented tests' | nothing, so the search is known to find what it looks for |

`release`, `minified` and `benchmark` fail on the instrumented tests' strings too, and a build type the check does not know fails the build.

A variant with no APK to search fails. It finds those strings, not every trace of debug code, and that the real account is
in an APK does not show that it works there. Its result is in
`app/build/reports/synthetic-feed/`. App bundles (`bundle…`) are not checked; no build is distributed yet.

## Identity

These are the maintainer's decisions. Each is set in one place; the application ID stops being changeable at the first
store upload, and the minimum version can be raised later but not usefully lowered once features rely on it.

- **Application ID** `app.pubky.mobile` (the iOS bundle ID), with `.debug`, `.minified` and `.benchmark` suffixes. Decided by the
  maintainer on 21 December 2026. Set in
  `applicationId` in `app/build.gradle.kts`. Pubky's Tauri app (`pubky/pubky-app-wrapped`) declares the identifier
  `app.pubky.apps` in `src-tauri/tauri.conf.json`, which Tauri uses as the Android application ID; it commits no
  Android project of its own.
- **Minimum Android version** API 28 (Android 9). Decided by the maintainer on 21 December 2026. Set in `minSdk` in
  `gradle/libs.versions.toml`. The planned dependencies
  need at least API 24 (Compose 1.13 and Material 3 1.5 declare `minSdkVersion` 24; `rustls-platform-verifier-android`
  0.1.1 declares 22; JNA 5.19.1's AAR declares none). API 28 still reaches about 97% of active devices (API 26: about
  99%; Android Studio's distribution data, `dl.google.com/android/studio/metadata/distributions.json`, read
  21 December 2026), and gives the session storage of M3 the Keystore features added in Android 9 (StrongBox, keys
  usable only while the device is unlocked).
- **Distribution owner** and signing: none. The release build is unsigned and no key is committed.
- **Callback URL schemes**: `pubkyapp` for release, `pubkyapp-debug` for debug, `pubkyapp-minified` for minified and
  `pubkyapp-benchmark` for benchmark, set by `authCallbackScheme` in `app/build.gradle.kts` (see [Wallet hand-off](#wallet-hand-off)).

## Setup on Linux (x86_64)

```sh
scripts/bootstrap-android.sh            # from the repository root; asks you to accept the Android SDK licences
eval "$(scripts/bootstrap-android.sh --print-env)"   # JAVA_HOME, ANDROID_HOME and ANDROID_NDK_HOME for this shell
scripts/build-android-rust.sh           # the shared Rust crate for both ABIs, into rust-adapter/generated/
cd android && ./gradlew assembleDebug
```

Gradle fails until `scripts/build-android-rust.sh` has run in the checkout (and again after any change under `rust/`).
That step needs [rustup](https://rustup.rs) and Python 3.9 or later: the crate's `rust-toolchain.toml` makes rustup
fetch Rust 1.99.1, and the script adds the two Android targets itself. A cold run takes a few minutes.

The script needs `curl`, `unzip`, `tar`, `sha1sum` and `sha256sum`, and installs into your home directory only: the
JDK under `~/.local/jdks`, the SDK under `~/Android/Sdk` (`PUBKY_JDK_DIR` and `PUBKY_ANDROID_SDK` move them). It
checks every download against a pinned checksum, writes `sdk.dir` into the git-ignored `local.properties`, and keeps
whatever is already installed at the pinned version, so running it twice is safe. It installs the NDK the catalog pins
(for the Rust crate) and no emulator.
It never needs Xcode or the iOS Rust build, and nothing it installs is needed by the iOS build.

## Setup on Apple Silicon

The same pins as the script, done by hand. First run on a MacBook (Apple M3 Pro, macOS 27.2) on 22 December 2026,
which corrected these steps (where the command-line tools go, the environment in step 3); the run is recorded in
[`../docs/acceptance-android.md`](../docs/acceptance-android.md). Every command below ran as shown then, with two
exceptions in the emulator section: `adb wait-for-device` (that run polled `sys.boot_completed` only, the loop after
it), and the block that exports `PUBKY_EMULATOR_SDK` and `PUBKY_EMULATOR_OUT`, creates the output directory and runs
`ci-android-emulator.sh instrument`, which was written after the run and has not been run as shown.
Everything goes under your home directory: no sudo, no Homebrew, no change to your shell profile or to Xcode. Steps 1
to 3 take about 4 GB on disk (the JDK 335 MB, the SDK 3.6 GB, most of it the NDK).

1. JDK: download Temurin `jdk-21.0.13.1+2` for macOS aarch64,
   `https://github.com/adoptium/temurin21-binaries/releases/download/jdk-21.0.13.1%2B2/OpenJDK21U-jdk_aarch64_mac_hotspot_21.0.13.1_2.tar.gz`,
   check `shasum -a 256` gives `48067f2b7c958ed104a9d8a5749be7d25220b0a356b4d2d1bcfaab3e16ad0b14`, and extract it
   with `mkdir -p ~/.local/jdks && tar -xzf <archive> -C ~/.local/jdks`.
2. Command-line tools 22.0: download
   `https://dl.google.com/android/repository/commandlinetools-mac_arm64-15859902_latest.zip` and check `shasum -a 1`
   gives `c4e0dbc53f1a4ce04fc2b11d4e2c4675001a95af` (the checksum Google publishes in its repository manifest). The
   archive's top directory is `cmdline-tools/`, and sdkmanager must sit under a directory named for its version, so
   unzip it elsewhere and move that directory into place:

   ```sh
   mkdir -p ~/Android/Sdk/cmdline-tools
   unzip -q <archive> -d <empty directory>
   mv <empty directory>/cmdline-tools ~/Android/Sdk/cmdline-tools/22.0   # .../22.0/bin/sdkmanager now exists
   ```

3. Set the environment for this shell (every later step needs it; the Linux script's `--print-env` does the same):

   ```sh
   export JAVA_HOME="$HOME/.local/jdks/jdk-21.0.13.1+2/Contents/Home"
   export ANDROID_HOME="$HOME/Android/Sdk"
   export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/30.0.16248370"
   ```

   Then accept the licences and install the packages; sdkmanager checks each download against Google's SHA-1:

   ```sh
   ~/Android/Sdk/cmdline-tools/22.0/bin/sdkmanager --sdk_root="$ANDROID_HOME" --licenses
   ~/Android/Sdk/cmdline-tools/22.0/bin/sdkmanager --sdk_root="$ANDROID_HOME" \
     --install "platforms;android-37.2" "build-tools;37.0.0" "ndk;30.0.16248370"
   ```

4. Rust: install [rustup](https://rustup.rs) if you have none (an existing one works); Python 3.9 or later must be on
   `PATH`. From the repository root run `scripts/build-android-rust.sh` (rustup fetches Rust 1.99.1 and the Android
   targets; the script uses the NDK's `darwin-x86_64` tools, which are universal binaries and run natively). A cold
   run took 4 minutes. Its "Unable to auto-format ... using ktlint" warnings are expected: nothing here installs
   ktlint.
5. `echo "sdk.dir=$HOME/Android/Sdk" > android/local.properties`, then `cd android && ./gradlew assembleDebug`.

`gradle/verification-metadata.xml` already lists the macOS `aapt2` artifact, which AGP picks by host OS.

### An ARM64 emulator on the Mac

The ARM64 twin of CI's image: API 37.2, Google APIs, arm64-v8a with 16 KiB pages (`google_apis_ps16k`, r8), on
emulator 37.3.10 (the revision CI pins) with platform-tools 37.0.3. About 10 GB more on disk (the image 8.2 GB, the
emulator 1.2 GB) and 1.5 GB for the AVD. With the environment from step 3:

```sh
~/Android/Sdk/cmdline-tools/22.0/bin/sdkmanager --sdk_root="$ANDROID_HOME" \
  --install "emulator" "platform-tools" "system-images;android-37.2;google_apis_ps16k;arm64-v8a"
echo no | ~/Android/Sdk/cmdline-tools/22.0/bin/avdmanager create avd -n pubky-arm64 \
  -k "system-images;android-37.2;google_apis_ps16k;arm64-v8a" -d pixel_6
```

avdmanager prints "Could not load devices from .../devices.xml" for this image and still creates a complete AVD. To
match CI's AVD, set `hw.ramSize=8192`, `disk.dataPartition.size=6G` and `hw.keyboard=yes` in
`~/.android/avd/pubky-arm64.avd/config.ini`. Boot it headless with CI's flags (hardware accelerated through macOS's
Hypervisor framework; it booted in 25 s), wait for `sys.boot_completed`, then turn animations off as CI does:

```sh
~/Android/Sdk/emulator/emulator -avd pubky-arm64 -no-window -no-audio -no-boot-anim -no-snapshot \
  -gpu swiftshader_indirect -camera-back none -camera-front none -accel on &
~/Android/Sdk/platform-tools/adb wait-for-device
until [ "$(~/Android/Sdk/platform-tools/adb shell getprop sys.boot_completed | tr -d '\r')" = 1 ]; do sleep 5; done
for s in window_animation_scale transition_animation_scale animator_duration_scale; do
  ~/Android/Sdk/platform-tools/adb shell settings put global "$s" 0
done
~/Android/Sdk/platform-tools/adb shell getprop ro.product.cpu.abi   # arm64-v8a
~/Android/Sdk/platform-tools/adb shell getconf PAGE_SIZE            # 16384
```

Then run the emulator commands under [Commands](#commands) from `android/`. The script CI uses,
`../scripts/ci-android-emulator.sh`, refuses `install` and `start` off Linux with KVM, but its `instrument`,
`instrument-self` and `launch` commands only need `adb` and run on the Mac. Only `start` and `stop` create the output
directory, so create it yourself; its default, `./emulator-output`, is not git-ignored, so put it under
`android/build/`. From the repository root:

```sh
export PUBKY_EMULATOR_SDK="$HOME/Android/Sdk"
export PUBKY_EMULATOR_OUT="$PWD/android/build/emulator-output"
mkdir -p "$PUBKY_EMULATOR_OUT"
apk=android/app/build/outputs/apk
scripts/ci-android-emulator.sh instrument $apk/debug/app-debug.apk \
  $apk/androidTest/debug/app-debug-androidTest.apk app.pubky.mobile.debug
```

`instrument-self` and `launch` take the arguments CI's `android-emulator` job gives them (`.github/workflows/ci.yml`),
with the APKs from `android/*/build/outputs/apk/`; the script reads the runner's `OK (n tests)` as in CI. Stop the
emulator with `~/Android/Sdk/platform-tools/adb emu kill`, and Gradle with `./gradlew --stop` from `android/`.

## Commands

From `android/`, with the environment from `--print-env`, after `../scripts/build-android-rust.sh` has run once in the
checkout (and again after any change under `../rust/`):

| What | Command |
|------|---------|
| Debug build | `./gradlew assembleDebug` |
| Minified build (R8) | `./gradlew assembleMinified` |
| JVM unit tests | `./gradlew testDebugUnitTest` |
| Android lint (warnings fail) | `./gradlew lint` |
| Compile the UI tests | `./gradlew assembleDebugAndroidTest` |
| UI tests on a running emulator | `./gradlew connectedDebugAndroidTest` |
| Compile the tests against the minified build | `./gradlew -Ppubky.testBuildType=minified assembleMinifiedAndroidTest` |
| Minified Rust smoke test and Nexus tests on a running emulator | `./gradlew -Ppubky.testBuildType=minified connectedMinifiedAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=app.pubky.RustCrateSmokeTest,app.pubky.nexus.CrateV1MediaNamesTest,app.pubky.nexus.NexusDecodingTest` |
| The adapter's instrumented tests on a running emulator (`connectedDebugAndroidTest` runs them too) | `./gradlew :rust-adapter:connectedDebugAndroidTest` |
| The same with R8 over the adapter's test APK | `./gradlew -Ppubky.testBuildType=minified :rust-adapter:connectedReleaseAndroidTest` |
| Measure performance on a running emulator | see [Performance measurements](#performance-measurements) |
| Check which app each APK holds, the real account or the synthetic feed ([Build types](#build-types)) | runs with every `assemble…`; alone: `./gradlew checkMinifiedSyntheticFeed` (or `checkDebugSyntheticFeed`, `checkReleaseSyntheticFeed`, `checkBenchmarkSyntheticFeed`, `checkShrunkSyntheticFeed`) |
| The features under R8: build, and run | `./gradlew :app:assembleShrunk`, then `../scripts/ci-android-emulator.sh journeys app/build/outputs/apk/shrunk/app-shrunk.apk` on a running emulator; with the testnet, as CI, `features` in place of `journeys`, which needs more ([The features under R8](#the-features-under-r8)) |
| Check an APK's native libraries | `python3 ../scripts/android_rust.py check-apk app/build/outputs/apk/minified/app-minified.apk arm64-v8a x86_64` |
| What CI runs | `./gradlew assembleDebug assembleMinified assembleDebugAndroidTest lint testDebugUnitTest`, the minified test APKs (`-Ppubky.testBuildType=minified assembleMinifiedAndroidTest :rust-adapter:assembleReleaseAndroidTest`), `:app:assembleShrunk`, `check-test-apk` on all three and `check-apk` on the debug and minified APKs |

## The Rust crate

`../rust/pubky-app-specs-ffi`, the crate the iPhone app uses, built for Android by `../scripts/build-android-rust.sh`
(from the repository root, after `eval "$(scripts/bootstrap-android.sh --print-env)"`; again after any change under
`rust/`). Rust 1.99.1, pubky 0.20.0 and UniFFI 0.25.3 are the crate's own pins; nothing here changes them. It:

1. builds the library for `aarch64-linux-android` (arm64-v8a) and `x86_64-linux-android` (x86_64) against API
   `minSdk` with the pinned NDK's clang. Every setting is scoped to those target triples (`CARGO_TARGET_<TRIPLE>_*`,
   `CC_<triple>`, `AR_<triple>`), so the host build and the Apple build are untouched; LOAD segments are aligned to
   16 KiB (`-z max-page-size=16384`);
2. builds those libraries with `CARGO_PROFILE_RELEASE_STRIP=none`, because UniFFI generates the bindings from the
   library's metadata; the crate's `strip = "symbols"` stays for every other build;
3. generates the Kotlin bindings with the crate's own `uniffi-bindgen`, built for the host from the same lockfile (so
   the same UniFFI), from each ABI's library, and fails unless they are identical; then makes every top-level
   declaration `internal` (`../scripts/android_rust.py internalize`), so no generated type can leave the
   `rust-adapter` module. Package `app.pubky.rustadapter.ffi` (`uniffi.toml`, `[bindings.kotlin]`). One fix to
   UniFFI 0.25.3's output on the way: an error field named `message` (`AppError::Validation`, `SpecsError::Validation`)
   is declared beside the `message` it overrides from `Throwable` and does not compile, so it becomes that override;
4. strips the copies that will be packaged (`llvm-strip --strip-all`; the dynamic symbols JNA resolves stay): about
   4.7 MB for arm64-v8a and 5.8 MB for x86_64;
5. copies rustls-platform-verifier's Kotlin component (a local Maven repository inside the
   `rustls-platform-verifier-android` crate) from the crate `cargo metadata --locked` resolves for Android;
6. checks the stripped libraries (`../scripts/android_rust.py check-libs`): exactly the two ABI directories with one
   library each, all real directories and regular files (a symbolic link, the checked directory included, is refused,
   dangling or not); a 64-bit shared object for the right machine; every LOAD segment aligned to 16 KiB or more; no
   symbol table or debug sections; only Android system libraries needed (`libc`, `libm`, `libdl`, `liblog`,
   `libandroid`);
   UniFFI's contract-version function and the JNI entry point (`Java_app_pubky_rustadapter_RustPlatform_nativeInit`)
   exported; no test entry point exported (any symbol matching `test_hooks` or `testhooks`), and no SONAME but its own;
7. builds the test library the same way (the same release profile, `panic = "abort"` included) with the crate's
   off-by-default `android-test-hooks` feature, in its own target directory (`target/android-test-hooks/`), as
   `libpubky_app_specs_ffi_testing.so` with that SONAME; generates its bindings and moves them to package
   `app.pubky.rustadapter.ffi.testhooks`, loading that library (`internalize --package --library`); and checks it
   (`check-test-libs`): the same rules, except that it must export each test entry point by name (the JNI one and the
   three UniFFI functions), so the pattern step 6 checks the shipped libraries against is proven on every build to
   match the names the feature really exports. The feature does nothing outside an Android target: the crate compiles
   the module only for `target_os = "android"` with the feature on (or its own unit tests), so no iOS or host build
   can hold it, feature or not.

The output goes to `rust-adapter/generated/` (`jniLibs/<abi>/`, `kotlin/`, `maven/`, `test-hooks/`), git-ignored and
replaced as a whole only when every step passed. The test library doubles the Rust build; its first build in a checkout
compiles every dependency again in its own target directory. `--abi x86_64` builds one ABI; a cold x86_64 build took 81 s on this repository's
Linux server.

### In the app

- `rust-adapter` compiles `generated/kotlin/` with its own code and packages `generated/jniLibs/`. Its dependencies:
  JNA 5.19.1 as the AAR (`libjnidispatch.so` per ABI), kotlinx-coroutines 1.11.0 (the bindings' async calls; an `api`
  dependency, since the adapter's API is `suspend`), and `rustls:rustls-platform-verifier:0.1.1` from
  `generated/maven/` only (an `exclusiveContent` repository in `settings.gradle.kts`; checksummed like every artifact).
  The app keeps only arm64-v8a and x86_64 (`abiFilters`), dropping JNA's other ABIs.
- `PubkyApplication.onCreate` calls `PubkyCore.initialize`: it loads `libpubky_app_specs_ffi.so`, calls the crate's
  one JNI function (`RustPlatform.nativeInit`), which hands rustls-platform-verifier the JVM and the application
  context, and touches the bindings so they check their contract with the library. A missing library or a mismatch
  throws, and the app does not start. Until `nativeInit` has run, the crate builds no HTTP client: every call that
  needs one fails as `AppError::Network` (`PublicReadException.Unreachable`). No client the app builds uses the verifier
  now, but one left on reqwest's default would, and its use before initialisation is a panic and so a crash
  (`../rust/pubky-app-specs-ffi/src/platform.rs`). JNA then loads the same library, by the same name, and gets the same
  handle.
- R8 (`rust-adapter/consumer-rules.pro`): JNA, the generated bindings (JNA reads them by name) and the verifier's
  Kotlin component (Rust calls it by name) are kept whole; `RustPlatform`'s native method keeps its name.
- The APKs are checked by `../scripts/android_rust.py check-apk`: per ABI, exactly `libpubky_app_specs_ffi.so`,
  `libjnidispatch.so` and Compose's `libandroidx.graphics.path.so`, each stored uncompressed at a 16 KiB-aligned
  offset and 16 KiB LOAD-aligned for its machine. A dependency that starts packaging native code fails the check until
  it is added there. `zipalign -c -P 16 -v 4` agrees on the minified APK. Nothing of the test library may be in it,
  whatever a file is called: no native library may export a test entry point or carry the test library's SONAME, and
  no `classes*.dex` may hold the test bindings' package or the test library's name (`pubky_app_specs_ffi_testing`, a
  string the bindings load by, which survives R8 when class names do not).
- `RustCrateSmokeTest` (`app/src/androidTest/`) is the minified smoke test: the crate was initialised at start and
  initialising again is a no-op; a public read of a bad address crosses the bindings asynchronously and comes back as
  `PublicReadException.Invalid`; the verifier's `verifyCertificateChain` is still there after R8. It makes no HTTP
  request and no TLS connection: real handshakes through the verifier run in `rust-adapter`'s test APK, against the
  test library (see [The test library](#the-test-library-tls-and-callbacks-on-the-device)), not in the app. Building
  the crate's client does start its PKARR DHT node, which binds a UDP socket and may send bootstrap packets.
- `rust-adapter`'s manifest holds the INTERNET permission, merged into the app: without it Android refuses the DHT
  node's socket, the client cannot be built and every read fails as `Unreachable`. The first emulator run of the smoke
  test found exactly that.
- The minified instrumentation APK leaves out the libraries the app already has and runs against the app's copies, so
  what the test runner, JUnit and the smoke test use from them (AndroidX tracing, Kotlin and kotlinx.coroutines
  classes) has to survive R8: `proguard-minified.pro` keeps those classes. CI checks it before any emulator starts:
  `../scripts/android_rust.py check-test-apk` reads both APKs with the build tools' `dexdump` and fails on any class,
  method or field that code refers to and neither APK defines. Without these rules the runner crashed at start on the
  emulator (`androidx.tracing.Trace`).

### Cancellation and object lifetime

M3 holds the crate's objects (`AppSession`, `GrantAuthFlow`, `CancelToken`, later `V1Migration`) and makes long calls on
them. Two internal building blocks in `rust-adapter` cover what the generated bindings leave out; `RustGrantClient` is
built on them. What UniFFI 0.25.3's Kotlin does, read from its templates (`ObjectRuntime.kt`, `ObjectTemplate.kt`, `Async.kt`) and
the generated file:

- Each object (`FFIObject`) counts the calls running on it, starting at 1 for the object itself. `destroy()` (also
  `close()`) gives that 1 back once, by compare-and-set, so a second or concurrent call does nothing, and the Rust
  object is freed when the count reaches 0: a synchronous call already running is never cut short.
- A new call is refused only when the count is already 0, with a plain `IllegalStateException` ("… has already been
  destroyed"). After `destroy()`, while another call is still running, a new call is let through.
- An async method holds the count only while its Rust future is created, not while it is awaited. The future holds its
  own reference to the Rust object (the scaffolding clones the `Arc` when it lifts `self`), so the object stays alive
  until the future ends, but the Kotlin wrapper may already be destroyed.
- An object passed as an argument (a `CancelToken`) is lowered with the count taken and given back before the call
  runs: destroying it at that moment is a use-after-free.
- A cancelled coroutine resumes at once with `CancellationException` and frees the Rust future, which drops it. The
  crate's calls run their work in a task on the crate's own runtime (`work()` in `auth.rs`), which dropping does not
  stop: it runs to its end unless its `CancelToken` is cancelled. Kotlin never cancels the token itself.
- No `Cleaner` or finalizer: an object never closed leaks its Rust side.

What the adapter adds:

- `withCancelToken { token -> crateCall(…, token) }` (`CancelTokens.kt`). It makes a token, runs the call outside the
  caller's cancellation and on `Dispatchers.Default` (after its first suspension: a caller's dispatcher whose executor
  refuses a task would cancel the call), cancels the token when the caller is cancelled, waits until Rust has
  answered, whatever the cancel did, and closes the token after. A caller cancelled before the call gets
  `CancellationException` with no token made and no call; one cancelled during or just after the call gets its own
  `CancellationException` once Rust has answered, never Rust's answer, and a value Rust returned anyway goes to
  `discard` (pass `close` for a UniFFI object). A caller not cancelled gets Rust's value or error as is:
  `AppException.Cancelled` stays that typed error. A failure to cancel, discard or close never replaces the error being
  thrown; it is added to it as suppressed. A cancelled caller waits as long as the crate takes to read the token.
  The iPhone app's `withCancelToken` (`PubkyApp/SDK/LiveGrantAuthClient.swift`) also cancels the token and waits for
  Rust, but calls the crate even when already cancelled (its handler then cancels the token at once), returns Rust's
  answer to a cancelled caller (discarding nothing), and maps errors to `SessionCallError`.
- `RustObjectOwner(object, name)` (`RustObjectOwner.kt`) owns one object: `borrow { }` holds it for the whole block,
  awaited calls included; `close()` refuses every later `borrow` with `RustObjectClosedException`, at once, and closes
  the object when the last running `borrow` ends (or at once when none is). `close()` is idempotent and safe from
  several threads, and never waits. A close that fails at the end of a `borrow` whose block threw is added to the
  block's error as suppressed, as with Kotlin's `use`. An object passed to another call is passed inside its own
  `borrow`.

Tests: `CancelTokensTest` and `RustObjectOwnerTest` (JVM, `rust-adapter/src/test/`) stage every race with stand-ins
and gates, no sleeps (a 30 s JUnit timeout only stops a test that went wrong): cancelled before, during and after the
call, a typed `Cancelled` without cancellation, an object returned to a cancelled caller, a caller whose executor was
shut down, a cancel that throws, close during a call, double close, close from two threads, close racing a call, a
failing close after a failing call.
`BindingLifetimeTest` (`rust-adapter/src/androidTest/`) runs against the real library on the emulator: real
`CancelToken`s made, used and closed 500 times through an owner, closed during a call and from two threads, a real
token through `withCancelToken` into `restoreSession`, and 500 callers cancelled mid-call, after which every token is
freed and no continuation is left in the bindings' handle map. Those tests never initialise the crate, so its TLS gate
stays closed and every call answers `AppException.Network` before building a client: nothing reaches a network. The
cost is that Rust never gets far enough to read a token; a token cancelled mid-call and seen by Rust is covered only by
the crate's own Rust tests and the JVM stand-ins.

### The test library: TLS and callbacks on the device

Some things cannot be reached through the app's library without a network or a session: a TLS handshake, through
rustls-platform-verifier or the PKARR relay client, and Rust calling a Kotlin callback. The crate's `android-test-hooks` feature
(`../rust/pubky-app-specs-ffi/src/test_hooks.rs`, off by default) adds entry points for them, and only
`../scripts/build-android-rust.sh` turns it on, for `libpubky_app_specs_ffi_testing.so`, which only APKs that hold tests
package: the adapter's instrumentation APK (`androidTest` source set), with the bindings of its own described here, the app's debug
one, for [the account's testnet run](#the-account-against-a-testnet), and the `shrunk` build, which holds that one's tests
([The features under R8](#the-features-under-r8)). The app's library, its other APKs and the iOS framework never
contain them: the crate compiles them only for an Android target with the feature on, `check-libs` fails a library that holds any of them,
`check-apk`, which CI runs on the debug and the minified APK, an APK that does (see above), and `check<Variant>SyntheticFeed` every build
but `shrunk` that names the test library; the iOS build and the default bindings are what
they were without the feature.

- `test_hooks_https_get(url, timeout_ms)`: one GET through the crate's TLS gate (the check `http_client()` makes) and a
  reqwest client with reqwest's default TLS (`reqwest::Client::builder().build()`), rustls with
  rustls-platform-verifier. On Android this hook is the one path in the crate that uses that verifier: PKARR relay
  requests go through a client with bundled Mozilla roots and no revocation check (`src/relay_tls.rs`; why, and what it
  costs: [docs/architecture.md](../docs/architecture.md)), pubky 0.20's own ICANN client has the same policy, and its
  homeserver client verifies PKARR keys.
- `test_hooks_relay_get(url, root, timeout_ms)`: one GET through that relay client, trusting only `root` when given one,
  otherwise the bundled roots, and ignoring proxy variables. It is not behind the TLS gate: the client needs nothing
  from the JVM.
- `test_hooks_tls_gate_open()`: whether this library's TLS gate is open, that is whether its `nativeInit` has run in
  this process.
- `Java_app_pubky_rustadapter_testhooks_TestHooksPlatform_nativeInit`: the test library's own JNI `nativeInit`, which
  runs the production one's body against this library's gate and verifier state.
- `Java_app_pubky_testhooks_TestHooksNetwork_nativeInit` and `…_nativeUseRelay`: the same, and the relay, for the app's
  testnet run.
- `test_hooks_drive_migration_progress(count, callback)`: calls `V1MigrationProgressCallback.on_progress` `count` times
  from a worker thread of the crate's runtime, as `AppSession.run_social_v1_migration` does, every field set, then
  drops the callback.
- The test library is a second copy of the crate in the test process, with its own TLS gate, verifier state and
  runtime, beside the app's library, which `BindingLifetimeTest` loads and never initialises. They share every UniFFI
  symbol name, are told apart by file name and SONAME, and each set of bindings is bound to its own library's handle;
  no exported name is reached through the PLT inside either library, so neither can call into the other.

Trusting a test CA. The verifier's Kotlin component (0.1.1) builds its trust manager over the `AndroidCAStore` key
store, explicitly. Given a key store, Android's `RootTrustManagerFactorySpi` builds the trust from that store alone
(`KeyStoreConfigSource`), so no network security config, the app's or a test APK's, can add a CA for it, and the
component's mock roots are refused in its release build (`BuildConfig.TEST`). `AndroidCAStore` holds the system CAs and
the user-installed ones (so the verifier trusts user-installed CAs whatever the app's network security config says).
`PlatformTlsTest` therefore makes the test APK the device owner (`dpm set-device-owner`, run as the shell user through
`UiAutomation`, which needs a device with no accounts and one user, as a fresh emulator is), installs a CA it made for
the run with `DevicePolicyManager.installCaCert`, and removes both afterwards (`android:testOnly` lets `dpm
remove-active-admin` drop the owner). If setup fails part-way it undoes what it did before failing, and the clean-up
fails the run unless the CA is gone and the APK is no longer the device owner (with `dpm`'s output). The `dpm` output is
read with no timeout of its own in class setup and clean-up, which the per-test timeouts do not cover. Certificates and keys are made at run time (`TestCertificates.kt`: ECDSA P-256,
the DER written in the test, no dependency), valid from an hour ago for a day, so none can expire in CI.

- `PlatformTlsTest`: before the test library is initialised, the probe answers `AppException.Network` and never
  connects; after a late `nativeInit` in the same process the same call completes a handshake and gets the server's
  204. A certificate for 127.0.0.1 is accepted for that address. An untrusted issuer (`UnknownIssuer`), another host
  name (`NotValidForName`) and an expired certificate (`Expired`) are refused: once the server's side of the
  connection has ended (a bounded wait), it accepted one connection and completed no handshake. The gate opens once per process, so the tests run in name order.
- `MigrationProgressCallbackTest`: 25 events and 200 short runs arrive in order with every value (non-ASCII strings,
  `ULong`s past `Long.MAX_VALUE`) on a thread that is not the caller's, and the bindings hold no callback afterwards
  (UniFFI 0.25.3's private handle map, read by reflection). A callback that throws runs in a process of its own
  (`CallbackCrashService`, `:callback_crash`): the bindings catch the exception and report it to Rust as an unexpected
  callback error, UniFFI 0.25.3 panics on it (`on_progress` returns nothing an error could travel in), and the crate's
  `panic = "abort"` makes that an abort of the whole process; the test records how that process ended. The callback
  tells the test, through a binder, just before it throws, and only an exit record made after the test started
  counts, so an abort before the callback ran, or an older process with the same ID, cannot pass it.
- `RelayCertificateShapeTest`: the verifier's revocation step (which it runs only for chains to a system root, so a
  test CA cannot reach it through the verifier) run as the component runs it, over a chain to a test CA whose server
  certificate has Let's Encrypt's shape since 2025: a CRL distribution point and no OCSP responder.
- `RelayClientTlsTest`: the relay client accepts a certificate of that shape whose CRL sits behind blocked cleartext,
  with no CRL fetch and without `nativeInit`; with the bundled roots it refuses the same chain (`UnknownIssuer`). That
  the app's clients and the probes are given this client is tested on the host only (`network.rs`, `route_report.rs`).

In the R8 run the callbacks the tests pass are plain classes left to R8, as M3's will be; only `consumer-rules.pro`
keeps the bindings (the test bindings' package is under `app.pubky.rustadapter.ffi`). `proguard-test.pro` keeps what the
test manifest names and the test library's JNI method.

### Binding contract: the crate's data rules in Kotlin

A returning user's Android build must write the bytes and IDs the iPhone app writes. The tests in
`rust-adapter/src/androidTest/kotlin/app/pubky/rustadapter/contract/` call the generated bindings against the app's
library (loaded, never initialised, as in `BindingLifetimeTest`, so nothing reaches a network) and compare with values
written into the tests, never with what the call under test returns. CI runs them in the debug test APK and with R8 over
the whole test APK.

- `PostBytesContractTest`: `v1_create_post`, `v1_edit_post`, `v1_create_article` and `v1_edit_article` give exactly the
  JSON written in the test, with non-ASCII text, emoji (a skin tone, a ZWJ sequence), line breaks, tabs, quotes,
  backslashes, U+2028, a control character, attachments, a parent, an embed, a lock and unknown members kept on edit;
  one case compares the UTF-8 bytes. IDs and paths hold the time, decoded in the test (Crockford base32). A first
  version's IDs must fall between two clock readings around the call. An edit's ID must be above the head and, by the
  crate's successor rule, either between the clock readings or, when the clock is not past the head, within one minute
  above it. A string with a lone surrogate never reaches Rust: the bindings' encoder throws `CharacterCodingException`.
- `MediaIdsContractTest`: `v1_create_file` and `v1_hash_bytes` for the crate's `[1, 2]` vector and for a zero byte,
  zero and high bytes, all 256 byte values, two chunks and 1 MiB, against IDs and hashes computed beforehand with a
  BLAKE3 implementation written apart from the crate; how the declared type picks the extension (case, parameters, an
  unknown or empty type giving `bin`); empty data refused; `v1_media_filename` and `media_type_for_filename` on the
  crate's own cases. `v1_create_file_from_path`, which no app code calls yet, gives the same for files with those bytes;
  an empty file, one over 100 MiB and a bad author are `AppException.Validation` with `v1_create_file`'s messages, a
  missing file and a directory `NotFound`, and a cancelled token ends it as `Cancelled`.
- `ValidationLimitsContractTest`: `v1_validation_limits_json`, read with Android's `org.json`, holds exactly the 34
  limits of pubky-social-specs 1.0.0 with their values, each a JSON integer (or an array of strings); note content, attachment count, alt and name, article title
  and body, tag label, profile name and bio are accepted at their limit and refused one past it, measured in code
  points (every input at and past a limit is characters outside the BMP, so a count of UTF-16 units would differ). Not at the limit: the 100 MiB media cap, the post and object
  byte caps, and the collection, feed, link and bookmark limits.
- `SocialObjectsContractTest`: `RustSocialObjects`, the app's way to these builders: a parent and an embed arrive in their own
  places, an edit changes the text alone, a tag's file depends on its target and label only, labels as they are stored, which
  files are versions of a post, and the order in which a post, a follow and a tag are deleted, a tag's 0.x files by the crate's own vectors.
- `TypedErrorsContractTest`: `SpecsError` and `AppError` arrive as their generated variants with their messages
  intact. `AppError::Validation` (a bad key, refused before the TLS gate) and `AppError::Network` (the closed gate) come
  from Rust; the variants that need a homeserver or a session are checked on the Kotlin side only, by feeding the
  bindings' reader the bytes Rust writes for each (`Server`'s `u16` status at 65 535 included).

The expected values were also checked against a host build of the crate through UniFFI's Python bindings before the
first emulator run; that check is not part of the build.

## Emulator check

There is no physical Android phone; every Android result is an emulator result, recorded as one. This Linux server
cannot run an emulator (no KVM). Emulators run on the maintainer's MacBook (ARM64 system image) and on GitHub's Linux
runners. Results go in [`../docs/acceptance-android.md`](../docs/acceptance-android.md).

CI's `android-emulator` job (`../scripts/ci-android-emulator.sh`) runs on GitHub's Linux runner with KVM:

- the image: API 37.2, Google APIs, x86_64 with **16 KiB pages** (`google_apis_ps16k`, r8), on emulator 37.3.10, both
  pinned by URL, SHA-1 (Google's) and SHA-256. The job fails unless the booted device reports ABI `x86_64` and page
  size 16384, so loading the native libraries there checks their 16 KiB alignment at run time too;
- every instrumented test against the debug build, then `RustCrateSmokeTest`, `CrateV1MediaNamesTest` and
  `NexusDecodingTest` against the minified build (R8), then
  `rust-adapter`'s own test APK twice (`ci-android-emulator.sh instrument-self`, as it instruments itself): debug, and
  release with R8 over the whole test APK (`androidTest.enableMinification`; consumer-rules.pro and
  `proguard-test.pro`), then a cold start of the minified app that must show the real account's sign-in screen and still be running with no crash record of its own in logcat
  (`ci-android-emulator.sh launch`; `crashed`: a crash of another process on the emulator is not blamed on it), with a
  screenshot. It finds the screen from outside, by its test tag, which the app hands to the system as a resource ID (`uiautomator dump`), so no keep
  rule is needed for it. With nothing saved the app makes no request to get there. It presses nothing: what is behind that screen runs in [the features under R8](#the-features-under-r8). `am instrument` exits 0 whatever happens, so the script reads the runner's own `OK (n tests)` summary;
- it installs the APKs `android-build` uploaded (the app's in `android-apks`, the adapter's test APKs in
  `android-adapter-test-apks`), and keeps the emulator's log, logcat, the instrumentation output and
  the screenshot as the `android-emulator-output` artifact for 14 days.

Then the job runs [the account against a testnet](#the-account-against-a-testnet), whose host side it builds from
`rust-linux-tests`' Cargo cache, and last [the features under R8](#the-features-under-r8).

The script's `install` and `start` refuse to run without a usable `/dev/kvm` on Linux x86_64, so it never starts an
emulator on this server (its other commands only drive `adb`). No ARM64
emulator runs in CI: there, arm64-v8a is built and checked statically only. The same steps run on an arm64-v8a emulator
on the maintainer's MacBook ([An ARM64 emulator on the Mac](#an-arm64-emulator-on-the-mac)), by hand, with each run
recorded in the acceptance file.

### The features under R8

The journey tests are the debug build's: they need its synthetic feed and scripted accounts, and call the app by names R8 changes. So
the `shrunk` build type compiles `src/debug/`, `src/synthetic/`, `src/androidTest/` and `src/androidTestDebug/` into the app and instruments
itself, as `rust-adapter`'s test APK does. Release's R8, with release's rules, runs over all of it once: it sees each test as one more caller, and
renames, inlines and removes the app's code around them. `ci-android-emulator.sh features` runs the tests its `FEATURE_TESTS` names, about a
fifth of the debug run's, and fails unless exactly those, by the test sources, ran and passed: R8 could take a test out of the APK, and the
runner would not miss it. Then it runs every step of [the account against a testnet](#the-account-against-a-testnet), so it needs what that
needs: the script's own emulator (`start`), `testnet-build` before it and PostgreSQL's programs. `journeys` in place of `features` runs the
first half alone, on any emulator, with `PUBKY_EMULATOR_SDK` naming an SDK that has `platform-tools`.

| Under R8 | Run by |
|----------|--------|
| Wallet sign-in up to the hand-off and its return, restore after a restart, refresh, sign-out, revoked grants | the testnet steps, `WalletHandoffTest`, `AuthCallbackDeliveryTest`, `AccountJourneyTest`, `RealAccountTest` |
| The encrypted records with real Keystore keys | `EncryptedStoresKeystoreTest`, the testnet steps |
| Migration with the crate's progress callbacks | `migratesOldData` on the testnet; the screen's stages in `MigrationScreenTest` |
| Drafts, preferences, recent searches, read marks, migration record, profile marks | the testnet steps, and journeys of the composer, settings, search and notifications |
| Sign-up with libphonenumber's rules, onboarding | two journeys of `SignupJourneyTest`, one of `OnboardingJourneyTest` |
| Composer, uploads, pictures without metadata, avatars, covers, cleaned videos, playback | `ComposerJourneyTest`, `AttachmentsJourneyTest`, `PicturePreparerTest`, `DeviceAvatarToolsTest`, `CoverPickerTest`, `VideoCleanerOnDeviceTest`, four of `PlaybackJourneyTest` |
| Saved feeds, notifications, feedback and reports, account deletion | a journey or more of each |

`app/proguard-shrunk.pro` holds what release does not have: the test classes' names, constructors and JUnit-annotated members, the harness
(`androidx.test`, JUnit, Hamcrest), the native methods of the crate's test library and the constructor of `CountingApplication`, a test's
application that Android makes by reflection. Not one rule names a class of the app or of a library it ships. If a
test fails for want of such a rule, release needs the rule too, and it goes in `proguard-rules.pro`. The harness's own consumer rules add only
the names of two coroutines classes, `AndroidDispatcherFactory` and `AndroidExceptionPreHandler`, and of the test dispatcher.

What it does not prove:

- that release's own APK works: R8 decides anew for each app. Code only a test calls is kept here, so a class that release drops and then
  looks up by name is missed if a test refers to it, and code with more callers is inlined and merged less, or otherwise;
- a fault in how release finds `Dispatchers.Main`: the names above are kept here, and the test dispatcher stands before it. The cold start of the
  minified app covers it;
- what is a stand-in here: Homegate, the support desk, Nexus, the wallets and, outside the testnet steps, the homeserver;
- what `FEATURE_TESTS` leaves out, among it Hot, bookmarks, tagging and following on their screens, link previews and most layouts;
- arm64-v8a.

### An update and a recovery build

`ci-android-emulator.sh upgrade` installs versions of the `shrunk` build over each other, without clearing data, and runs steps of
[the account against a testnet](#the-account-against-a-testnet) in between. CI runs it after the features. By hand, on the script's own emulator, with
`testnet-build` and PostgreSQL's programs as there:

```sh
scripts/ci-android-emulator.sh upgrade-build android/build/upgrade   # three builds; the same rules as any Gradle build
scripts/ci-android-emulator.sh upgrade android/build/upgrade
```

| Version | Built from | Number | R8's names |
|---------|------------|--------|------------|
| A | this source | 1 | R8's own |
| B, the update | this source | 2 (`-Ppubky.shrunkVersionCode=2`) | from a list of our own (`-Ppubky.shrunkNames=other`) |
| C, the recovery build | A's source | 3 | A's |

Android takes no lower version over a higher one, which the run checks with A over B. So the way back from a bad release is its predecessor's code
under a higher number, and that code then meets data the bad release wrote: C. Only the `shrunk` build reads the two properties.

Data stored under a name R8 picked is lost when the next build picks another. Before it installs anything the run therefore compares the mappings
(`android_rust.py check-upgrade`): every class and field of the app that A renamed must have another name in B, and C must have exactly A's names.

The steps run twice through B and C. First while a sign-in waits for the wallet: the next version waits for the same attempt, without a wallet, and
the approval that comes then signs in. Then with something in every store (`fillsEveryStore`). Each later version
(`findsWhatTheVersionBeforeLeft`) reads every store before the app starts, restores the account without a wallet and with one new bearer,
sends the change the version before could not send, publishes the reply it left as a draft, and fills the stores as its own version. So C finds what
A and B wrote.

| Store | What the next version must find |
|-------|--------------------------------|
| Session (encrypted), its Keystore key | The same session; it restores, and writes go through |
| Pending sign-in (encrypted) | The same attempt, which the approval then ends |
| Migration record, profile mark | Both as they were, so neither is asked about again |
| Viewer preferences | The settings and mutes, the switches every earlier version turned off, and the one change that was not sent |
| Recent searches | Each version's, the newest first |
| Read mark | The last version's |
| Composer draft | A reply with its text and the whole post it answers |
| Pending invite (encrypted) | The code. The engine removes it once somebody is signed in, so the step puts it there through its store |
| Nexus cache | Home's first page with each version's post |

Left out: the cached pictures and the picked files of an open composer, which are fetched again or deleted at the next start, and what Android
itself saves of an activity, which no step here has: they draw nothing.

What it cannot show yet:

- **A changed format.** A, B and C are one source, as there is no released version to start from. The run shows that new names from R8, a new version
  number and the installation itself lose nothing, not that code which stores something otherwise reads what older code left.
- The signed release build: these are `shrunk` builds, signed with the debug key ([what that leaves open](#the-features-under-r8)).
- An update through Play, arm64-v8a, and a Keystore in hardware.

**At the first release**, record its commit and version number here and keep its APK and `mapping.txt`. From then on build A and C from that commit
(`-Ppubky.shrunkVersionCode`, C's above B's) and B from the source under test. C is what a recovery build would be: the released code under a higher
number. The steps come with each build, so change one only so that it still finds what the released one leaves. An APK of the release itself
cannot be A: it holds no test code, and its signature is another.

Until a store's format changes, unit tests hold what older code does with a newer version's data:

| Store | A field it does not know | A form it does not know | Test |
|-------|--------------------------|-------------------------|------|
| Session | ignored | another schema: the session is kept, but the user has to sign out and in again | `RecordCodingTest` |
| Pending sign-in, pending invite | ignored | another schema: as if there were none | `RecordCodingTest`, `PendingInviteStoreTest` |
| Migration record | ignored | a later revision is trusted | `MigrationRecordStoreTest` |
| Profile mark | only whether the file is there counts | – | `ProfileMarkStoreTest` |
| Viewer preferences | ignored | a switch it does not know is skipped, and so is lost a change of it that was not sent. Mutes, the other switches and their changes that were not sent are kept. The copy then replaces no settings file on the homeserver: that one counts, with only those changes on top. Where there is no file, what is known is sent | `ViewerPreferencesStoreTest`, `PreferenceChangesTest` |
| Recent searches | ignored | none | `RecentSearchStoreTest` |
| Read mark | ignored | none; the homeserver's counts | `LastReadStoreTest` |
| Composer draft | ignored, also in the post it is for | a kind of target it does not know: as if there were none. The file stays until the next draft is written or removed | `ComposerDraftStoreTest` |
| Nexus cache | ignored | another format is wiped and fetched again | `NexusCacheTest` |

## Performance measurements

`:macrobenchmark` (`ReadingBenchmark`) installs the `benchmark` build and measures it from outside, as Macrobenchmark
does: the release build, minified and not debuggable, over the [synthetic feed](#synthetic-feed-debug). Its posts and
pictures are made up inside the app, answers take no time and no new post arrives, so no measurement waits for a network
or sends a request. Home's pages, posts and replies always arrive. The feed keeps its few pictures that are missing (404) or
damaged, because they are part of its posts: a run that reaches one asks for it again and fails the same way each time.
Each measurement first does once, unmeasured, what it measures, so every iteration finds the same pages and all other pictures
on disk. That first time also fails the run if the flings did not move the list.

| Measurement | What it does | Reports |
|-------------|--------------|---------|
| `coldLaunchToFirstContent` | 10 launches in a new process | `timeToInitialDisplayMs` (first frame), `timeToFullDisplayMs` (first frame with posts, which Home reports) |
| `scrollHome` | 5 times, in a new process: five flings down Home | `frameDurationCpuMs`, `frameOverrunMs`, and the memory in use afterwards (`memory…LastKb`) |
| `openAndScrollTheLongestText`, `…LongestList`, `…MostPictures` | 5 times each, in a new process: a tap on the article's card in Home, then five flings down it. 50,000 characters, 10,000 list items, 40 pictures shown 2,000 times | the same |

Home has the tab strip of the [saved feeds](#saved-feeds) since #210, as users see it, so its scroll figures from before are not
directly comparable with later ones.

There are no budgets yet. They are set after the first real run, from its numbers. **An emulator's numbers are not a
phone's**: it runs on the Mac's processor, graphics and disk. They can show that one commit is slower than another on the
same Mac and image, not how the app feels on a mid-range phone; budgets for that need a phone, and there is none.

On the Mac, with the [ARM64 emulator](#an-arm64-emulator-on-the-mac), nothing else heavy running and the charger in.
Boot it with `-gpu host` in place of `-gpu swiftshader_indirect`, or the frame times are those of software rendering.
Leave the animation scales at 1: only the UI tests need them off. Then, from `android/`, with the environment set and
`../scripts/build-android-rust.sh` run:

```sh
for s in window_animation_scale transition_animation_scale animator_duration_scale; do
  ~/Android/Sdk/platform-tools/adb shell settings put global "$s" 1
done
./gradlew :macrobenchmark:connectedBenchmarkAndroidTest
# one measurement:
./gradlew :macrobenchmark:connectedBenchmarkAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class=app.pubky.macrobenchmark.ReadingBenchmark#scrollHome
```

The results are the `…-benchmarkData.json` file (every value, with the median and percentiles) and the Perfetto
traces under `macrobenchmark/build/outputs/connected_android_test_additional_output/`. Macrobenchmark refuses emulators;
the module lifts that one refusal (`suppressErrors=EMULATOR`), so its names in the file carry an `EMULATOR_` prefix.

It is not part of CI: none of CI's commands compiles it or the `benchmark` build, and Android lint has no task for a
module of this kind. After a change to the synthetic feed, a test tag it uses or the build types, check that it builds:
`./gradlew :app:assembleBenchmark :macrobenchmark:assembleBenchmark`, and that the measuring command finds the app and its
libraries, which that build does not check: `./gradlew :macrobenchmark:connectedBenchmarkAndroidTest --dry-run` (no emulator needed).

Record each run here with its date, commit, Mac and emulator image. Medians, with P95 for frames:

| Measurement | Time to first frame | Time to first posts | Frame CPU time P50 / P95 | Frame overrun P50 / P95 | Memory afterwards (RSS anon) | Run |
|-------------|---------------------|---------------------|--------------------------|-------------------------|------------------------------|-----|
| Cold launch | 191 ms | 270 ms | n/a | n/a | n/a | 1 |
| Cold launch | 181 ms | 264 ms | n/a | n/a | n/a | 2 |
| Scroll Home | n/a | n/a | 2.7 / 4.6 ms | -11.9 / -8.3 ms | 110 MB | 1 |
| Scroll Home | n/a | n/a | 2.7 / 4.4 ms | -12.0 / -8.4 ms | 113 MB | 2 |
| Open and scroll the longest text | n/a | n/a | 3.0 / 4.6 ms | -11.5 / -7.8 ms | 91 MB | 1 |
| Open and scroll the longest text | n/a | n/a | 3.0 / 4.6 ms | -11.6 / -7.8 ms | 93 MB | 2 |
| Open and scroll the longest list | n/a | n/a | 2.8 / 4.5 ms | -11.9 / -8.2 ms | 112 MB | 1 |
| Open and scroll the longest list | n/a | n/a | 2.9 / 4.6 ms | -11.8 / -8.0 ms | 116 MB | 2 |
| Open and scroll the most pictures | n/a | n/a | 2.9 / 4.3 ms | -11.9 / -8.1 ms | 104 MB | 1 |
| Open and scroll the most pictures | n/a | n/a | 2.9 / 4.4 ms | -11.9 / -7.5 ms | 102 MB | 2 |

A negative overrun is time to spare before the frame's deadline; 1 MB is 1,024 KB.

Runs 1 and 2: 23 December 2026, the app at commit `a0f84c54`, with one line added to `:macrobenchmark`'s build file, without which
the command above did not start. MacBook Pro (Mac15,6, Apple M3 Pro, 36 GB), macOS 27.3.1, charger in; emulator 37.3.10, image API 37.2
`google_apis_ps16k` arm64-v8a r8, `-gpu host`, 60 Hz, 4 cores, 4 GB. Each run was the whole set after a cold boot of the
emulator, with both apps uninstalled before it, and took 14.5 minutes. The Mac was not idle: a browser tab used about 1.4 of its 12
cores before and after each run.

The spread:

- Between the runs the medians moved by 10 ms (5 %) and 6 ms (2 %) for the launch, P50 and P95 by at most 0.2 ms of CPU time and 0.6 ms
  of overrun, and memory by at most 4 MB.
- Single launches took 167 to 243 ms to the first frame and 237 to 306 ms to the first posts. Memory after one
  iteration was 106 to 115 MB for Home, 89 to 94 MB for the longest text, 112 to 125 MB for the longest list and 100 to 108 MB for the
  most pictures.
- Late frames (overrun above 0), of all frames in five iterations, run 1 and run 2: Home 3 of 2,070 and 0 of 2,103, longest text 6 of
  3,235 and 3 of 3,207, longest list 7 of 3,715 and 5 of 3,659, most pictures 13 of 3,770 and 60 of 3,609.
- Most of those 60 are from one iteration, whose own P95 was 18.3 ms of CPU time (4.0 to 4.4 ms in the other nine). Its slow
  frames are within 1.2 s, in which the emulator was busy with something else: just before, Android's `system_server` logged some 48,000
  lines in 1.5 s (`SettingsToPropertiesMapper`, a socket it could not reach), and the image's log forwarder was still working through
  them. Look at the single iterations in the JSON file before you call a commit slower.

## Pins

Looked up on 21 December 2026 from each project's own source. Where the newest release was not taken, the reason is
given.

| What | Pin | Source |
|------|-----|--------|
| Gradle wrapper | 9.8.1, distribution SHA-256 `dce76f55…dc01f` in `gradle-wrapper.properties`; wrapper JAR SHA-256 `3b8a2577…8e98` | `services.gradle.org/versions/all`. 9.9.4 is newer, but Kotlin 2.5.0 lists Gradle 9.8.1 as its highest fully supported version. |
| JDK | 21 (Eclipse Temurin 21.0.13.1+2) | `api.adoptium.net`. AGP needs 17 or later; 21 is the LTS Android tooling has run on longest. AGP 9.5's notes list a JDK 25 issue (#553121473). |
| Android Gradle Plugin | 9.4.1 | Google Maven (`com.android.tools.build:gradle`), `developer.android.com/build/releases`. 9.5.3 is the newest; Kotlin 2.5.0 lists AGP 9.4.1 as its highest fully supported version. AGP 9.4.1 prints a Gradle deprecation (`Configuration.setVisible`, Google issue 565740572) fixed in 9.5. |
| Kotlin, Compose compiler plugin | 2.5.0 | Maven Central, `kotlinlang.org/docs/releases.html`, `kotlinlang.org/docs/gradle-configure-project.html` (compatibility table). |
| Compose BOM | 2026.12.00 (Compose UI 1.13.1, Material 3 1.5.0) | Google Maven (`androidx.compose:compose-bom`). |
| activity-compose | 1.13.1 | Google Maven. |
| Navigation for Compose | 2.10.2 | Google Maven (`androidx.navigation:navigation-compose`), the newest stable. Navigation 3 (1.2.2) leaves saving each destination's back stack to the app. |
| JUnit, AndroidX Test | JUnit 4.13.2, `androidx.test.ext:junit` 1.3.0, `androidx.test:runner` 1.7.0 | Maven Central, Google Maven. |
| compileSdk, targetSdk | 37.2 (`android-37.2`), 37 | Google's SDK repository manifest (`dl.google.com/android/repository/repository2-3.xml`). API 37 is AGP 9.4's maximum; Compose 1.13.1 requires compileSdk 37.1 or later. |
| Build tools | 37.0.0 | Same manifest (38.0.0 is a release candidate). |
| Command-line tools | 22.0 | Same manifest. 23.0 and 24.0 are newer, but their `sdkmanager` hands over to the new Android CLI, which on first run downloads an unversioned binary from `dl.google.com/android/cli/latest/` that no checksum here can cover, and collects usage data unless every call passes `--no-metrics`. |
| NDK | 30.0.16248370 (r30, the current LTS) | `developer.android.com/ndk/downloads`. Installed by `scripts/bootstrap-android.sh`; `scripts/build-android-rust.sh` refuses any other revision. |
| CMake (recorded; not installed) | 4.4.5 | Google's SDK repository manifest. The crate's Android build does not need it: `aws-lc-sys` and `ring` compile their C with the NDK's clang through the `cc` crate. |
| JNA | 5.19.1 (the AAR) | Maven Central (`net.java.dev.jna:jna`), the newest release. |
| kotlinx-coroutines | 1.11.0; `kotlinx-coroutines-test` 1.11.0 (tests only) | Maven Central. 1.12.0-rc01 is newer, a release candidate. The test artifact gives Home's state-holder tests a test dispatcher and virtual time, at the runtime's version. |
| AndroidX Lifecycle (`lifecycle-viewmodel-compose`, `lifecycle-runtime-compose`) | 2.11.0 | Google Maven (`androidx.lifecycle`). Home's state holder is a `ViewModel` with a `SavedStateHandle`, and the screen collects its state with `collectAsStateWithLifecycle`. 2.11.1 is newer; 2.11.0 is the version activity-compose 1.13.1 and Navigation 2.10.2 already resolve, so declaring it adds no artifact and moves none. |
| rustls-platform-verifier (Kotlin) | 0.1.1 | The `rustls-platform-verifier-android` crate in `../rust/pubky-app-specs-ffi/Cargo.lock`; must match it. |
| OkHttp | 5.5.1 (with Okio 3.18.1 and AndroidX Startup 1.2.0, its dependencies) | Maven Central (`com.squareup.okhttp3:okhttp`), the newest release. The Nexus client's HTTP. |
| kotlinx.serialization | JSON runtime 1.13.0; compiler plugin 2.5.0 (Kotlin's) | Maven Central (`org.jetbrains.kotlinx:kotlinx-serialization-json`), the newest release. The Nexus client's JSON. |
| Coil (`coil-core`, `coil-network-okhttp`) | 3.7.0 | Maven Central (`io.coil-kt.coil3`), the newest release. Decodes, scales and caches pictures. Its Compose and `ImageView` modules are not used. It moves Okio to 3.18.2 and adds AndroidX ExifInterface 1.4.2. |
| Media3 (`media3-exoplayer`, `media3-datasource-okhttp`) | 1.11.2 | Google Maven (`androidx.media3`), the newest stable (1.12.0-rc02 is a release candidate), looked up on 23 December 2026. Plays videos and audio, over the OkHttp above; its UI and session modules are not used. It adds Guava 33.3.1, and 1.0 MB to the benchmark APK (0.5 MB compressed). |
| Macrobenchmark (`benchmark-macro-junit4`), UI Automator (`:macrobenchmark` only, never in the app) | 1.5.0; 2.4.1 | Google Maven (`androidx.benchmark`, `androidx.test.uiautomator`), the newest stable of each, looked up on 22 December 2026. |
| libphonenumber | 9.0.46 | Maven Central (`com.googlecode.libphonenumber:libphonenumber`), the newest release, looked up on 23 December 2026. Google's own phone number rules, for [signing up](#signing-up); no dependencies. Its data for short numbers and for finding numbers in text is left out of the APK. It adds about 115 KB to the minified APK: 87 KB of number formats and 27 KB of code once a screen calls it. |
| MockWebServer (tests only) | 5.5.1 (`mockwebserver3`) | Maven Central; OkHttp's own test server, at OkHttp's version. |

## Dependency verification

Gradle checks every downloaded artifact (JARs, AARs, POMs and Gradle module files, plugins included) against the
SHA-256 in `gradle/verification-metadata.xml`, and fails the build on a missing or wrong one. Dependency locking was
not added as well: every direct version is fixed in the catalog, no dependency uses a version range, and the
checksums already fail the build if any resolved version or artifact changes. Sources and javadoc JARs an IDE fetches
are trusted without a checksum. The `aapt2` JAR is chosen by host OS, so the macOS and Windows ones were added by hand
from Google Maven.

After changing any dependency or plugin version, regenerate the file and review its diff (then the [licence notices](#licence-notices), if the app ships it):

```sh
export GRADLE_USER_HOME="$HOME/.cache/gradle-verification-empty"   # empty, so every artifact is downloaded and seen
./gradlew --write-verification-metadata sha256 --no-configuration-cache --rerun-tasks \
  help assembleDebug assembleMinified assembleRelease assembleBenchmark lint lintMinified testDebugUnitTest assembleDebugAndroidTest
./gradlew --write-verification-metadata sha256 --no-configuration-cache --rerun-tasks \
  -Ppubky.testBuildType=minified assembleMinifiedAndroidTest
```

Then add the macOS and Windows `aapt2` entries again if the AGP version changed (Google Maven,
`com/android/tools/build/aapt2/<version>/aapt2-<version>-{osx,windows}.jar`).

## Licence notices

What others made and the APK ships, with its licences: Settings > Terms of Service & Privacy > Acknowledgements. `licences/generate.py` writes them
into `app/src/main/assets/licenses/generated/` (checked in): `notices.json`, which says who has which licence, and the texts. It runs on Linux
and never needs a Mac. The iPhone's come from `scripts/generate-licence-notices.sh`, which this leaves alone.

**When:** after any change of a dependency or its version, of `rust/pubky-app-specs-ffi/Cargo.lock` or of the crate's Rust release.
`LicenceNoticesTest` (a JVM unit test, so CI's `android-build` runs it) fails until it is done.

```sh
# From the repository root, once the Android setup and scripts/build-android-rust.sh have run. Python 3.11 or later.
cargo install --locked cargo-about --version 0.9.2 --features cli
android/licences/generate.py      # runs Gradle's :app:writeShippedModules, then cargo-about
git diff android/app/src/main/assets/licenses
```

What it reads:

- **The Gradle modules** with a file on `:app`'s release runtime classpath, each with the licence its POM names. It opens every artifact and stops at a
  native library it has not been told the name of, and at a licence file it has not been told about unless that is the Apache licence and nothing else.
- **The Rust crates** of both Android targets, with the iPhone's `scripts/licences/about.toml` (its list of accepted licences holds for the
  Gradle modules too) in a copy that names other targets. It stops at a licence file further down in a crate whose text cargo-about did not keep,
  and at a bare licence text (`<year> <copyright holders>`), which cargo-about shows for a crate without a licence file, unless it was told what to
  show instead.
- **`licences/components.toml`**: what nobody can read from those. The licences accepted besides, the choice where a library offers two (JNA:
  Apache 2.0), the code and data inside a library that have notices of their own (libffi in JNA, the Public Suffix List and Unicode's table in OkHttp,
  parts of Kotlin's library, LMDB), the copyright lines that stand only at the top of the C and assembly files of ring, aws-lc-sys and LMDB, the
  notices of crates whose package has none, from their repositories, where the source of the parts under the MPL is (one without stops the run),
  Rust's own library, Inter Tight and Lucide. Each is pinned to the version it was read at, with its source beside it, and
  the texts are in `licences/texts/`. A new version of one stops the run until someone has read it again.

What the test proves: every module Gradle resolves for the release APK has an entry and no entry is left over; every crate named is in the lock
file, and that file and the Rust release are those the notices were made from; every text exists and is used. It does not prove which crates reach
Android (only Cargo knows: any change of the lock file asks for a new run, but one of `Cargo.toml` alone, such as a dev-dependency that becomes a
dependency, does not), nor that a library bundles nothing the generator could not see: it does not read the heads of source files, so a new crate that compiles C has to be
looked at by hand. None of this is legal advice.

The texts are shown as they stand, a paragraph at a time in a lazy list. No build but the debug one shows Settings yet; the files are in every APK.

## Home feed

`app.pubky.home` is the iPhone app's Home. It opens on the default stream (network reach, newest first, as `FeedFilter`
and iOS default) and lists what its [filters](#filters) or a [saved feed](#saved-feeds) say: `HomeTimelineViewModel` is `HomeTimelineModel`, `HomeTimelineScreen.kt` is `HomeTimelineView`'s list and its
states, and `PostCard` is `PostCardView`. The feed is the signed-in [real account's](#real-account); the debug and benchmark builds have a [synthetic](#synthetic-feed-debug) one, the benchmark build that alone.

- Loading, as iOS: a fresh cached first page is shown with no request; a stale one is shown while it refreshes; a miss
  shows the loading state; a first load that fails with nothing cached shows the error with Try again; a refresh that
  fails keeps the posts and shows why above them. Pull to refresh, and the list's Refresh action for TalkBack.
- Paging, as iOS: the next page is asked for when the last post is on screen, by cursor (`start`, below the
  smallest `indexed_at` listed, as an edit raises the one a post reports but leaves the post in its place) or, for the
  popularity sort, by how many posts Nexus has returned so far (`skip`); a page shorter than 10 is the end and the end is final; a
  page's length is what Nexus returned, malformed and repeated entries included (iOS counts what it kept, so one bad entry
  in a full page ends its list); a failed page shows "Couldn't load more." with Try again and is not the end.
- A full page that adds nothing new (`PagingEnd`, the same rule for every paged list): paged by time, every post of it
  may have been edited, so Nexus is asked where the page ends (`last_post_score` of `v1/stream/posts/keys`) and the next one starts
  there; when that is no lower, the same request would bring the same page, and the list ends. Paged by offset (popularity, people,
  tags), the next page is another one: the list asks for it by itself, without the reader scrolling away and back, and
  ends after three such pages in a row. iOS ends in neither case: when the last row comes back into view it
  asks for the same page again by time, and for the next one by offset.
- Races, as iOS's `FeedPagingRaceTests`: a page asked for before the list was replaced is dropped when it lands, and its
  failure shows nothing; rows stay unique when pages overlap (only new ids are appended);
  one ask per list and offset reached, and paging is the screen's, so a row leaving the composition does not cancel it.
- The holder belongs to one viewer and reads through its `NexusReader`, whose ownership of the cache is the epoch it
  activated it at. Every fetch commits under that epoch and its result is returned only if the cache still has that
  owner, so after another account takes the cache nothing the old holder fetches is stored there, `user:` keys included,
  or shown, and a request that fails then is not told as a failure; the old holder's next read fails as cancelled. For process death it keeps
  only the drawer's filter, the chosen saved feed's id and a scroll anchor (the top post's id and offset) with the viewer they belong to, in its
  `SavedStateHandle`; another account's holder never reads them.

- The card: the repost line, the author's name ("Unnamed" when there is none) with the avatar, the short pubky, the relative time (the full date and time for TalkBack), the text (up to 12 lines), the
  reposted post (8 lines) or "Post not found." or the deleted placeholder, the
  [attachments](#pictures-and-attachments), tags and counts. An [article or a collection](#articles-and-collections) shows its own card.
  A tap on the card opens its post, a tap on the reposted post opens that one ([Post detail](#post-detail)), a tap on the
  author opens their [profile](#profile), one on a picture or a file opens that ([Pictures and attachments](#pictures-and-attachments)),
  and links and mentions in the text are controls ([Post text](#post-text)). Nothing else looks like one: tags are
  labels and counts are figures. Where the viewer can write, [tags are chips](#tagging), the counts are pills ([Replies, reposts and quotes](#replies-reposts-and-quotes)) and a
  ["More" menu](#the-more-menu-editing-and-deleting) stands beside them.
- The app's name in the top bar, where iOS has the logo, scrolls the list that is shown, a saved feed's too, to its first row, without a refresh. The scroll is animated over the last
  three rows; from further down the list jumps to those first, so the way up takes no longer and asks for no page. A touch on the list stops it. Hot has the same bar, where the name does nothing, as on iOS.
- Accessibility: Home's title and the empty state's are headings, and Home's title is a button too, "Scroll to top". Each card is one accessibility item whose text is a
  single list in the order the card is drawn: the repost line, the author, the date and time, the text, the reposted
  post, the attachments, each tag ("Tag …, 2") and the counts in words, with no content description beside it
  (`PostCardSemanticsTest`). It is a button: activating it opens the post. "Open profile of …" for the author
  and "Open the original post" are actions of the card, and so is each link in the text, and in the reposted post's ("Open
  link: example.com", or the whole address when two links share a host; "post by @…", with the post's id when two share an
  author; "Open profile of …" for a mention or a profile link, by name once it is known), and not also a link inside the
  text. A mention of the card's own author is not offered twice. "Open 2 pictures" and "Open file …" are actions too. A card
  offers its first 24 links and files, at most 12 of them files, one less for each of its tag and save pills that is an action, so 31 actions at most with its author, the reposted post, the
  pictures of the two, the three pills and the menu: Compose fails on an item with 32 or more. In a list, later links and files can only be tapped. On the post's own
  screen, and in each block of an article there, "More links" is offered after 23 links and puts the next ones in their place, starting over
  after the last; files after the twelfth can only be tapped there too. Errors are polite live regions. Buttons keep their design height (Try again's capsule
  is 40 dp) inside Material's 48 dp touch target. At 1.5 times the font size and above, the card's header and the
  reposted post's wrap instead of cutting names off, and the centred states scroll instead of clipping.

What survives what:

- A switch to another destination and back, and rotation or any other configuration change: the posts (the holder lives
  in the navigation entry) and the scroll position (saved with the entry). Nothing is asked again, with one exception:
  when a page has failed and the last post is on screen, coming back asks for that page again, as iOS does when the end
  of its list comes back into view. A configuration change restores the position by row, so a refresh that lands
  during the change itself can shift it by the posts it added.
- Process death: only the drawer's filter, the chosen [saved feed](#saved-feeds)'s id and the scroll anchor, the top post's id and its offset, with the viewer they belong to
  (in the holder's `SavedStateHandle`), never posts. The new holder reads that filter's cached first page (fresh: no request; stale: shown
  while it refreshes) and the list returns to the anchor when that page holds it, else to the top. Later pages are not
  cached, as on iOS, so a position past the first page comes back as the top. Until the list has returned (a failed
  first load, the loading state, the top before the return), nothing is recorded over the saved anchor.
- A refresh replaces the list with the new first page, as iOS's `replaceList` does; pages loaded before are not kept.
  When that page still holds the post at the top of the screen, the post stays where it is. When it does not (the
  reader was further down), that post is no longer listed and the list cannot keep it in place; the pages after the
  first are asked for again as the reader goes down, each post once and none skipped. A new list or a refresh error
  that arrives while the very top is shown keeps the very top, so what it brought, or why it failed, is seen.

### The picture on Profile

The bottom bar's Profile shows the viewer's `Avatar` (`ProfileTabAvatar`): their picture, else the initial, else the outline, with a 2 dp ring while Profile is selected. A name
or picture saved in Edit profile shows at once. A build without an account keeps the icon.

- It is 24 dp, Material's icon size, where iOS's is 48 pt: Android's six items have labels under their icons, and the widths, the pill and the badge stay as they are.
- A flagged picture is covered, and a tap on it opens the profile like any other on the item. It never shows the picture there, where iOS's covered
  picture, by its code, takes the tap to show itself; the profile's header can.
- The profile comes from the account's cache or Nexus when the shell first shows. When neither has it, it is asked for again at the next destination chosen, where iOS waits for
  the own profile's Retry.
- For TalkBack nothing changes: the item says its label, or the badge's words.

Covered by `ProfileTabJourneyTest` and `EditProfileJourneyTest` (emulator).

### Filters

`FilterDrawer.kt` is the iPhone app's `FilterDrawerView` in its `SideDrawer`, opened by the button at the start of Home's
top bar: Reach (My network, Following, Friends, Me, All), Sort (Recent, Popularity) and Content (All, Posts,
Collections, Articles, Images, Videos, Links, Files), with iOS's icons and a check mark on the chosen one.

- A choice applies at once and leaves the drawer open, as on iOS. System back, a tap beside the drawer, a swipe towards
  its edge and TalkBack's dismiss close it. It is a dialog with its own window, so neither the list nor the bottom bar
  behind it can be reached, which Material's navigation drawer allows.
- A choice (`HomeTimelineViewModel.change`) is made to the drawer's own filter and shows it, also from a saved feed; the option it has already
  changes nothing. The old list gives way as in iOS's `apply(filter:)`: the old posts go at once, the new filter loads as a first load
  does (its cached page, else the loading state; the error with Retry when it fails with nothing cached) and starts from its
  top. Each filter has its own cache entry, under iOS's key. The filter already shown changes nothing.
- A first page or a later one still out for the old filter is dropped, its failure too, even when the reader has come back
  to that filter meanwhile; so is a pull's refresh. Popularity pages by offset and recent by time, as above.
- The empty state's text depends on the reach, as on iOS.
- Going to a post or a profile and back, another destination, and rotation keep the filter, an open drawer and the place
  in the list; after process death all three come back too, the place when the cached first page holds it. A normal launch
  starts from the default: iOS does not save the choice, so neither does this.
- Accessibility: the button says "Filters" and that it opens them; the section titles are headings; an option is a radio
  button that says whether it is selected, at least 48 dp high. The first title takes the focus when the drawer opens and
  the button when it closes; in touch mode a button cannot hold it, and TalkBack's own return to the window it left is
  relied on, which has not been heard on a device. The drawer scrolls, and is wider at 1.5 times the font size and above.

Where it departs from iOS:

- No discovery drawer.
- The drawer is 256 dp wide, where iOS's is 224, and its options are at least 48 dp high, Android's smallest target.
- Android restores the filter after process death; iOS, relaunched, starts from the default.

Covered by `HomeTimelineViewModelTest`, `FeedFilterTest` and `SyntheticNexusTest` (JVM) and by `HomeFiltersJourneyTest`
(emulator).

### Saved feeds

`app.pubky.feeds` has the tabs under Home's top bar (`FeedTabsBar`, iOS's): the drawer's own list first, named after its reach, then the
feeds the viewer saved, on any client, the oldest first. The benchmark build reads none and has the drawer's tab alone.

- A saved feed is a private file of the viewer's, `/priv/social/v1/feeds/<id>.json`, listed and read through the signed-in session alone
  (`SavedFeedsService`, as the feed's login). A file that cannot be read, or is no feed, is left out and hides none of the others.
- `CustomFeed` keeps the file's filters as they are stored, unknown ones too, and derives what its tab lists by iOS's lenient mapping: an
  unknown reach is All, an unknown sort Recent, unknown content All, and `followers` is Following. The layout and the profile tags change nothing here.
  Its tags go to Nexus with whatever its reach sends.
- `SavedFeeds` is `CustomFeedsModel`, one for each login. The list is kept in the account's [Nexus cache](#nexus-cache) for 10 minutes, under iOS's
  key, and nowhere else on the device. An explicit sign-out wipes that cache, and so does another account's sign-in; after a refused grant it waits
  for the same account. An answer that comes after the login has ended is neither shown nor stored.
- While they load, when there are none and when they cannot be listed, there is the drawer's tab alone and nothing is said, as on iOS. A
  listing that fails is not tried again by itself in the same login, also as on iOS.
- Where the viewer can write, "Create Feed" is after the tabs and a pencil beside the chosen feed's. Both open the form (`FeedForm`, iOS's
  `CustomFeedFormModel`; `FeedFormWindow`, its `CustomFeedSheet` as a window over the whole screen) with iOS's fields, choices, texts and limits:
  no choice of an icon; "Tagged as" and what this app does not know are shown, not offered, and written back; the layout is stored and
  changes nothing on a phone. Back and Close drop what was typed without a question, and Delete asks none either. The form outlives a
  rotation, not the process.
- `SavedFeedsService.save` checks iOS's rules (`FeedRules`) and has the crate build the file: its config alone decides the id, so another name keeps
  the file. Another config is a new file, and then the old one is deleted; that a failure of this is not told is iOS's choice. A write whose answer
  was lost says it failed, and the next try writes the same file again.
- Nothing is optimistic: a tab changes once the homeserver has taken the write, in one step with the choice of it. A listing that began before a
  write is dropped and asked for again, so it neither takes a new feed away nor brings a deleted one back. A write
  that is taken while the cached list is still being looked up shows once that is done, on top of it. The same config is one tab.
- The chosen tab goes by the feed's id, since two feeds can list the same and one what the drawer does. A feed that lists what is shown already
  moves the choice and leaves the list alone. Choosing one never changes the drawer's filter, which its tab goes back to.
- After process death the chosen feed comes back with its place in the list once the saved feeds are known, which the cache tells at once. The
  saved state has its id, never its name or tags. When it is gone or cannot be listed, the drawer's list shows.
- Accessibility: a tab has the role, says its name and whether it is selected, and is at least 48 dp high and wide. The strip scrolls sideways,
  so no name is cut at any text size, and brings the chosen tab into view.

Where it departs from iOS: when the chosen feed turns out to be deleted elsewhere, Home goes back to the drawer's list, where iOS selects the
drawer's tab over the posts of the deleted feed; the choice survives process death; a listing goes on when Home is left, where iOS starts it
again; a feed's icon shows when Android has it, which is fewer than iOS has, and without it both show a tag; after a write that overtook a
listing Android lists again, where iOS keeps what it has, which can be the new feed alone when nothing was listed before; for the same reason a
feed written while the others are not known is not put in the cache.

Covered by `CustomFeedTest`, `SavedFeedsTest`, `SavedFeedWritesTest`, `FeedFormTest`, `SavedFeedSelectionTest`, `FeedFilterTest` and `AccountFeedTest` (JVM) and by
`SavedFeedsJourneyTest`, `SavedFeedWritesJourneyTest` and `SocialObjectsContractTest` (emulator).

### Post text

`app.pubky.posttext` turns a short post's content into `RichText` (runs with their looks, destination and mentioned
pubky), as iOS's `PostContentParser`, `InAppLinkResolver` and `PostRenderCache` do. It is plain Kotlin with no library
and no Android class, so JVM tests run it; the regular expressions avoid what the JVM's engine and Android's ICU read
differently.

- Read: bold, italic, strikethrough, inline code, backslash escapes, character references and `<address>` autolinks, by
  CommonMark's rules; `#tag`; `pk:` and `pubky` mentions; `http://`, `https://` and `www.` addresses, shown as their
  host; `pubky://` and pubky.app addresses, shown as the profile, post or tag they lead to. `[text](url)` reads
  `text (url)`, so an address is never hidden. Headings, lists, line breaks and HTML tags stay as typed.
- Links: `PostLink` has a case for a profile, a tag, a post and a web address, and `WebUrl` can only be made from an
  `http` or `https` address with a host. Any other scheme is text, and there is no way to pass one to the browser. The
  host shown is the one the browser goes to: an address whose host a browser would rewrite (`127.1`, `0x7f000001`), an
  IPv6 literal, a port over 65535 and a host over 253 characters are text.
- A link cut off by the card's line limit takes no taps; it is still among the card's actions for TalkBack.
- Content over 2,000 code points, the crate's limit for these kinds, is shown as it is, so the parser's work is bounded.
- What can be tapped is decided in one place, `PostLinkHandler.actionFor`: a web link opens in the browser, in a task of
  its own (`FLAG_ACTIVITY_NEW_TASK`), and a post on its own screen, and a mention or a link to a profile
  opens that profile; a hashtag opens [Search](#search) with it. A link nothing can open looks like the text around it, takes no taps of
  its own (a tap there opens the card's post, as anywhere on the card) and is not offered to TalkBack.
- A link takes the taps on its own words only. By default Compose widens it to 48 dp, over the words of the lines above and
  below; `PostText` turns that off, as Compose's own flag for it, off in foundation 1.13.1, would.
- `PostTextCache` keeps each parse, by content, within iOS's budget (400,000 characters, least recently used out first).
- `MentionNames` (in `app.pubky.home`) is iOS's: the mentions on screen are looked up together through the repository's
  cache-first `fetchUserDetails`, as the feed's viewer, and asked for again after 10 minutes, or the next time they are
  shown after a failure. Until a name is known, or when there is none, the mention shows the short pubky.
- An article's body is read by `ArticleMarkdown`, with these rules inside each block, but `[text](url)` is a link there; see
  [Articles and collections](#articles-and-collections).
- Tested on the JVM (`app.pubky.posttext`, `MentionNamesTest`, `PostLinkHandlerTest`) and on the emulator
  (`PostTextOnDeviceTest` for Android's own regex engine, `PostTextJourneyTest`, `PostCardSemanticsTest`).

Where it departs from iOS:

- A domain typed alone (`example.com`) is text, as on the web; iOS's `NSDataDetector` links it. Where an address ends
  (punctuation, brackets, quotes) follows GitHub's autolink rule plus CJK punctuation; iOS's detector has rules of its
  own, compared only on the cases its tests cover.
- `[text](url "title")` and `[text](<url>)` keep their address in sight. The web does too. iOS's rewriting misses these forms,
  so by its code the markdown parser then shows the label alone as the link (not run on iOS here).
- An internationalised host is shown, and opened, in its ASCII form (`xn--…`). What iOS shows was not checked.
- Common named character references (`&amp;`, `&mdash;`…) are read, not all of HTML's; numeric ones are.
- Line breaks and spaces inside inline code are kept as typed. What iOS does with them was not checked.
- A web link asks ["Leave Pubky?"](#leave-pubky) first, as on iOS.
- Text cannot be selected.

### Leave Pubky?

A web link somebody else wrote opens only after a question, as iOS's `ExternalLinkGate`: "Leave Pubky?", the whole address, "Open
<host>" and "Cancel". The address is the destination itself, because the words of a link, an article's or a profile's, need not
say where it goes. `ExternalLinkGate` (`app.pubky.navigation`) wraps the shell, and `LocalExternalLinks` opens the web links other people
wrote: those of post text, articles, bios and a profile's Links section, and a post's files. The app's own pages do not go through it: [Settings](#settings) opens
the ones it links to with `openInBrowser`, without a question.

- It follows the viewer's `privacy.showConfirm`, on unless they turned it off ([Viewer preferences](#viewer-preferences)), and reads it
  at each tap. [Settings](#settings) changes it.
- iOS opens pages of pubky.app without asking in one place, a profile's Links section, and so does this. The web app skips the question for
  them everywhere. `mailto:` and `tel:`, which only that section opens, do not ask.
- The question survives a rotation and closes with the shell, at a login's end say. Its address is never in Android's saved state, since a
  link can carry an invite or an access token, so it is closed after process death. The sign-in screen's own links do not ask.

Covered by `ExternalLinksTest` (JVM), and by `ExternalLinkGateTest`, `PostTextJourneyTest`, `EnvelopeJourneyTest` and
`MediaViewerJourneyTest` (emulator).

### Post detail

`app.pubky.post` is the iPhone app's `PostDetailView` and `PostDetailModel`: `PostDetailViewModel` loads the
thread and `PostDetailScreen.kt` draws it.

- What it shows: under "Replying to", the post a reply answers, drawn as a reposted post is; the post with all its text and
  its full date and time under it; then "Replies · N", N being the replies loaded, oldest first, or "No replies yet.". A
  deleted post keeps its thread under the deleted placeholder. A deleted parent shows the same placeholder and can be
  opened; a parent Nexus does not have shows "Post not found." and cannot.
- Loading: the post, its parent and its replies are each cache first (fresh: no request; stale: shown while it refreshes),
  and the cached post and replies show before the first request. A post Home has loaded shows at once. A failure shows only where
  there is nothing to show instead; a refresh that fails leaves what is there without a word. Pull to refresh, or the
  list's Refresh action, is the retry, as on iOS: the errors have no button.
- Paging: replies come 50 at a time, the next page when the last reply is on screen, from the last reply's place in
  the thread, which Nexus is asked for first (`last_post_score`: an edit raises the time a reply reports, and a page from then on would
  skip replies), on (`end`, which is inclusive), so replies indexed in the same millisecond are not skipped at a page boundary. The
  web starts one millisecond later and skips them. As on Home, a page asked for before a refresh is dropped, repeats are
  left out, and a failed page shows "Couldn't load more." with Try again. The end is an answer with fewer than 50 entries,
  counting malformed and repeated ones (the count is cached with the first page), or a full one that brings nothing new:
  a page or more of replies in one millisecond cannot be paged past.
- A refreshed post that answers another post than before gets that parent, and one that answers none loses it.
- Accounts: the holder reads through the viewer's `NexusReader`, so after another account takes the cache nothing late is
  shown or stored, nor told as a failure.
- Navigation (`PostRoute`): posts open on Home's back stack, each its own entry with its own holder and scroll position, so
  back returns to the same place at every level and asks for nothing. Opening the post already on top does nothing
  (iOS's `Router.push`), so a second quick tap opens nothing more, and a second quick tap on Back goes back once.
- The author of a post, a mention and a profile link open that [profile](#profile) on the same back stack, to any depth.
- What a card opens is iOS's rule: its own post, a quote included; the viewer's own plain repost opens the original. The
  reposted post in a card opens itself, a deleted one too; one Nexus does not have leaves the tap to the card.
- Rotation keeps the back stack, the posts and the positions. After process death the back stack is restored and each
  thread is read again from the cache or Nexus, returning to the row at the top. A place in the
  post or its article does not wait for the replies, which may fail; one among them waits until the first page is there, and has to be on it.

Where it departs from iOS:

- iOS's detail does not show what a reply answers, and stops at 50 replies. The parent and the later pages are additions,
  asked for by R3's acceptance scenario and this slice. The web shows the ancestors as a breadcrumb and the replies as a
  tree; here each level is its own screen.
- The parent is read after the post it belongs to and shares its row, so it does not arrive out of sight above it.
- iOS asks for the post, then the replies; here both are asked for at once.
- The reposted post is a separate button for VoiceOver; here it is an action of the card's one item.
- A collection's screen is its own page; see [Collections](#collections).

Covered by `PostDetailViewModelTest` and `NexusRepositoryTest` (JVM) and by `PostDetailJourneyTest`, `PostTextJourneyTest`
and `PostCardSemanticsTest` (emulator).

### Profile

`app.pubky.profile` is a user's profile, where only [following](#following), muting and [tagging](#tagging) them write, and the viewer's own, [which they change](#own-profile-and-status) and [edit](#edit-profile): the iPhone app's `UserProfileView` with `UserProfileModel` and
`ProfileScreenModel` (`ProfileViewModel`, `ProfileTab`), `UserListModel` (`UserListViewModel`: followers, following and
friends) and `ProfileTagsModel` with `TaggersModel` (`ProfileTagsViewModel`). The Posts, Replies and Collections tabs reuse
Home's `HomeTimelineViewModel` with the author's `FeedFilter`, as iOS does, and its list.

- The overview: avatar initial, name ("Unnamed" when there is none), short pubky, follower count (under the pubky where both do not fit on a line), "Follows you", the bio
  with its links, a pill that copies the pubky, one that shares the pubky.app address, and the status; "Tagged as"; the
  links; and the first posts. The other tabs are titled lists with their counts and iOS's empty texts. Articles and collections
  have the [cards](#articles-and-collections) they have on Home.
- A tap on the header's picture, or on the initial in its place, shows it enlarged (`EnlargedAvatar`, iOS's `AvatarZoomView`): a circle of 90 % of the
  width, at most 362 dp, over the dimmed profile. A tap outside the circle, system back and TalkBack's dismiss close it. It is a dialog, a window of
  its own, so nothing behind it can be reached. A [flagged](#moderation-and-mutes) picture that is still covered takes the header's first tap to be shown, and the next one enlarges it. TalkBack's
  double tap opens it covered; there a touch on it shows it, in the header too.
- The two top tags on a person's card, here and in Hot, have the border of the viewer's own and are said to be selected when the viewer gave that person the tag too.
- Mute, or Unmute, stands beside Follow in another person's header where the viewer can write ([Changing](#changing)). Home and the lists of posts
  follow at once; the muted person's own profile still opens.
- Links in the Links section: a web address opens in the browser, after ["Leave Pubky?"](#leave-pubky) unless it is on pubky.app, `mailto:` and `tel:` in the mail app and the dialler, and
  a pubky.app address of a profile or post in the app. Any other scheme has no row.
- A pubky Nexus does not know says "This content isn't available." with Retry; its tabs still open.
- The user and the first page of each list of people are cache first, as Home's list is; tags are not cached and do not
  refresh, as on iOS. A failure shows only where there is nothing to show instead.
- People come 10 at a time and tags 20, by offset. The offset and the end count what Nexus returned, as Home's paging does,
  and pages that add nothing new end the list by [Home's rule](#home-feed). A page asked for before a refresh is dropped.
- Everything is read through the viewer's `NexusReader`: after an account change nothing late is shown, stored or told as a
  failure.
- Navigation (`ProfileRoute`): a profile opens on Home's back stack from a card's or an open post's author, a mention or
  profile link, a person in a list and a tagger, by the rule posts follow: the profile already on top is not opened again,
  and an address that is not a pubky opens nothing. The Profile destination's first screen is the viewer's own, and what is opened from it stays on that
  destination's back stack.
  The route holds the pubky only. Coming back, a destination switch and rotation keep the open tab and each tab's list and
  position, and ask for nothing. After process death the profile and its tab come back and the lists are read again from the
  cache or Nexus; a position past the first page is not kept.
- The viewer's own profile starts with a [Notifications](#notifications) tab, except in the benchmark build; it opens on the overview all the same.
- Accessibility: each tab says its title, its count and whether it is selected. A person's card is one button, and Follow on it another.

Where it departs from iOS:

- The enlarged picture is also held to 90 % of the height, for landscape; iOS measures the width only.
- Where nothing can be written, tags are labels and "Tagged as" without any says "No tags yet"; else it has [chips and a "+"](#tagging), as iOS. A nameless profile's title is "Unnamed", where
  iOS's is empty.
- The whole card of a person opens them; on iOS only their name row does. Taggers' avatars stand beside each other, not
  overlapped, each in a 48 dp target of its own, and go under the tag, at the end, where they do not fit beside it.
- A label Nexus does not know yet, the viewer's own, is in the Tagged tab too when it is the only one; iOS then says "No tags yet".
- A first page of tags that fails shows the error with Try again, and the spinner shows until it arrives when the user view
  has no tags; iOS says "No tags yet" in both cases.
- A tab is at least 48 dp wide, so on a narrow phone the tabs scroll sideways.
- iOS counts the entries it kept, so one bad entry in a full page of people or tags ends its list; it also keeps a page
  asked for before a refresh. A lookup of taggers that failed is made again here, and not on iOS.
- A web link whose host a browser would rewrite (`127.1`) has no row.

Covered by `ProfileViewModelsTest`, `ProfileTabTest`, `ProfileLinksTest`, `ProfileStatusTest` and `SyntheticNexusTest` (JVM)
and by `ProfileJourneyTest`, `ProfilePictureJourneyTest`, `ProfileListsTest`, `PostTextJourneyTest` and `PostCardSemanticsTest` (emulator).

### Hot

`app.pubky.hot` is the iPhone app's `HotView` with `HotModel` (`HotViewModel`) and `HotFilterDrawerView`: three tabs under one
filter. It only reads.

- Tags: the first three hot tags as cards, with their place, up to three of the people who applied them and how many posts carry
  them, then the rest, up to 40 in all, as chips with their counts. Users: ten people, on the cards of a profile's lists. Posts: the most
  popular ones, in Home's list, so they page, and hide what Home's hides ([Moderation and mutes](#moderation-and-mutes)).
- The drawer is Home's, with Reach (All, My network, Following, Friends) and Timeframe (Today, This week, This month, All time);
  Hot starts from All and This month. The posts follow the reach only, as on iOS.
- Everything loads together when Hot is first shown, each list cache first (tags and people stay fresh for five minutes) and with its own
  loading, empty and error state. Retry, and a pull on Tags or Users, load all three again; a refresh that fails under a list says nothing.
  Who the people on the cards are is asked for after the tags; until it is known, or when that fails, a card shows the first letter of their pubky.
- Only the newest answer is shown. `HotViewModel.load` ends the load before it for the same list, so an older filter's or an older
  refresh's answer or failure, however late, changes nothing. Posts have Home's rule for it.
- A login's end drops everything still out: `NexusReader` neither shows nor stores it, and it is not told as a failure.
- Navigation: a post or a person opens on Hot's own back stack, by [Home's rules](#post-detail) (`OPENERS`). Coming back, another destination and
  rotation keep the tab, the filter, an open drawer and each tab's place, and ask for nothing. After process death they come back too, over the
  lists read again; as on Home, later pages are not cached, so a place past the first page of posts comes back as the top. A normal launch
  starts from the default.
- Accessibility: a card says its place, its tag and its count; each person on it is a button of their own ("Open profile of …");
  tabs say whether they are selected. Everything that can be touched is at least 48 dp. From 1.5 times the font size a tab's name goes under its icon.

Where it departs from iOS:

- A tag opens [Search](#search) with it, as on web; iOS opens the tag's own feed.
- The people on a card stand beside each other, each in a 48 dp target, not overlapped, and go under the name where they do not
  fit beside it. The whole card of a user opens them, as in a profile's lists.
- Each tab keeps its place when another is chosen; iOS starts it from the top.
- iOS lets the request of a filter that was left finish, stores its answer and does not show it. Here it is ended, so nothing of it is stored.
- The logo, the discovery button and the drawer's width are as on [Home](#filters).
- The web leaves muted people out of the active users and the cards. iOS does not, and neither does this.

Covered by `HotViewModelTest` and `SyntheticNexusTest` (JVM) and by `HotJourneyTest` (emulator).

### Search

`app.pubky.search` is the iPhone app's `SearchView` with `SearchModel` (`SearchViewModel`). Of the
network it only reads.

- With nothing typed it offers the last eight searches, with Clear, and three hot tags. A text is searched for 300 ms after the last letter, or at
  once with the keyboard's search key: up to ten tags that start with it, ten people whose name does, and ten posts that contain it. What
  one of the three could not answer is left out; only when all three fail does it say so, with Try again.
- A `#word` and the search key, or a tag that is tapped, becomes a chip in the field. With chips Search shows the people, the collections and the posts that
  carry all of them; the posts page as Home's do, and typing suggests more tags. The "x" at the end of the field clears the text and the chips.
- Only the newest search is shown. `SearchViewModel` ends the search before it with every change of the text (`stop`) or the chips (`endTags`), so an
  older answer or failure, however late, changes nothing. A space at the end of the text is no change.
- A login's end drops everything still out, as in Hot.
- Recent searches (`RecentSearchStore`): remembered with the search key, when a person that was found is opened, and when a tag is
  chosen, the same text in another case once. As on iOS they stay on the device, for each account by itself: a login that ended by itself and
  another account signing in leave them, and an explicit sign-out removes everybody's. One file per account in `noBackupFilesDir/recent-searches`, so not in a backup;
  the synthetic feed has its own in `recent-searches-synthetic`.
- Muted people and their posts are found, and flagged posts are blurred, as on iOS. A post the viewer has deleted is left out; one Nexus does not
  know yet is not added.
- A tag opens Search from post text, from Hot, from a person's card and from the button beside a tag on a profile (`LocalOpenTag`). It opens on top of the
  screen it was tapped on, on that destination's back stack (`TagRoute`), so Back returns there; the bottom bar's own Search stays as it was.
- What is found opens on the same back stack, by [Home's rules](#post-detail). A collection opens as one in Home does, on
  [its own page](#collections).
- Coming back, another destination and rotation keep the text, the chips and the place, and ask for nothing. After process death they come
  back too, over results that are asked for again; as on Home, later pages are not cached, so a place past the first page of posts comes back as the top.
- Accessibility: each chip's "x" says "Remove #…"; what was found, nothing found and a failure are under headings or announced. Everything that can be touched is
  at least 48 dp. From 1.5 times the font size people stand one to a row.

Where it departs from iOS:

- A tag opens Search with a chip, as on web, not a feed of its own; such a tag is not remembered as a search.
- The field stays above the list; on iOS it scrolls with it. Its "x" stays at its end however many chips there are.
- The hot tags are asked for alone, and kept for as long as a person's details; iOS reads them from its discovery page, with whom to follow.
- People and collections with the chosen tags are shown as soon as both are there; iOS waits for the posts too.
- A "#" alone looks up no tags or people, and posts with "#"; iOS asks for tags and people that start with nothing.
- After process death the text and the chips are restored, and the place when the first page holds it, else the top. iOS starts empty.

Covered by `SearchViewModelTest`, `RecentSearchStoreTest`, `AccountGraphTest`, `NexusEndpointsTest`, `PostLinkHandlerTest` and `SyntheticNexusTest` (JVM) and by `SearchJourneyTest`,
`PostTextJourneyTest` and `ComposeRulesDeviceTest` (emulator).

### Pictures and attachments

Avatars and post attachments show their pictures (`app.pubky.pictures`, `PostMedia`, `Avatar`), as the iPhone app's
`ImageLoader`, `MediaAttachmentsView` and `AvatarView` do.

- Loading: `Pictures` is iOS's `ImageLoader` over [Coil](https://coil-kt.github.io/coil/), one for the process. A picture is
  decoded at the first of iOS's size steps (64 to 2048 pixels) that covers what is drawn, never larger than it is. Up to
  64 MB stay decoded in memory, looked up while composing, so a row that scrolls back has its picture in its first frame;
  up to 256 MB stay on disk. Requests for the same picture share one load, which runs on when the row that asked is gone, and
  requests for two sizes of it share one download. What a row shows belongs to the address it asks for, so a reused row
  never shows another's picture.
- A failure is not remembered: the picture is asked for again when it next comes on screen. Coil by itself would keep a 404,
  and a file it cannot decode, on disk and answer from there; `PictureHttp` turns every answer but 200 into a failure before
  Coil sees it, and `Pictures` removes what could not be decoded.
- Where from: `PictureUrls.allows` lets through `https` addresses on the configured CDN's own host and port, without a user name
  or password, and nothing else is ever asked for but the pictures of [link previews](#link-previews), which have an allowance, a
  client and cache entries of their own (`PictureRequest.isOfLink`). `PictureHttp`'s client sends no cookie, credential or `Referer`, keeps no
  cookie and follows no redirect, which could lead to another host.
- Avatars: the profile's picture (`/static/avatar/…`) wherever an avatar is drawn; the initial, or the outline without a name,
  while it loads, when it fails and without one. Always hidden from accessibility services.
- Attachments, under a card's text and its reposted post, in the reposted post itself and on the post's own screen: one picture
  whole at its own shape, at most 384 dp tall; several pictures and videos in two columns of 208 dp tiles, an odd last one
  across both; at most four in a card, "+N" on the last, and all of them on the post's own screen (`PostMediaLayout`). A
  picture's place is held while it loads and when it fails, at the shape it had when last seen, else at 16:10. A single
  picture not seen before takes its own shape when it arrives, as on iOS: Nexus does not say what that is. A picture of an
  extreme shape is a line within the same width and height (`singlePictureSize`).
- A video is a tile with its name and Play, an audio file a row with Play and its name, any other file a row with its name, and its
  size when Nexus knows it (0.x files only). A tap beside the button does what a tap on the card does. See [Playback](#playback).
- A file that is no picture, video or audio opens in the browser, as a web link in post text does (`openInBrowser`), at its `main`
  address, and has iOS's download arrow. Only an address `PictureUrls.allows` accepts opens; without one the row is plain.
- A tap on a picture, in a card, in the reposted post, in the parent above a reply and on the post's own screen, opens the full-screen
  viewer on it, and so does the "+N", also on a video. The viewer (`app.pubky.media`, iOS's `MediaViewer`) holds every picture and
  video of that post and no other's, one to a page, with "2/3" when there is more than one, and a close button. A video
  plays on its page.
- The viewer follows its post while the card it is in is composed: a refresh that changes the attachments changes its pages, and it closes when
  the picture on screen, or the post, is gone. A card that is scrolled or rotated away, or gone from the list, leaves it as it is.
- In the viewer a picture is the `main` variant at the largest size step, 2048 pixels. The card's own, still in memory, stands in until
  it is there, and stays if it cannot be had. Both are drawn to fit the page, so nothing jumps.
- Zoom (`ZoomState`, iOS's limits): pinch from 1 to 4 times, around the fingers; a double tap goes to 2.5 times at that point, or
  back. A zoomed picture is moved up to its edges; from an edge a further swipe turns the page. At its normal size it is pulled down to
  close, past 120 dp or with a flick, while the screen under it shows through. No library: Compose's gestures were enough.
- The viewer is a window of its own over everything, so back closes it and the list under it has not moved. It belongs to the
  activity (`MediaViewerHolder`), so rotation keeps it and its page, though the zoom starts again. After process death it is closed.
- Which attachments: v1 addresses are read by the shared crate's rules (`CrateV1MediaNames`) and asked for at
  `/v1/static/files/`; only 0.x ones are looked up with `files/by_ids` (see [Nexus](#nexus)). When Nexus knows none of a
  post's attachments, the card says how many there are.
- TalkBack hears the attachments as one phrase of the card, in the place they are drawn: "2 pictures: a.png, b.png", then
  videos, how many more there are, audio files and other files. A v1 file has no name but its hash, which is read out, as
  on iOS. The card offers "Open 2 pictures, 1 video" as one action, on the first picture, "… of the original post" when both posts of
  a quote have some, and each file by name, numbered when two share one. In the viewer each page says its file's name, the
  counter "2 of 3", also when the page turns, and Close is a button.

Where Android departs from iOS:

- Pictures and files are actions of the card's one item, where VoiceOver finds a button for each.
- The viewer leaves the status bar visible: hiding it would move the list behind. A pulled picture follows the finger exactly and zoom
  stops at its limits, without iOS's rubber band.
- The place of a picture seen before is held at its own shape.

Covered by `PictureRequestTest`, `PictureUrlsTest`, `PictureHttpTest`, `SharedLoadsTest`, `PostMediaLayoutTest`, `ViewedMediaTest`,
`ZoomStateTest`, `MediaOpenerTest` and `SyntheticNexusTest` (JVM) and by `PicturesTest`, `SinglePictureTest`, `MediaJourneyTest` and
`MediaViewerJourneyTest` (emulator). Pinching, pulling and double-tapping by touch have no emulator test: their rules are
`ZoomStateTest`'s.

### Link previews

The first web link of a post's text has a card under the post's text and attachments (`app.pubky.linkpreview`), as iOS's `LinkPreviewService` and
`LinkPreviewView`: in every list, on a post's own screen, in a reposted post and in the parent above a reply; and a small one in the composer, for the
post answered or quoted. A page shows its picture at 16:9, its title and its host; a link to a picture shows that picture, whole, at most 360 dp tall;
anything else shows the host alone.

- **The linked page is never fetched by the device**, also not when a lookup fails. `LinkPreviewHttp` asks the web app's proxy,
  `GET https://pubky.app/api/og-metadata?url=…`, without cookies, a session or a pubky, with iOS's time limit of 10 seconds. It follows no
  redirect, as one could lead to the linked site. Any answer but 200, one over 64 KB and one that is no JSON object count as a failure.
- **Its pictures** (the page's social picture, or the linked picture) come straight from their host, as on web and iOS, so that host sees the reader's IP address.
  `LinkPreviewHttp.allows` lets through `https` on any host, without a user name or password, and looks at each redirect before anything connects to it.
  Avatars, covers and attachments keep to `PictureUrls.allows`: neither the allowance nor what was fetched under it is shared with them, in memory or on disk.
- **Remembered** (`LinkPreviews`, in memory only): the 200 links used last, an hour each, and a failure for a minute. Cards that ask for one link at the same time
  share one request, which runs on when they leave. A sign-out ends the requests and removes the answers and the pictures (`Pictures.removeAll`).
- **Scrolling back**: the answer and the picture are read while composing, so a remembered card has its size in its first frame. A linked picture keeps the place
  of its own shape, and a picture that could not be had is left out for a minute, so its card does not grow and shrink again.
- **YouTube** does not describe some videos to the proxy; their cover comes from the video's id, and a title like "- YouTube" is dropped, as on iOS.
- **A covered post has none**, and nothing is asked about its link, until the reader shows it; nor has a muted author's hidden post. An article, a collection and
  a link into Pubky have none either.
- **A tap** asks ["Leave Pubky?"](#leave-pubky) and does not open the post. For TalkBack the card is a phrase of the post's one item ("Link preview: title, host"),
  and the link is among the post's actions already, as one of its text's. In the composer it is to look at only.
- Without a `PictureSource.links` nothing is looked up and every card is its host. The synthetic feed's come from `SyntheticLinks`, in the process.

Where Android departs from iOS: a domain typed alone is text ([Post text](#post-text)), so it has no card; the card's link is an action of the post's one item, where VoiceOver finds a
button; the post quoted in the composer has the small card, where iOS draws the one of a list; the proxy's redirects are not followed and its answers are limited in size.

Covered by `LinkPreviewsTest`, `LinkPicturesTest` and `PreviewedLinkTest` (JVM) and by `LinkPreviewJourneyTest`, `ProtectionsJourneyTest` and `PostCardSemanticsTest`
(emulator). The real proxy has not been asked by any test.

### Playback

`app.pubky.media` plays a post's videos and audio as iOS's `MediaPlayback.swift` does: in a card, in the reposted post, in the parent above a
reply, on the post's own screen and, for videos, on their page of the viewer. `MediaPlayback` and `PlaybackCoordinator` are the rules, in plain Kotlin behind
`PlaybackEngine`; `ExoEngine` is the player, Media3's ExoPlayer with controls of our own; `VideoAttachment` and `AudioAttachment` draw it.

- No player exists and nothing is requested before Play. One thing plays at a time in the whole app: starting one pauses the one before, and so does
  opening the viewer or the composer. At its end a file is back at the start, showing Play, and
  the player is stopped: Media3 has dropped what it played and would otherwise fetch the beginning again at once. The next Play fetches it; a jump before that
  only moves the position. What a player that was let go still reports changes nothing.
- The player is let go when its tile, row or page leaves the composition, and also when it is scrolled out of sight in an item that stays, as in a long
  post on its own screen: once the whole tile or row is out of sight, as on iOS, not when only its controls are. One started from a card's action
  while out of sight is scrolled to, and let go when that scroll does not bring it into sight.
- The sound: audio focus is asked for with the first Play and given back when nothing plays (`SystemAudioSession`), so another app's music goes on, as
  on iOS. ExoPlayer's own handling keeps the focus while paused, so it is off. A call, another app taking the sound, or headphones unplugged
  pauses, and only the user resumes. While a call holds the sound, Play does nothing. The media volume applies.
- In the background: it pauses when the activity stops and stays paused on the way back. There is no service, notification or picture-in-picture.
- Rotation and process death end the player with the activity. The position is in the saved state, so the next Play goes on from there instead
  of from the start; it does not start by itself, because after process death that would be sound nobody asked for, and rotation is the same rebuild. Scrolling
  away and back starts from the beginning, as on iOS.
- Where from: the file's `main` address, and only one `PictureUrls.allows` accepts; without one there is no Play button. `MediaHttp`'s client is
  the pictures' client but for asking in parts: no cookie, credential, `Referer`, cache or redirect. The player reads that one file and no playlist, and
  its bytes are kept in memory only. Media3's log is off, as its messages can hold the address.
- A file that cannot be fetched or played goes back to Play with "Couldn't play this file." under it, which scrolls in a video's tile when large text makes it taller than that; Play tries again from where it was, or from the
  start when that play had got no further (within half a second), so that a place that cannot be decoded does not block the file. A network failure is
  retried up to three times in a row first, counted anew after progress; an answer that says no is not, and neither is a file that breaks off
  when neither its length, from any answer since Play, nor its duration is known, because Media3 would start it over for ever. A failure while paused (the system can take the decoder) only goes back to Play.
- TalkBack: a card stays one item and offers "Play video …", "Play …" or "Pause …" for its first six videos and audio files, and, once a video is
  open, a jump of 10 seconds either way. They come out of the 24 actions its links and files share. On a page of the viewer the button and the position are controls.
- Media3 brings two permissions, which the manifest removes: `ACCESS_NETWORK_STATE` and `WAKE_LOCK`.

Where Android departs from iOS: the controls are our own and stay in sight, without a time or a full-screen button; a failure is said in words, where iOS's video
player draws a crossed-out glyph and its audio row goes back to Play; rotation pauses, where iOS plays on; opening the viewer or the composer pauses the card's video;
after its end a video keeps its last picture until the next Play, also when the slider is moved, where iOS goes back to the first one.
A file the viewer has just published plays from the device (see [Picking](#picking-and-the-composers-row)): `MediaPlayers.playback` chooses where from.

Covered by `MediaPlaybackTest`, `MediaHttpTest` and `MediaOpenerTest` (JVM) and `PlaybackJourneyTest` (emulator, with real decoding), and, beside a card's pills and menu and for each way into the composer, by `CardActionsJourneyTest`. No test hears the sound or
unplugs headphones, and nothing was tried with TalkBack speaking.

### Articles and collections

The content of an article (kind `article`, or `long` in 0.x) and of a collection is a JSON envelope. `ArticleContent` and
`CollectionContent` (`app.pubky.posttext`) read it as iOS's types of those names do, and `PostCovers`, `ArticleViews.kt` and
`CollectionCard.kt` (`app.pubky.home`) draw it.

- An article needs a text `title` and `body`, a collection a text `name`; `items` are addresses (0.x) or `{uri, note}` (v1), and an entry
  that is neither is left out. Anything else is malformed, and is shown as a post of any kind is: its content as text, with its attachments.
- An article's card, in a list, in a repost and above a reply: the newspaper icon and title, the first paragraph in up to three lines and
  the cover at 16:9. As on iOS it lists no attachments and no reposted post.
- Its cover: the picture `cover_image` names, at `feed` in a card and `main` on its own screen. A `cover_image` that is null, empty or no
  picture means no cover. Without the field (0.x) it is the first attachment, if that is a picture the body does not show.
- An article's own screen: the title, the cover and all of the body. `ArticleMarkdown` reads headings (`#` and underlined), paragraphs, nested
  bulleted and numbered lists, quotes, fenced and indented code, rules, link definitions and pictures. A picture `attachment:n` is the post's attachment at
  that place in what the author wrote. No library: it is the block layer over the parser of [post text](#post-text). A body over 50,000 code points, the
  data model's limit, is shown as it is.
- A `[text](url)` in the body is a link under its text. A text that reads like the address of another host, and an address the app does
  not follow, has the real one after it: "paypal.com (evil.example)", as on iOS. When these would add more than 50,000 characters, which
  repeated links to one long address can, the body is shown as typed.
- The body of an open article is read on a background thread (`openArticle`) before the post shows, with a spinner until then. Each of its blocks is a
  row of the screen's list, so of a long article only what is near the screen is drawn and only its pictures are asked for. The rows look like one
  card (`cardPart`). The place in it is kept as in the thread: by row over a rotation, and after process death as long as the
  article still has that block. One block is never split: a single paragraph of 50,000 characters, or a body shown as typed, is laid out whole.
- A collection's card: the library icon and name, the number of posts, the owner's picture, the age, the description and the tags, over its
  cover. A tap opens its post, as any card's does, and one on the owner's picture their profile. It has no counts and no pills, as on iOS. Where the
  viewer can write, its tags are chips with a "+" (see [Tagging](#tagging)), also in a repost; on its own page they are one row that scrolls sideways.
  What takes the taps on the owner's picture is 48 dp high but only 40 dp wide, the picture and the gap on either side, as it is near the middle of a narrow card.
- Covers and pictures come only from where every picture does (`PictureUrls.allows`).
- TalkBack: a card stays one item, with "Cover image", "Collection …" and "2 posts" in the place they are drawn; the links of the excerpt, the
  profile of a collection's owner and its tags are actions. On an article's own screen the title, the cover and each block are items of
  their own after the card's, headings are headings, and a block offers its own links. The card's item says the date and time, the tags and the counts
  first, as before the body became rows; where they are drawn, after the body, they are an item once more.

Where Android departs from iOS:

- A cover, and a picture in a body, on any other host than the CDN's is not shown, and nothing stands in for it. iOS loads them from any host.
- The card above a reply, which iOS does not have, is an article's or a collection's too.
- A table is one line of text to a row, HTML stays as typed and footnotes are not read. A bulleted list inside a numbered one keeps its bullets;
  iOS numbers it.
- The parts of an open article are separate items for TalkBack, and its text cannot be selected.
- An excerpt is cut after 1,000 characters, at a space where there is one, before the three lines are.

Covered by `ArticleContentTest`, `ArticleMarkdownTest`, `OpenArticleTest`, `PostCoversTest`, `PostDetailViewModelTest`, `PostLinkHandlerTest` and
`PostPresentationTest` (JVM) and by `EnvelopeJourneyTest` and `LongArticleJourneyTest` (emulator).

### Moderation and mutes

`Protections` (`app.pubky.moderation`) says what is blurred and whose posts are hidden, as the iPhone app's `ModerationModel`,
`ModeratedUsers` and `PostListView` do. There is one per login, or per process for the synthetic feed, in `LocalProtections`.

- A post is moderated when the moderation account is a tagger of one of the configured labels, exactly
  (`ModerationRules`; the values, iOS's, are in `NexusConfiguration.moderation`). Never with an empty account id.
- `ViewerPolicy` is where the viewer's choices come in, read only: the blur setting and the muted authors. The debug app's synthetic feed starts
  with `SyntheticViewerPolicy`, which is all the benchmark's has, and follows what is changed in Settings; a real account's are its own ([Viewer preferences](#viewer-preferences)). Without a policy the blur is on.
- A moderated post shows a placeholder (`ModeratedContent`) for its text, attachments, title and cover, in a list, on its own screen, reposted
  and as the parent of a reply; its author, tags and counts stay. A moderated collection's card is the placeholder alone. What is
  blurred is decided while composing, so the content is never drawn first. The placeholder's blurred filler is a fixed text, not
  the post's.
- A tap on the placeholder shows the post for the rest of the process, everywhere, and does not open it. For TalkBack the card
  says "Post content moderated." where the text would be and offers "Show blurred content" as an action. Nothing of
  the content is said or offered: no text, attachment name or link.
- Nothing covered can be opened: its pictures and files have no tap and no action (`rememberMediaOpener`), and a viewer open on a post
  that is covered closes.
- A blurred post's pictures are not requested until it is shown, as on iOS.
- The picture of someone the moderation account flagged is blurred by 4 dp, and by a sixteenth of its size above 64 dp, under an eye-off icon until it is tapped, and the tap
  does not open them. It is requested all the same, as on iOS. Before Android 12 (API 31) `Modifier.blur` does nothing, so the
  initial is drawn, faintly, in place of the picture, and none of the picture; the placeholder's filler is left out there.
- Whom it flagged is noted from every user a fetch decodes and stores (`ModeratedUsers`), since an avatar is drawn from details that carry no
  tags. The set is one entry of the account's cache, stored in the same step as the page, and read before any cached page
  can be. It goes with that cache; see [Nexus cache](#nexus-cache).
- Posts by muted authors are left out of Home and of a profile's Posts, Replies and Collections (`VisibleFeed`), and nowhere
  else, as on iOS: not on a post's own screen, among its replies, in a profile's overview or in lists of people. A repost of a muted author's post by someone
  else stays. When the last post loaded is hidden, the list asks for the next page by itself; the last row on screen asks as
  before. When everything has loaded and all of it is muted, the list says "Every post loaded here is from someone you muted."; if a
  page fails before any post shows, the error and its retry fill the screen.

Where Android departs from iOS: iOS blurs a flagged picture by 4 pt at every size, under which an enlarged one could be made out; the parent shown above a reply, which iOS does not have, is covered too; and a cache that has lost the set of flagged people is wiped, as the system may delete single files of it, where
iOS keeps the set in the account's defaults.

A flagged picture can only be shown by touch: avatars are hidden from accessibility services, as on iOS.

Covered by `ProtectionsTest`, `AvatarTest`, `ModeratedUsersTest`, `VisibleFeedTest`, `HomeTimelineViewModelTest` and `SyntheticNexusTest` (JVM)
and by `ProtectionsJourneyTest` and `ProfilePictureJourneyTest` (emulator).

### Synthetic feed (debug)

`app/src/debug/` swaps the application for `DebugPubkyApplication`, and `app/src/benchmark/` for `BenchmarkPubkyApplication`; the container of either reads Home through
`SyntheticNexus` (`app/src/synthetic/`): a `NexusTransport` that answers the repository's requests itself, so the real repository, cache and
screen run unchanged and no request leaves the app. Its host is `synthetic-nexus.invalid` (never resolves), its viewer
is "Synthetic Viewer" and its authors "Fixture Ada", "Sample Bo" and "Placeholder Cy". Its cache is
`nexus-cache-synthetic/`, beside and apart from the `nexus-cache/` real accounts use.

- 42 posts, 7 minutes apart counting back from an origin recorded beside the cache (`nexus-cache-synthetic.origin`) and
  kept while that cache exists, so a later process, after midnight or days later, answers with the posts its cached page
  holds and pages on from its cursor. Each older page asked for by time repeats the two posts before
  its cursor; one asked for by offset (Popularity) starts at that offset and repeats none. The last page is short.
  Among them: tags, a reply, the viewer's own repost, a quote, a long post, an author without a name and one without a
  profile, a deleted post, reposts of a deleted and of a missing post, one with 23 tags (post 13; two pages), and each case of
  [post text](#post-text): markdown, mentions, links under `example.com`, and other schemes that stay text.
- Threads: every post has as many replies as it counts. Post 5 ("Line 1 of a long synthetic post") has 62, more than a
  page; the last is post 2 of the feed and the first has two replies of its own. Post 6 has none. Post 17 answers a
  deleted post and post 18 one this Nexus does not have. The first request for a later page of replies fails once.
- Profiles: everyone above has one, whose counts match its lists, and so have 20 "Synthetic Follower" accounts. Fixture Ada
  has 23 followers (three pages), 23 tags (two pages), a bio, a status, links and four collections, which Home's feed holds
  only under the Collections filter. The author without a name has no bio, links, followers or tags either; the one without a profile is unknown
  (404). The first request for a later page of people or tags fails once.
- Filters: every reach, both sorts and every content list something of their own. The viewer follows Ada and Bo and is
  friends with Ada; All adds six posts of "Outsider Fay", whom nobody follows; Popularity puts post 5 first and has five
  pages for My network; and from post 20 on the plain posts take turns at being an image, a video, a link, a file, an
  article or a note and say so, or, for an article, have content of its shape. Collections are listed only when asked for. Me holds the viewer's one repost, so Me with
  Images is empty.
- Attachments and pictures (`SyntheticPictures`): post 10 has two pictures, one of each file format, and post 19 reposts it. From post
  20 on: a wide (20), a tall (27) and two partly transparent pictures (33, 39); one that takes 4 seconds (25), one that is
  missing (26, 404) and one that is no picture (32); two, three, five and six attachments (28, 33, 34, 41), and four with a video
  (35); videos (21, 42), audio files (30) and documents (23, 37) of both formats. Ada and Bo have a picture, Cy's is
  missing and Fay's is slow. Every video is one generated clip and every audio file one generated tone (`SyntheticMedia`), four seconds each. The pictures are plain coloured PNGs drawn on the device; an interceptor in front of the
  network answers for the CDN, so no connection is opened. Their disk cache is `pictures-synthetic/`.
- The clip and the tone were made with ffmpeg from its own generators, and are in the source as Base64 (1.5 and 4 KB):

  ```sh
  ffmpeg -f lavfi -i "color=c=0x1E4D8C:size=160x100:rate=5:duration=4,drawbox=x='mod(t*40\,160)':y=30:w=40:h=40:color=0x2F855A:t=fill" \
    -c:v libx264 -profile:v baseline -level 1.0 -pix_fmt yuv420p -preset veryslow -crf 30 -g 5 -an -map_metadata -1 \
    -fflags +bitexact -flags:v +bitexact -bsf:v 'filter_units=remove_types=6' -movflags +faststart clip.mp4
  ffmpeg -f lavfi -i "sine=frequency=440:sample_rate=16000:duration=4,volume=0.2" -ac 1 -c:a libmp3lame -b:a 8k \
    -map_metadata -1 -id3v2_version 0 -fflags +bitexact tone.mp3
  ```
- Articles: post 24 is a v1 one with a cover, every kind of block, two pictures of its own and one on another host; 31 a 0.x one (`long`)
  with a long title and its first attachment for a cover, which post 22 quotes; 38 has no body, so it is malformed; Fay's has a null cover.
  Ada's collections: a 0.x one with a description and a cover, which post 40 reposts; a v1 one with a cover and a long name; one whose cover is
  on another host; and a malformed one.
- The longest articles there can be (only in the debug and benchmark apps; tests ask for them with `withLongArticles`), three after post 3: 50,000 characters of text,
  10,000 one-letter list items, and 40 pictures shown 2,000 times.
- Web links (only in the debug app; tests ask for them with `withLinks`), three posts after post 15: a page with a title and a picture, a picture, and a page nothing is
  known of. `SyntheticLinks` stands in for the proxy and for the hosts of the pictures, behind the app's own clients, so nothing is ever asked of the network.
- Moderation and mutes (only in the debug app; tests ask for them with `withProtected`), 21 posts between the 42. After the first post: one the
  moderation account flagged, a repost of it with words, a flagged post with two pictures and a file by "Flagged Gil", whose own picture is
  flagged too, another post of theirs that is not, a repost of their flagged collection, which the Collections filter lists, and a flagged article. After post 12:
  14 posts in a row by "Muted Mo", more than a page, which Home leaves out, then Bo's repost of one of them, which it shows.
- Notifications (`SyntheticNotifications`): 46, of which four are new, on two full pages and a short one. The first page has every type, one the app does not know and a
  malformed entry; the only removed profile tag is on the third. The first request for an older page fails once. The read mark goes to the homeserver in the
  process, so a new process has four new ones again.
- Searching for people by name or id finds all of the above, muted and flagged ones too. Posts are found by their text, and tags by their start. The
  posts with a tag are those that say so; the hot `topic-…` ones are on every post, so that their list pages, and the hot tags are on Ada, Bo and Cy too. A search for "fixture"
  takes five times as long as any other.
- Answers take 600 ms, so loading states can be seen. The third older page fails once (Try again loads it), and each
  first-page request after the first finds one new post on top. Those new posts live only as long as the process.
- `adb shell am start -n app.pubky.mobile.debug/app.pubky.MainActivity --ei pubky.synthetic.failFirstPages 1` makes the
  next first-page request fail: on an empty cache (clear the app's storage first) the first-load error, on a cached
  one the failed refresh. `pubky.synthetic.failPosts` and `pubky.synthetic.failReplies` do the same for the requests for
  a single post (a detail or a parent) and for a post's first replies; a reply not opened before shows the errors, as Home
  does not have it. `pubky.synthetic.failProfiles` does it for a profile, and `pubky.synthetic.failFilters` for the change to another
  filter than the default, except Me. `pubky.synthetic.failHot` does it for Hot's tags and people, one request each, and `pubky.synthetic.failSearch` for a search, three requests
  for a text. `pubky.synthetic.failNotifications` does it for the newest notifications, which are asked for as soon as the app shows. `pubky.synthetic.failSupport`
  has the made-up support desk refuse the next messages. The extras are read when the activity starts fresh, so stop the app first (`am start -S`).
- Hot (`SyntheticHot`): tags and people for each reach and timeframe, 45 tags among everybody, fewer the nearer the reach, and none among
  friends today. What is asked for all time takes five times as long, so that a choice made after it is answered first.
- Writing (only in the debug app, `ScriptedWrites`): the "+", articles, the pills, the reply bar, the "More" menu, the Follow buttons, the tags and the viewer's status and profile write to a map in the process, through the app's own write path; only an
  edit or a deletion of the viewer's post 3, whose made-up id the specs refuse, is answered beside it. `--es pubky.synthetic.write
  failOnce` makes the next post, deletion, or change of a follow, a mute, the settings, the profile or a saved feed fail, `loseOnce` stores it but loses the answer, `slow` lets each request take 5 seconds, `failTags` refuses every tag, added or removed, and `success` is as without it. For a post with files and an article with a cover, `failUpload`
  refuses the next file, also a new avatar or a collection's cover, `refusePost` the next post after its files were taken, and `loseAnswer` stores the next post and loses the answer. `refusePreference` refuses the next change of a setting or a mute for good, and `failDelete` keeps one file from being deleted through all three tries, so that "Delete Account" fails once. What was
  published shows as long as `OwnPosts` keeps it; the synthetic Nexus lists it only when a test says so (`index`, and `indexProfile` for a profile).
  The map starts with two [saved feeds](#saved-feeds), Bitcoin and Pubky, and the viewer's `profile.json`, which a test can change or delete as another client would (`ScriptedWrites.profileJson`), a settings file and the mute of the synthetic feed's muted author.
  Settings and mutes begin anew with each process.
- Messages to the support desk (`ScriptedSupport`) are taken in the process and go nowhere; see [Feedback](#feedback).

Where Android departs from iOS, and why:

- No navigation bar logo or discovery button: the app's name, as a heading, stands in for the logo. The filters are
  [above](#filters).
- The card is one accessibility item that opens the post and
  whose text follows the drawing order; iOS's card is a button labelled "Post by …, time", then its parts. What TalkBack says for it has not been heard on a device.
- The first-load error shows Lucide's triangle alert; iOS uses the SF Symbol `wifi.exclamationmark`.
- Additions iOS does not have: only the current load ends the refreshing state, and a holder stops once the cache has
  changed owner (both above). Counts and the attachment line use plural resources where iOS interpolates a number.

Covered by JVM tests (`HomeTimelineViewModelTest`, `NexusReaderTest`, `PostPresentationTest`, `PostContentParserTest`,
`MentionNamesTest`, `PostLinkHandlerTest`, `SyntheticNexusTest`, `AppContainerTest`) and by Compose tests that CI's `android-emulator` job runs on the debug build
(`HomeFeedJourneyTest`, `HomeTitleJourneyTest`, `OfflineJourneyTest`, `HomeFiltersJourneyTest`, `SavedFeedsJourneyTest`, `SavedFeedWritesJourneyTest`, `HotJourneyTest`, `SearchJourneyTest`, `EnvelopeJourneyTest`, `LongArticleJourneyTest`, `ProtectionsJourneyTest`, `PostTextJourneyTest`, `PostDetailJourneyTest`, `ProfileJourneyTest`, `FollowJourneyTest`, `BookmarksJourneyTest`, `CollectionsJourneyTest`, `OwnCollectionJourneyTest`, `NewCollectionJourneyTest`, `SettingsJourneyTest`, `HelpAndLegalJourneyTest`, `FeedbackJourneyTest`, `ReportJourneyTest`, `TagJourneyTest`, `CollectionTagJourneyTest`, `PaneTitleJourneyTest`, `OwnPostsJourneyTest`, `CardActionsJourneyTest`, `ComposerInputTest`, `ComposerScreenTest`, `ComposerJourneyTest`, `ArticleJourneyTest`, `LongArticleComposerTest` and `ComposerRecreationTest`, in `app/src/androidTestDebug/`; `PostCardSemanticsTest`; `AppNavigationTest` recreates the debug
app's activity).

## Nexus

`app.pubky.nexus` reads Nexus, the public, unauthenticated index of Pubky data, as the iPhone app does
(`../PubkyApp/Nexus/`): `NexusClient` over `OkHttpNexusTransport`, `NexusEndpoints`, the wire models, `FeedFilter`,
`SocialUri`, and `NexusRepository` for timelines, replies, posts, users and their hydration, with the cache in front
([Nexus cache](#nexus-cache)). `RealAccount` builds it over the real transport for the [real account](#real-account), the only one whose requests leave the app. The debug and benchmark builds build one in `AppContainer` over the synthetic
transport ([Home feed](#home-feed)), and the debug build another in `ScriptedNexus` over that transport, for a [scripted account](#scripted-account-debug) without a
profile.
Android does not use Nexus's `v1/bootstrap` yet. Nexus is never asked what the viewer saved: that is private, and on their homeserver ([Bookmarks](#bookmarks)).

- The transport sends `Accept: application/json` (and `Content-Type` on POST), with 20 s connect, read and write
  timeouts, as iOS's `timeoutInterval = 20`. Failures are `NexusException`s, iOS's `NexusError` case for case. A
  cancelled caller gets its `CancellationException` and the OkHttp call is cancelled; `NexusException.Cancelled` is only
  for a call something else cancelled.
- JSON is read as Swift's `JSONDecoder` reads it: unknown keys ignored, a malformed array element skipped
  (`LossyListSerializer`), a null where iOS has a default taking it, a quoted number or boolean (`"123"`, `"true"`)
  refused (`StrictJson.kt`). One difference: Swift reads an integral `1.0` as an integer and this does not; Nexus sends
  plain integers. A file's `urls` may be an object or a string holding one.
- OkHttp's manifest registers its `PlatformInitializer` with AndroidX Startup's provider, so it runs at app start: it
  records the application context and picks OkHttp's platform. It makes no request.
- Endpoints give the same strings as iOS, query encoding included. v1 media URLs are built directly under
  `/v1/static/files/`; only 0.x attachments go to `v0/files/by_ids`. Which v1 URIs name media, and their type, is the
  crate's `v1_media_filename` and `media_type_for_filename`; the repository takes them as `V1MediaNames`. In the app
  that is `CrateV1MediaNames`, over `rust-adapter`'s `V1MediaRules` (which turns the one failure the bindings raise
  for these, a string with a lone surrogate, into "not media" and `application/octet-stream`). The debug
  and benchmark builds' feeds use it, the synthetic one included. The JVM tests cannot load the crate and
  use `CrateRulesV1MediaNames` (`src/sharedTest/`), a stand-in that follows the crate's own checks: a 52-character
  z-base32 owner ending in `y` or `o`, a 26-character Crockford hash whose two padding bits are zero, no query or
  fragment.
  `CrateV1MediaNamesTest` (on the device, debug and minified) shows the two agree on every URI and file name in
  `V1MediaNamesCorpus`, the fixtures' media URIs included. The fixtures' owners and hashes are valid encodings, so
  the crate accepts them too.
- `NexusDecodingTest` (on the device, debug and minified) runs `NexusRepository` over the JVM tests' synthetic fixtures
  with the crate's rules, to show the models still decode after R8.
- R8: kotlinx.serialization and OkHttp ship their own rules; the app adds none for the release build. The minified
  build keeps `app.pubky.nexus`'s public API (`proguard-minified.pro`), because two of its tests call the app's copy there
  (`NexusDecodingTest`, `CrateV1MediaNamesTest`), and R8 may remove or rename what the app itself does not need by name.

### Nexus cache

`NexusCache` is the iPhone app's `NexusCache` (`../PubkyApp/Nexus/NexusCache.swift`). `NexusRepository`'s
`cached…` reads answer from it alone; its `fetch…` reads ask Nexus and store what iOS stores.

- Entries are JSON files in `nexus-cache/` under `Context.cacheDir` (`NexusCache.DIRECTORY_NAME`), which the system may
  purge and which is never backed up. There must be one live instance per directory: the lock, the owner and the
  epoch belong to the instance. Each file is named by the SHA-256 of its key and holds the value and when it was
  stored. A memory layer bounded in bytes (16 MiB, least recently used out first, down to 90% when full) fronts them;
  `trimMemory()` empties it and the files still answer. An entry bigger than the whole budget stays on disk only.
- A write goes to a temporary file renamed over the entry, so a killed process leaves the old entry or the new one. A
  file that cannot be read or decoded (corrupt, truncated, another shape) is a miss; a failed write is dropped and never
  fails the read that caused it. Disk work runs on `Dispatchers.IO` and one mutex orders every operation, as iOS's
  actor does.
- Account and format: `activate(pubky)` compares the recorded owner (`owner`: the pubky and `NexusCache.FORMAT`) and
  wipes every file of another account, another format or no known owner before anything is read. Android counts its
  own formats from 1; the constant's comment says when to bump it. The wipe deletes the owner record first and writes
  the new one last, after every entry is gone, so a wipe cut short leaves nothing readable under any owner, and one
  that cannot remove a file leaves the cache inactive. `removeAll()` (sign-out) wipes and deactivates. `endReads()` (the end of any
  login) moves the epoch on and keeps the contents, so an answer still out for that login is dropped.
- Lifetimes and keys are iOS's: posts, replies and timelines are fresh for 5 minutes, users for 10 (`NexusPolicy`).
  Keys are iOS's strings (`NexusRepository.Key`): every key of an endpoint that takes `viewer_id` carries the viewer
  (`-` for none), and `user:{pubky}` (public profile details) is shared by every viewer. A timeline fetch stores its
  first page (later pages are not stored), a post fetch the post under the id Nexus answered with, a replies fetch the
  page, a user fetch the view, a fetch of followers, following or friends its first page (`users:…`, as fresh as a user); every fetch also stores the details of each user it decoded, and hydration reuses fresh
  ones without a request. `fetchUserDetails(pubky)` (`v1/user/{id}/details`) is not cached, as on iOS.
- The people the moderation account flagged are one more entry (`moderated_users`), written before the pages of the same fetch.
  `activate` reads it in its own locked step, and wipes the cache when it is missing, since the pages would show those people's pictures.
  When it cannot be saved, its old file is deleted; if that fails too, the pages stay in memory only, never on disk beside an older
  record. Every later fetch tries to save it again.
- The file table is iOS's: which blob each of the viewer's own 0.x file records names, from every post read from Nexus or the cache, a repost's
  original included. It is in memory only, `trimMemory()` leaves it, a wipe empties it, and [the clean-up after a deletion](#files-of-a-deleted-post)
  asks it. iOS records its uploads there too; Android's are all v1 files, which that never deletes.
- What survives a restart: every entry on disk, while the same account is activated in the same format and the system
  has not purged the cache directory. The memory layer does not.
- What that lets a reader see offline: the first page of the lists of posts read before in Home (by filter or saved feed), Hot, a profile, Collections,
  Bookmarks and under tags chosen in Search, and of a profile's lists of people; a post opened, with its parent and the first page of its replies; a collection opened, with
  its posts and not its replies; a profile opened; the tags and people of a Hot filter read; the newest page of notifications; Search's hot tags, for ten minutes; and the
  pictures on disk ([Pictures and attachments](#pictures-and-attachments)).
  A post Home lists opens from Home's page without its replies. Not kept: later pages, a profile's tags, the lists Search finds for a text, and its list of
  people for tags. The first page of the collections it finds for tags is stored, but Search asks for it anew each time and does not show the stored one. A mention, a tagger or a person in a notification looked up more than ten minutes ago shows its short key offline.
- Nothing watches the network, as on iOS: once it is back, a pull, Retry or reaching the end of a list asks Nexus, and nothing does by itself.
  A stale entry whose refresh fails stays; on Home the reason stands above the list, on a post or profile nothing says so. An empty
  one does not: a cached page of Home, or of a post's replies, without a post turns into the error, as there is nothing to keep.
- A real account is restored with its homeserver, as on iOS: opened offline, it shows "Couldn't restore your session" and none of
  this until Retry works.
- `AppContainer` builds the instance over the synthetic feed's directory, in the debug and benchmark builds, `RealAccount` the real account's over
  `nexus-cache/`, and the debug build's `ScriptedNexus` one in a directory of its own. Each is built at most once per process. When
  Android asks for memory back (`onTrimMemory` at `TRIM_MEMORY_BACKGROUND` and above, and before API 35 at
  `RUNNING_LOW` and `RUNNING_CRITICAL`), the application has them run `trimMemory()`, as iOS does on a memory warning.

Where Android departs from iOS, and why:

- Nothing is read or written before `activate` has checked the owner, nor after `removeAll`. iOS reads and writes an
  unactivated cache.
- A fetch stores nothing until it has succeeded, then everything in one locked step; one that fails, or is cancelled
  before that step starts, stores nothing, and one whose step has started stores everything. The users it decoded are
  stamped at that step, not on arrival, and a later hydration pass of the same fetch reuses them without a request. iOS
  stores a fetch's users as soon as they arrive, and its later pass finds them fresh in the cache. Stamping later means
  those users stay fresh longer than on iOS, by as long as the rest of the fetch took.
- An answer that arrives after the account changed or the cache was wiped is dropped: each fetch carries the cache's
  `epoch()` from its start, and every change of owner and every wipe moves it on. iOS writes such an answer into the
  next account's cache, under the previous viewer's keys.
- An entry stored after the current time (the clock was set back) is stale, so it is shown and refreshed. iOS counts it
  as fresh until the clock passes its lifetime again.

## Notifications

`Notifications` (`app.pubky.notifications`) is iOS's `NotificationsModel`: one login's notifications and until when they are read. It is
made with the login's `Feed` and over with it; an answer that comes later is neither shown, saved nor written. The [real account](#real-account) has one, and
the debug build's synthetic feed; the benchmark build has no tab and no badge.

- **Reading.** `v1/user/{pubky}/notifications`, 20 a page, the first one cached as iOS caches it. A malformed entry is left out and the
  rest of its page kept; a type the app does not know is kept too. After each page one request asks who the people of the rows shown are,
  each of them once.
- **Paging.** An older page is asked for from the time of the oldest entry on, itself included, so that others of that millisecond are not lost; what is
  listed already is left out. When as many share one time as a page holds, the next page starts a millisecond earlier. Only a short page is the end. A page that failed can be asked for again. Under a type filter it pages on until a
  row lands, and stops at the end, at a failure, at a page that brings nothing new and when the row that asked leaves the screen; the page under way still lands.
- **The read mark** is `/priv/app.pubky/v1/last_read.json`, `{"timestamp":<Unix ms>}`, which web and iOS share; where there is none, the
  0.x `/pub/pubky.app/last_read` is read instead. The later of this device's and the homeserver's counts, and it only ever moves forward,
  whatever order answers come in. Showing the list writes the newest notification's time, one write after the other, each only after the
  homeserver's mark was read and is older. When that read or the write fails, this device keeps its mark and the next one carries it.
- **This device's mark** (`LastReadStore`) is a JSON file per account in `noBackupFilesDir/notifications-last-seen/`. As on iOS only an
  explicit sign-out removes them, every account's, and so does the deletion of an account, which ends in one. A refused grant and a launch without a
  session leave them, so what was read here stays read after the next sign-in. A login that has ended writes no mark any more.
- **When.** The shell (`NotificationsHost`) loads them once it shows, for the badge. A pull loads them again. Both, and each return to the front, ask for
  the homeserver's mark.
- **The tab** (`NotificationsTab`) is the first on the viewer's own profile: the title with how many are loaded, the type filter, and a card with a row for
  each. A row leads where iOS's does; a deleted post and an unknown type lead nowhere and are disabled.
- **The badge** on the bottom bar's Profile counts what is new among what is loaded, "99+" at most. Showing the tab clears it; the rows that were new
  keep their dot for the rest of the login. Its figures do not grow past the default font size, as the picture under them does not: at twice the size they covered the whole item.
- The tab and the filter outlive rotation and the process. The list is then read again, from the cache or Nexus.
- **For TalkBack** a row is one button that says its text and ", new", as iOS's does; like there, its time is not said. While there are new ones Profile says
  "Your profile, 4 new notifications". At 1.5 times the font size and above a row's time goes under its text, which is then shown whole.
- Between the read of the homeserver's mark and the write, another client can write a later one, which is then replaced: the homeserver
  offers no conditional write here. iOS and web have the same gap.

It differs from iOS in these points:

| Android | iOS | Why |
|---------|-----|-----|
| When as many entries share one time as a page holds, the next page starts a millisecond earlier. | It stops there. | Both ask for an older page with `start` = the oldest time and leave out what they have, so the same page would come again and again. Web asks with `start` = the oldest time - 1, which loses what shares that millisecond across a page's end. |
| Right before a write the latest mark the homeserver ever answered with in this login counts. | The answer of the read before that write. | An older answer that comes late would let a later mark be written over. |
| A 0.x mark that cannot be read is a failure, and nothing is written. | It counts as none. | An older mark could be written over it. |
| Whether a page was full counts what Nexus returned. | It counts the entries kept. | One malformed entry would end the list. |
| A page asked for before a refresh is dropped. | It is added to the new list. | As in Android's other lists. |
| An actor that is no pubky is not asked for. | It is. | Nexus refuses the whole request for one. |
| Under a filter that shows nothing yet, a failed page shows its retry row, and a page that brings nothing new ends in "No notifications of this type." | The spinner stays in both cases. | It would never go. |
| The badge is said with "notification" for one. | "1 new notifications". | Android's plural resources. |
| "Profile" is said by its label while nothing is new. | "Your profile". | The bar's items are named by the label under them. |

Tests (`src/test/`): `NotificationsLastReadTest` (the mark, two devices in turn, late answers, the end of the login),
`NotificationsPagingTest`, `NotificationsAccountTest` (the mark on the device over sign-out and a refused grant) and `NotificationPresentationTest`
(every type's text and destination). On CI's emulator: `NotificationsJourneyTest`.

## Session storage

`app.pubky.session` holds the first piece of M3: where the session and a pending sign-in are kept. Only the
[account engine](#account-engine) calls it: the [real account's](#real-account) over
the files below, the debug build's [scripted account's](#scripted-account-debug) over files and keys of its own. It needs no R8 rule: the JSON is read and written by hand, with no generated serializer.

- `SessionStore` / `EncryptedSessionStore`: one `StoredSession` (schema, strategy, pubky, session secret), in the JSON iOS
  writes. `PendingFlowStore` / `EncryptedPendingFlowStore`: one `PendingFlowRecord`, iOS's fields; `createdAt` is epoch
  milliseconds. Both records print as redacted. A third store of the same kind is [sign-up's](#signing-up): the unused invite code.
- Each store is one file in `noBackupFilesDir/session/`, encrypted with AES-256-GCM under a key generated in the Android
  Keystore. The layout is in `EncryptedRecordFile`; the header, which names the file's purpose and its key, is
  authenticated, so one file cannot stand in for the other.
- A write goes to a temporary file, is synced and is renamed over the record. Syncing the directory after a rename or a
  delete is best effort, so a power cut just then may still bring the previous state back. A write reuses the record's
  key and, when that key is gone, makes a new one under a new name. It never generates over an existing name: Android 9
  to 11 delete the old key first, so a failure there would lose a record that was still readable.
- Reading changes nothing. `delete()` succeeds once the file is gone. Removing its keys after that is best effort:
  any left over go with the next delete that can remove them.

What a read reports, and from which errors:

| Case | From |
|------|------|
| `Absent`: the only "signed out" | No file. For a pending sign-in also a decrypted record this build cannot interpret, as on iOS. |
| `Unsupported` (session only) | Decrypted, but another schema or strategy (a cookie record included), or not a session. |
| `Undecryptable(KEY_LOST)` | The Keystore has no such key; `KeyPermanentlyInvalidatedException`; on Android 13 and later, `KeyStoreException` codes `ERROR_KEY_DOES_NOT_EXIST` and `ERROR_KEY_CORRUPTED`. |
| `Undecryptable(DAMAGED)` | `AEADBadTagException`; a file too short, for another purpose, or of an unknown layout. |
| `Unavailable`: try again | Every other error, known or not: a locked device (`UserNotAuthenticatedException`), `ProviderException`, `UnrecoverableKeyException` without one of the causes above, any other I/O error. |

An unknown error is "try again" because the other mistake signs the user out. The cost: before Android 13 a corrupted key
has no public code, so it stays "try again" for good, and the caller must still offer signing out. Before Android 12,
`KeyStore.getKey` also answers null when the Keystore service does not respond; `AndroidKeystoreKeys.load` tells that
apart from a missing key (its comment has the reasoning, from the source of Android 9, 10 and 11).

**Not tied to the device being unlocked**, which iOS's record is (`kSecAttrAccessibleWhenUnlockedThisDeviceOnly`).
[`setUnlockedDeviceRequired`](https://developer.android.com/reference/android/security/keystore/KeyGenParameterSpec.Builder#setUnlockedDeviceRequired(boolean))
is not reliable from API 28 up. Its documentation lists bugs in Android 12 to 14, fixed in 15: without a secure lock
screen the keys cannot be made or used, removing the lock screen deletes them (a lost session), and unlocking with some
biometrics does not make them usable again. Up to Android 11 it did not restrict encryption either. In Android 9's source,
a "user not authenticated" error on a key with no user authentication becomes `KeyPermanentlyInvalidatedException`, so
"locked" could look like "lost". Using it on Android 15 and later only would give two behaviours to test and explain.
What protects the files instead: Android's file-based encryption until the first unlock after a restart, the app's
sandbox, and a key that cannot leave the Keystore. The app is not direct-boot aware, so it never runs before that unlock.

**No StrongBox.** It may be absent, and the fallback cannot be tested on an emulator. The ordinary Keystore is used, which
is hardware-backed where the device has it.

Tests: `src/test/` covers the formats, the redaction and every mapping above with a fake key source, and reads checked-in
files made outside the app's code (`src/test/resources/session/`). `EncryptedStoresKeystoreTest`
(`src/androidTestDebug/`) runs on the real Android Keystore of the emulator, in the debug build and [under R8](#the-features-under-r8). In-memory stores for other tests are in `src/test/`.

## Grant client and session holder

Only the [account engine](#account-engine) uses them.

**`GrantClient`** (`rust-adapter`) is the app's way to the crate's grant sign-in, iOS's `GrantAuthClient`: start a
sign-in or restore a saved one (`GrantFlow`: its link, `save`, `approve`, `cancel`), restore a session
(`GrantSession`: `exportSecret`, `signOut`, the reads `getText` and `listAll`, the writes `putText` and `delete`, which only
the [write service](#writing-posts) calls, `exists` and `putFile` for the [uploads](#attachments), and the three calls of the [migration](#migration-gate)), and compare capabilities. `listAll` is iOS's, page by page until a short one, except that it
never returns part of a listing: a later page that is a 404, or a cursor that comes back, is a failure. `RustGrantClient` is the real one, over `withCancelToken` and `RustObjectOwner`; tests stand in for the
interface. Every failure is a `GrantException`, one case per crate error, with no message, cause or suppressed error.
As on iOS, anything unexpected from the bindings is `Network`. `Closed` is Android's own: a call on an object already
closed, which Swift's reference counting never meets. A request with a `SignUpTarget` (homeserver and invite code) starts a
sign-up, the crate's `FlowKind.Signup`; without one it is a sign-in. The app's own types that carry the code print as redacted; that generated one does not, and exists only as the argument of the call. A migration's report and progress become typed Kotlin values (`SocialMigration.kt`), without the
crate's message, which can hold a path. `MigrationProgressRelay` swallows whatever the progress callback throws,
because an exception that reached the bindings would abort the process.

A session that arrives for a *cancelled coroutine* is closed, not revoked. To end an attempt, call `GrantFlow.cancel` and
let `approve` return, so that a session which slips past can still be revoked.

**`SessionHolder`** (`app.pubky.session`) owns the one live session, with iOS's login epoch. Every authenticated call runs
through `perform(login) { session -> … }`, always pinned to a `SessionLogin` (iOS lets a caller leave the epoch out). It
throws `NotSignedInException` once that login has ended. `AuthRejected` for the current login drops the session; no other
failure does, and a late one of an earlier login is ignored.

Tests: `GrantExceptionTest`, `ListAllPagesTest`, `SocialMigrationTest` and `SessionHolderTest` (JVM). `RustGrantClientTest`
(`rust-adapter/src/androidTest/`) compares capabilities through the real library, reads its transform revision, and
checks that a crate that is not initialised answers `Network`; it makes no flow or session, as that needs a network.

## Wallet hand-off

`app.pubky.auth` is M3's boundary with the wallets, built from
[`../docs/android-wallet-contracts.md`](../docs/android-wallet-contracts.md). Only the
[account engine](#account-engine) calls `WalletOpener` and reads callbacks. The
[real account](#real-account) opens the real wallets; the debug build's [scripted account](#scripted-account-debug) stands in for them.

**Opening a wallet.** `WalletOpener.open(signer, link)` sends the SDK's `pubkyauth://` link, unchanged, to one package. For
Ring that is `app.pubkyring` if installed, otherwise `to.pubky.ring`; for Bitkit, `to.bitkit`.

| Outcome | When |
|---------|------|
| `OPENED` | Android started the wallet. It says nothing about approval. |
| `NOT_INSTALLED` | None of the signer's packages is installed. `openPlayPage(signer)` opens its Google Play page (`to.pubky.ring` or `to.bitkit`) in the Play Store, otherwise in a browser, and returns false when the device has neither. |
| `CANNOT_SIGN_IN` | Bitkit is installed with no handler for this link: no pubky, Paykit off, or a key it does not hold. |
| `NOT_AVAILABLE` | The start failed after the checks passed, or an installed Ring has no handler. Ring always declares one, so that Ring is disabled or broken, and "use Ring instead" would be the wrong advice. There is no fallback from a broken `app.pubkyring` to `to.pubky.ring`. |

The link holds a secret. It is in no outcome, exception, log line or saved state of this package.

**Callback links.** `AuthCallbackLinks.link` builds `<scheme>://auth/<success|cancel|error>?attempt=<uuid>`.
`authCallbackScheme` in `app/build.gradle.kts` sets the manifest's filter and the value Kotlin uses in one call per build
type. The minified build has a scheme of its own because it installs beside the other two, and a shared scheme would
make Android ask which app to open.

`AuthCallback.parse` takes exactly that form, plus Ring's `errorCode` and `errorMessage` on an error. It is stricter than
iOS, which ignores case, a trailing slash, and unknown or repeated parameters: Ring v2.1 sends none of those. The
message is dropped, and an unknown code becomes `UNKNOWN` without its text. A link over 8,192 UTF-16 code units is not read. That is this
app's own limit: Ring puts none on its message, so an error with a longer one is lost. That costs navigation only: the
sign-in then ends by the user's own cancel or its deadline.

**Receiving one.** `MainActivity` is `singleTask`, so a callback reaches the running instance through `onNewIntent`. A
callback that starts the app is read in `onCreate`; an activity recreated from saved state or relaunched from Recents
does not read its old intent again. Any app or web page can send a callback, so whoever collects them must ignore every
attempt but the one waiting, and may only navigate or cancel: the relay's approval alone signs in.

`AppContainer.authCallbacks` (`AuthCallbackInbox`) keeps callbacks in memory and delivers each it kept once. What it keeps
depends on what the engine last told it (`setPending`):

| Told | Kept |
|------|------|
| Nothing yet: the launch is still deciding, or no engine runs (the debug build's feed without an account) | The first eight different callbacks; none is delivered until the engine decides. The first, because the one that started the app is Ring's. |
| A pending attempt | Only that attempt's, so another app's flood cannot push out Ring's cancel. |
| No pending attempt | One: they are all stale and mean the same. |

What is left: a flood that began before Ring's callback, while the launch is undecided, can still keep it out. That
costs navigation only, as above.

`singleTask` also closes anything opened on top of `MainActivity` in its own task when the app is started again, from the
launcher or by a callback. A post's web link (`ExternalLinks.kt`) opens the browser with
`FLAG_ACTIVITY_NEW_TASK`, in a task of its own, so starting Pubky again does not close it. The system's pickers, for pictures and
files, and the share sheet are opened without that flag, so one that stays in this app's task is closed that way. A later browser
tab in this task has to allow for it too.

Tests: the wallet choice and every outcome on the JVM (`src/test/`), and the parser with the debug scheme
(`src/testDebug/`); the merged manifest, the package manager and delivery to the activity on an emulator
(`src/androidTestDebug/`, debug only).

## Account engine

`AccountEngine` (`app.pubky.account`) joins the stores, the wallet hand-off, the grant client and the session holder: iOS's
`AppSessionModel` and `PubkyAuthService`. Its reference is `../docs/architecture.md` ("Sign-in: the grant flow", "Session
restore", "Grant sessions"). `AccountGraph` constructs it for the [real account](#real-account), and the debug build for a
[scripted](#scripted-account-debug) one too. The benchmark build has none: its application starts no account, so R8 removes the engine.

`AccountGraph` joins it to everything it needs, and to the [viewer preferences](#viewer-preferences) and the [drafts](#drafts) as its `AccountData`.
`AccountGraph.on` is the real one: `RustGrantClient`, the encrypted stores, the wallets on the device, the container's
callback inbox and every record in its own place. It is in `src/main/` for the other builds to use later, and apart from
`AppContainer` because every build has that one: the check for the relay's address (see [Build types](#build-types)) would
fail.

A screen draws `state` (`AccountState`, typed cases with no copy, link or secret) and calls `start`, `retryRestore`,
`signIn`, `signUp`, `cancelSignIn`, `dismissNotice`, `onForeground` and `signOut`. Each returns at once and does nothing in a state it does not apply
to. The engine must be given a scope on the main thread, one per process.

- **Sign-in.** One at a time. The record is saved before the wallet opens, and a failed save fails the attempt. Only
  `GrantFlow.approve` signs in; a callback only moves or ends the attempt it names. The approval's capabilities are
  checked, its session saved, then taken through the [migration gate](#migration-gate), then installed, then its
  [profile checked](#profile-check). A cancel wins until the save begins. A session that arrives after its attempt ended
  is revoked and never saved.
- **Sign-up.** The same attempt with an invite code in its link, for either wallet, and with every rule here. Its record holds the
  code's SHA-256, and it is picked up again only while that very code is still [saved](#signing-up): a code that cannot be read for now is
  `RestoreFailed(PENDING_SIGN_IN_UNAVAILABLE)`. The saved code is removed right before `SignedIn` or `ProfileMissing`, whatever
  sign-in led there, and at no other time here.
- **The end of an attempt.** No approval counts from that moment, but the state says signed out only after the deletion of
  its record was attempted, as on iOS: an app killed in between must not resume what the user was told had ended. Until
  then actions and callbacks do nothing. A deletion that fails does not hold it up.
- **Deadline.** Five minutes on `elapsedRealtime`, which counts sleep. Android's `delay` may not, so the return to the app
  and an arriving approval check the clock too: an approval past the deadline is revoked even if the timer has not fired.
- **Launch.** The session's record first, then a pending sign-in's:

  | Session read | Then |
  |--------------|------|
  | `Supported` | Restore it. Refused, another pubky's or too few capabilities: the record goes, signed out. Any other failure keeps it: `RestoreFailed`. |
  | `Absent` | Read the pending sign-in. |
  | `Unsupported`, `Undecryptable` | `UnusableSession`: kept until an explicit sign-out. |
  | `Unavailable` | `RestoreFailed(SESSION_STORE_UNAVAILABLE)`: nothing deleted, retry or sign out. |

  | Pending read | Then |
  |--------------|------|
  | `Found` | Under three minutes old and for this environment: the same attempt, until three minutes after it began. Otherwise, or when the crate refuses the saved flow, deleted. |
  | `Found`, and restoring the flow fails with `Network` | As `Unavailable`: the crate has not looked at the saved flow yet. A retry after the three minutes deletes it. |
  | `Absent` | Signed out. |
  | `Undecryptable` | Deleted, signed out. |
  | `Unavailable` | `RestoreFailed(PENDING_SIGN_IN_UNAVAILABLE)`: nothing deleted, and callbacks go on waiting. |

  The record's age is by the wall clock, as on iOS: a clock set back while the app is dead can lengthen the three minutes,
  and a record from the future is deleted.

- **Migration gate.** Every saved session, from a sign-in or a restore, goes through the social v1 gate (next section)
  before anything else can use it. It enters the `SessionHolder` only once the gate has passed, and it is the same
  object. While the gate has nothing to show the state stays `Restoring`; then it is `Migrating`, which carries the
  stage the screen draws. A gate that could not check a restore keeps the record:
  `RestoreFailed(MIGRATION_NOT_CHECKED)`. A refused session is cleared and revoked, and the account's data stays.
  Wallet callbacks change nothing meanwhile. Once it has passed, a secret that changed is saved again *before* the
  session is installed, where iOS installs first: installed, it could be refused or signed out of while this writes, and
  the write would bring a deleted record back. It does so after a sign-in too, iOS only after a restore.
- **Sign-out.** The holder and the state first, then the migration's records, the profile marks and the notifications' read marks, both other records and
  the rest of the account's data (`AccountData.removeAll`, which nothing else calls: the viewer preferences' copies, the [drafts](#drafts), the files [picked](#attachments) for them, and the real feed's cache and pictures),
  then the revocation, which nothing waits for. A new sign-in waits for deletions still running, so none can take its
  record. As on iOS, `signOut` does nothing in `Starting`, `WaitingForWallet` (which has `cancelSignIn`) and `Restoring`, nor in
  `Migrating`, which has `signOutFromMigration`. The migration's records go first, as on iOS, so an app killed later in
  a sign-out has no agreement left and the account is asked again. A kill before that first deletion has finished, as on
  iOS, or a deletion that fails, can leave the agreement and the session, and the next launch then goes on with the
  update. An explicit sign-out from `RestoreFailed` shows signed out before the pending record is deleted, so if the app
  is killed in between, or the deletion fails, the next launch can resume that still-valid sign-in. If `AccountData`
  throws, which it must not, the sign-out still finishes, but nothing reports it and account data may be left behind.

### Profile check

Once the gate has passed and the session is in the holder, iOS's `becomeAuthenticated`:

1. `AccountData.activate(pubky)`: what is kept for another account goes. [`ViewerPreferences`](#viewer-preferences)
   and the [real account's](#real-account) `AccountFeed` implement it. If it throws, which it must not, the account is not let in (`RestoreFailed(PROFILE_NOT_CHECKED)`).
2. An account with a mark in `ProfileMarkStore` is signed in without a request. The mark is an empty file per pubky in
   `noBackupFilesDir/profile-exists/`. An explicit sign-out removes every mark, a refused grant none, and one that cannot be
   kept costs a read.
3. Otherwise `/pub/social/v1/profile.json` is read (`ProfileReader`, over `PublicReads`), and the body is not looked at:

| Answer | Then |
|--------|------|
| The file is there | Marked, `SignedIn`. |
| 404 | `ProfileMissing(login)`: retry looks again, sign-out leaves, and `finishOnboarding` marks the account and signs it in, without another read. |
| Anything else | `RestoreFailed(PROFILE_NOT_CHECKED)`. |
| None within 12 s | `RestoreFailed(PROFILE_CHECK_TIMED_OUT)`. The read goes on. |

The state is `Restoring` meanwhile. The 12 s are coroutine time, which can stand still while the device sleeps: the user
then waits longer, and nothing else depends on it.

The read cannot be cancelled, so there is one per login: a retry waits for the one still out, a late answer waits for the
next retry, and a failed one is dropped. It belongs to the engine's `Account`, which exists only from the moment the gate
has passed until the login ends. So `ProfileMissing` cannot come before the gate, and an answer for an ended login or another
account changes nothing and leaves no mark. A retry uses the session that is held; unlike iOS it does not read the session's
record again first. A refused grant ends the login in all of these states, as `sessionRejected` does.

Tests (`src/test/`): `AccountEngineTest` covers sign-in, restore and sign-out with their failures,
cancels, deadlines and late approvals against slow steps, and relaunches after a simulated process death. It uses the
in-memory stores, a fake grant client and virtual time, and runs twice: with resumptions queued, and run in place as
`Dispatchers.Main.immediate` does.
`AccountEngineProfileTest` covers the profile check the same way: every answer, the deadline, the shared read, late answers,
refusals, the mark, sign-out, process death and the end of an onboarding. `AuthCallbackInboxTest` covers the filter. They make no request:
[the testnet run](#the-account-against-a-testnet) has the engine against a homeserver. Nothing here has met a real wallet.

## Signing up

`app.pubky.signup` is iOS's Fair Access (`PubkyApp/Signup/`; `../docs/architecture.md`, "Sign-up and onboarding"): a phone number, the
code texted to it, and the invite code Homegate hands out for it, which a wallet then makes a pubky with. The [real account](#real-account) has it, **where "Send Code" texts a real phone**, and the debug
build's [scripted account](#scripted-account-debug).

- **`Signup`** is `FairAccessModel` with the part of `RootView` that keeps it. One per process beside the engine, so a rotation finds
  a request in flight, and every action changes the state before it suspends, so a second tap finds the first one's. Its state holds
  the number and the SMS code, prints as redacted and is never put in saved state; the invite code is not in it. The SMS code is forgotten
  once it was accepted. It closes once the engine says
  `SignedIn` or `ProfileMissing`. When a sign-up is picked up after a process death it opens itself at the last step, so that an
  attempt which then fails finds the code offered again.
- **`HomegateService`** makes one request per call. A send may text the phone again and a check uses up one of five tries, so
  neither is ever repeated: `OkHttpHomegateTransport` also turns off everything with which OkHttp would do it unasked (its retry after a
  lost connection, redirects, and, with a body that can be written only once, its answers to a 408, a 421 and a 503). Only the availability check
  is asked again, after 1, 2 and 4 s. What an error says is not read, shown or logged. No cookies.
- **`PhoneNumberRules`** is iOS's rule over Google's libphonenumber.
- **`PendingInviteStore`** keeps the one unused code: from the valid check until a session starts, for at most seven days, and only for
  the configured homeserver. It is a file and a Keystore key of its own beside the session's ([Session storage](#session-storage)),
  encrypted and out of every backup, where iOS has it unencrypted in `UserDefaults`. A sign-out leaves it, as on iOS. A code that cannot be read
  right now is kept, and the phone step opens; one that never can be read counts as none. One that
  could not be saved is offered all the same, and every "Continue" writes it first: until that works no wallet opens, and the notice is the one of
  a sign-in that failed to start. When the removal of a spent code fails and the user signs out at once, it is offered once more;
  the next start with a session removes it, and so does Back on the last step.

The screens (`SignupScreen.kt`, `JoinStep.kt`, copy in `strings_signup.xml`) are iOS's `FairAccessView` and `JoinView`: Selection, Phone,
Code and the last step, one `Signup` state for all. `AccountRoot` shows them in place of the sign-in screen while that state is not null.

- **System back** is the step's own Back on Selection and Phone. Code has none, as on iOS, and the last step's gives up the invite code, so
  there back leaves the app and everything waits.
- **The SMS code** is one field drawn as six boxes, so it can be typed or pasted, and it says it is a one-time code (`ContentType.SmsOtpCode`):
  the keyboard or the autofill service offers the one just received, where it can. No permission and no SMS API.
- What is typed is kept in the process and never saved with the activity: a rotation keeps it, a process death does not.
- **The last step** offers both wallets, and its notices are the sign-in screen's. Bitkit has two texts of its own: that it does not
  come back by itself, beside its button and again while waiting, and, where it cannot take the request, that Ring can. A cancel says nothing, as on iOS: "No changes were made" could
  be wrong by then. A new account has no profile, so it goes on to the [onboarding](#onboarding).

Tests, all against scripted answers or a server in the test's own process. The screens: `SignupScreenTest` (`src/androidTest/`: every step and
message, back, 320 dp at twice the text size) and `SignupJourneyTest` (`src/androidTestDebug/`: the whole way with each wallet, each refusal,
rotation and process death in every step). The rules (`src/test/`): `HomegateServiceTest`, `OkHttpHomegateTransportTest`
(what really leaves the device when an answer goes wrong), `PhoneNumberRulesTest`, `PendingInviteStoreTest`, `SignupTest`, and
`AccountEngineSignUpTest` (each wallet's link, and what keeps and what spends the code). **No test and no CI job may call the real
Homegate: it would text somebody.**

## Onboarding

`app.pubky.onboarding` is iOS's (`PubkyApp/Onboarding/`; `../docs/architecture.md`, "Sign-up and onboarding"): an account without a
`profile.json` creates one, picks up to five tags of interest, follows suggested people and lands on Home, where it is welcomed.

- **`Onboarding`** is `OnboardingModel`: the three steps, all in one object, so Back and Continue find each as it was left. There is one per login,
  made by [`AccountFeed`](#real-account) at `ProfileMissing` with that login's one `Feed`, whose reader, overlays and follows it uses. The feed is
  published when the onboarding has finished and the preferences are known. So nothing is handed over: the profile as saved, and the follows
  Nexus does not have yet, are the feed's already. `Feed.arrival` holds the rest of iOS's `SessionCarryOver`: All in place of My network
  when nobody was followed, and the welcome. A sign-out, a refused grant and another login end it with the feed: nothing more is written, shown or told.
- **The profile** is the [Edit profile](#edit-profile) form, begun with a random name (`EditProfileModel.Start.Create`). Its first save
  goes through `ProfileWriteService.create`, which looks first and **never writes over a profile**:

  | On the homeserver | Then |
  |---|---|
  | Nothing (404) | One PUT, and Nexus is asked to index the pubky, whatever comes of that |
  | What an earlier try sent, whose answer was lost | It is the account's own: updated if the form has changed since, else done |
  | Any other profile | Nothing is written. The form shows that one, says so, and goes on as an edit of it |
  | One that cannot be read, or no answer | Nothing is written: "Could not refresh profile", and the form keeps what was typed |

  A picked avatar goes up before; when that fails no profile is written, and the next try sends the same file. From then on the step is a revisit: "Continue" saves what
  differs, as Edit profile does, or only goes on when nothing does, and Back leads to the interests.
- **The interests** (`InterestsModel`) are the month's 21 most used tags less Nexus's reserved labels, and the user's own, by the composer's tag
  rules. They are written nowhere. A failure is asked again when the step is next shown.
- **The suggestions** (`SuggestionsModel`) are up to ten people: Nexus's starter pack for the interests in the order they were picked, or the most
  active people without any. The viewer, and whom they follow already, are left out. "Follow all" goes one by one and ends in one summary, and a refusal is only counted.
  Back and Finish wait for the load, for "Follow all" and for every single follow: what Home opens with goes by them.
- **The screens** (`OnboardingScreen`) are iOS's, each named for TalkBack, under the sign-up's logo and title. The profile's is Edit profile's form with
  "Back" and "Continue" in the place of its own buttons. System back is the step's Back; where there is none, before there is a profile, it leaves the app, and while a step waits
  it does nothing. `FeedShell` shows them in the place of the shell, which has the feed's pictures and [protections](#moderation-and-mutes) too: a flagged avatar is blurred.
  Notices lie over the top, a failed follow before the others, for five seconds or, a confirmation, four, or as long as an accessibility service asks for.
- **The welcome** (`WelcomeSheet`) is a sheet over Home with the profile as it was saved. Whatever closes it does so for good; it survives a rotation and not a process death.
- **After a process death** `OnboardingSnapshot`, which `AccountShell` keeps in the activity's saved state, brings back the step, what was typed and picked, and whom
  the user followed. It counts for the same account, only while its saved session goes on, and an app
  that is opened anew has none: it goes where the profile check sends it, to the profile's step or Home. An account that got its profile in between goes on over that profile, read from the homeserver.
  What was typed is put over it only if it is known to be the onboarding's own; else it may be another client's and is shown as it is.
  Until that profile was read the onboarding waits at the profile's step, which loads or offers a retry, so Home does not open before. A second process death
  meanwhile changes nothing: the next snapshot says what the last one did.
  When more than 10,000 characters were typed into the profile, none of them is kept: Android ends an app whose saved state is too large.
- **Nexus** is asked to index the pubky again when the onboarding goes on after a process death and whenever the viewer's own profile is not found
  (`ProfileViewModel`), since the app may have been killed before the first request.

Where it departs from iOS: iOS creates the profile without looking, so one that another client wrote since the check would be lost; hence also "This pubky already has a
profile. Yours was not saved.", which iOS has no case for. A client that writes between the look and the PUT is still overwritten: the homeserver
has no conditional PUT. iOS starts over after its process was killed, and asks for the index again at each session's start, where Android waits for a
404. iOS draws flagged avatars unblurred here. After Finish the restoring screen shows until the account's preferences are known, which iOS does not wait for. A picked avatar does not survive a process death, as no [attachment](#attachments) does. There is no sign-out in the onboarding, as on iOS and web.

Tests (`src/test/`): `CreateProfileTest` (the table above), `OnboardingTest` (steps, revisits, Finish, resuming), `InterestsModelTest`, `SuggestionsModelTest`, and
`OnboardingAccountTest` (over the engine and `AccountFeed`: one profile also after relaunches, process death at each step, and a login that ends in the middle of each). They ask
a fake Nexus and a fake homeserver. [The testnet run](#the-account-against-a-testnet) has a real homeserver and a simulated Nexus: the profile's first save, also with its answer lost
or another client's profile there, a follow, Finish and the next start. The screens, over the [scripted account](#scripted-account-debug) and CI's emulator: `OnboardingJourneyTest` (`src/androidTestDebug/`: the whole way, each failure
and its retry, rotation and process death in every step) and `OnboardingScreenTest` (320 dp at twice the text size with the keyboard open).

## Account screens

`AccountRoute` (`app.pubky.account`) draws an engine's state and is iOS's `RootView`; `AccountRoot` under it takes the state
and the actions, so a test needs no engine. One screen per state:

| State | Screen |
|-------|--------|
| `SignedOut`, `Starting` | `SignInScreen`: both wallets' buttons ("Preparing…" and disabled while starting), "New here?", a notice, the footer. The [sign-up](#signing-up) while it is open |
| `WaitingForWallet` | "Waiting for" the wallet, then "Finishing sign-in…"; Cancel |
| `Launching`, `Restoring` | "Restoring your session…" |
| `RestoreFailed` | Why, Retry and Sign Out. For a sign-in that could not be picked up there is no session: it says so, and the second button reads "Start over" |
| `UnusableSession` | Why, and Sign Out |
| `Migrating` | [`MigrationScreen`](#migration-gate) |
| `ProfileMissing` | The [onboarding](#onboarding), which waits for no preferences |
| `SignedIn` | The app's shell, once the account's own [preferences](#viewer-preferences) are `Known`. Until then "Restoring your session…"; when they are `Unavailable`, a screen that says so, with Retry and Sign Out |

- Every notice and failure has fixed copy, chosen by an exhaustive `when` (`SignInNoticeCopy.kt`, `StatusScreen.kt`) from
  `strings_account.xml`; it is iOS's where iOS has any. Nothing a wallet or a callback sent is shown. A missing wallet's
  notice links to its Google Play page.
- All but the sign-in and migration screens are one `StatusScreen` that changes its texts in place. For TalkBack, titles are
  headings, each screen is a named pane, and a changed text or notice is a polite live region, which moves no focus. The
  sign-in buttons stay the same nodes while a notice appears and while a sign-in starts.
- **System back** is not taken on these screens: it leaves the app. On the waiting screen too, where the sign-in goes on in
  the process and only Cancel ends it: taking back would either cancel by accident or do nothing. Migration takes it.
- When the app comes back after it was off screen, `AccountRoute` tells the engine (`onForeground`) and has the preferences read
  again. A rotation is no return: the engine would take it for one from Ring.
- `statusOf` alone decides whether the shell may show. A read after a return never takes it away: known preferences stay
  known.
- The footer's pages open in the browser, where iOS shows the legal ones in an in-app browser.

Tests: `AccountCopyTest` (every notice, failure and state to its copy), `AccountRootTest` (`src/androidTest/`: every state
and action, headings and live regions, focus, back, twice the font size on a small display), and `AccountJourneyTest`
(`src/androidTestDebug/`: whole journeys over the scripted account).

### Scripted account (debug)

The debug build opens these screens only when a launch asks for them:

```sh
adb shell am start -S -n app.pubky.mobile.debug/app.pubky.MainActivity --es pubky.account signIn
```

It is the real engine, records and Keystore encryption over `ScriptedAccount` (`src/debug/`), which stands in for the
relay, the homeserver, the wallets, Homegate and the profile read. It makes no request and opens no wallet or store. Its records are in
`noBackupFilesDir/account-synthetic/` with Keystore keys of their own, never the [real account's](#real-account), and a
fresh launch starts them anew; after a process death the activity goes on from them. Signed in, it shows the synthetic feed. With an
ordinary script that shell has no control to sign out. A script without a profile has a feed and a homeserver of its own instead (`ScriptedNexus`, `ScriptedHomeserver`): what its
onboarding and then its shell write is there until the next fresh launch, and its Profile tab signs out. Without the extra the build starts in the feed and constructs no engine, unless the real account is in
use; an unknown name shows the feed too, with a warning in the log that lists the names.

| Script | Plays |
|--------|-------|
| `signIn` | Signed out; either wallet approves after 3 s |
| `starting` | A sign-in that stays at "Preparing…" |
| `notStarted` | The first sign-in fails to start; the next works |
| `waiting` | The wallet never answers |
| `cancelled`, `declined` | Ring comes back with a cancel or an error (Bitkit never comes back) |
| `noWallet`, `walletBroken` | Neither wallet is installed, or neither opens |
| `bitkitCannotSignIn` | Bitkit takes no request; Ring works |
| `permissionsMissing` | The approval lacks permissions |
| `signedIn`, `restoring` | A saved session that restores, or never finishes |
| `offline`, `notChecked`, `storeUnavailable`, `signInUnavailable` | A restore that fails once in that way |
| `otherVersion`, `keyLost` | A saved session that can never be used |
| `migration`, `migrationNotChecked` | An account to migrate, or one whose check fails once |
| `noProfile` | A new pubky without a profile: the onboarding, then Home |
| `noProfileWriteFails`, `noProfileInterestsFail`, `noProfileSuggestionsFail`, `noProfileFollowFails` | The same, where the first write of the profile, request for popular tags, request for people, or follow fails; the next works |
| `profileNotChecked`, `profileLate` | A profile unreadable once, or slower than the 12 s |
| `signUp` | As `signIn`, for a sign-up: the account has no profile and goes on to the onboarding |
| `signUpGeoblocked`, `signUpUnavailable` | "New here?" where no code can be sent |
| `signUpNumberRefused`, `signUpTooMany`, `signUpSendFails`, `signUpOffline` | The first "Send Code" fails in that way; the next works |

"New here?" works in every script that starts signed out. It takes any valid number, texts nobody, and `123456` is the right code. Ring makes a new
pubky (`NEW_PUBKY`), and so does Bitkit in `signUp`; in the other scripts Bitkit approves with the one it has (`EXISTING_PUBKY`), also after a process death. Of the scripts
that start signed out every one but `signUp` has a profile for either.

`ScriptedAccountTest` (`src/testDebug/`) plays every script on virtual time.

### Real account

`RealAccount` (`app.pubky.account`) is what the app is for: the account graph, the feed over production's Nexus with its cache and pictures, what writes to
the user's homeserver, and the support desk. The release and minified builds show it and nothing else: `PubkyApplication` starts it with the
process's first activity and keeps it, so a later activity finds the same engine, and there is one graph and one `NexusCache` per process. They
read no launch extra.

The debug build starts the same one, when a launch asks for it:

```sh
ACTIVITY=app.pubky.mobile.debug/app.pubky.MainActivity
adb shell am start -S -n $ACTIVITY --es pubky.account real          # the real account
adb shell am start -S -n $ACTIVITY --es pubky.account feed          # back to the synthetic feed
# The real account, signed out first. Only through this activity, which only adb can start:
adb shell am start -S -n app.pubky.mobile.debug/app.pubky.debug.AdbActivity --es pubky.account realSignOut
```

**The debug build remembers it** on disk (`noBackupFilesDir/debug-real-account`), because Ring's callback can start the app
after its process was killed and brings no extra. While it is, every launch without the extra opens the real account: a
callback, the launcher icon, a plain `am start`. An extra for the [synthetic feed](#synthetic-feed-debug) (any `pubky.synthetic.*`) without `pubky.account` asks
for that feed, as `feed` does, so what is meant for scripted writes is never published; with both, `pubky.account` decides. A launch that asks for anything else (`feed`, a script, an unknown name)
forgets it and leaves its records alone, so `real` finds the session again. The extra is read when the activity starts fresh,
so stop the app first (`-S`).

- **What it does.** The whole of the sign-in, the restore, the migration (which writes to the homeserver, and only once the user
  has agreed on its screen, or when the account has nothing to migrate and is marked so), the profile check the [onboarding](#onboarding) of an account that has no profile, which writes one and the follows, and the
  preferences, which writes a settings file if the account has none. **Use a test pubky.** Then Home and everything opened from it read the real Nexus and its CDN as that pubky, under its own
  mutes and settings. These reads are public and carry no session. Nothing is asked of Nexus before the preferences are known, and
  nothing here is shared with the synthetic feed: not its viewer, its policy, its directories, its drafts or its scripted writes.
- **"New here?"** asks the real Homegate, and "Send Code" **texts a real phone**. Never from a test, a CI job or an agent.
- **What it writes.** The "+", the pills, the reply bar and the "More" menu are Home's and the threads' as over the synthetic feed, and **what is posted, edited
  or deleted is so on the account's homeserver, for everyone to see**. `AccountGraph.composers` makes them, one for each login and for its feed, which is there only
  once the migration gate, the profile check and the preferences have let the account in. Every write goes through the login's
  `SessionHolder` as that login, so nothing is sent after it ended, nor by the next login of the same pubky for the one before. A grant that is
  refused during a publish ends the login as any refusal does: the sign-in screen, as on iOS. The [draft](#drafts) last saved stays for the
  same account; what was typed since is lost with the composer, as on iOS.
- **One feed per login** (`AccountFeed`, `app.pubky.account`). The cache, its repository and the pictures are one each per process
  (`RealAccount`), whatever becomes of the account, the engine or the activity. Each login gets a `NexusReader` and
  `Protections` of its own, the same pubky signing in again too. When a login ends, however it does, its reader is closed and the cache's epoch
  moves on, so a late answer of Nexus is neither shown nor stored. (A picture still loading after a refused grant may be kept: pictures are
  public, are found by their address alone, and stay for the same account anyway.)
- **What stays on the device** follows iOS's rule for its Nexus cache, here for the pictures too. An explicit sign-out removes the cached feed, the [saved feeds](#saved-feeds) and the pictures. A refused
  grant keeps them for the same account. Another account's sign-in removes them before it is let in. iOS never removes its pictures,
  neither at sign-out nor for another account. Removing pictures from the disk is best effort: files that cannot be deleted keep nobody
  from signing out or in, and that removal is not repeated.
- **The screens go with the login** (`AccountShell`). Their state holders, back stacks and scroll positions, an open picture, the filter
  drawer and "Leave Pubky?" are gone when it ends, and the next login starts at Home. Within a login they survive a rotation. After a process
  death from which the saved session is restored, the back stacks, the positions and an open filter drawer come back; an open picture and
  "Leave Pubky?" are closed.
- **The filter All** sends no `kind`, as iOS does, and hides nothing Nexus answers with. The web app takes collections out of every list but
  Collections, which suggests that Nexus lists them under All; the cards can show them. Not checked against the real Nexus.
- **Signing out** is a button on the viewer's own profile, as on iOS: `AccountEngine.signOut`, at once and without a question. Only this account's shell has it
  (`AccountShell`); over the synthetic feed nobody is signed in.
- **`realSignOut`**, in the debug build, signs out from a computer, also where there is no profile to open. It waits until the restore has ended, since the engine
  takes no sign-out before, then calls `AccountEngine.signOut` (or `signOutFromMigration` while an account is being
  migrated). Offline it therefore waits for the restore to fail, and
  as long as a restore that hangs does. Any app can start `MainActivity`, so there the name means nothing and shows the feed, as
  an unknown one; `AdbActivity`, an alias in the debug manifest, needs a permission that the adb shell has and ordinary apps
  cannot get. Without a session it does nothing; a sign-in that still waits
  for its wallet is ended by its own Cancel. It happens once: a rotation or a return from Recents does not repeat it.
- **One engine per process**, built by the process's first activity, in the debug build by the first launch that shows the real account, and kept, there also while a later launch in
  that process shows something else.

Tests: `AccountGraphTest` (`src/test/`: withholding, retry, the reads on a return, account switch, sign-out, a grant refused during
the read), `AccountFeedTest` (`src/test/`, a scripted Nexus: no request before the preferences are known, the saved copy, sign-out, the
same pubky again, a refused grant, another account, late answers; and writing: nothing before the account is let in, nothing after its login, the
draft at each kind of ending), `AccountFeedJourneyTest` (`src/androidTestDebug/`, the synthetic Nexus:
what is open closes with the login, and what survives a recreation), `PreferencesPolicyTest`, `RealAccountTest` in `src/testDebug/` (what is remembered, `realSignOut`, and records kept
apart) and `RealAccountTest` in `src/androidTestDebug/` (the real graph up to the sign-in screen, and a callback without the
extra). They make no request. The instrumented ones delete the real account's records on the device they run on.

**Manual checks, on an emulator with real wallets. None has been run.** Record each in
[`../docs/acceptance-android.md`](../docs/acceptance-android.md). The wallets' limits on an emulator are in
[`../docs/android-wallet-contracts.md`](../docs/android-wallet-contracts.md), "Not verified". Start each with the `real` command
above; "killed" means `adb shell am kill app.pubky.mobile.debug` while the app is in the background, which keeps its task,
where `force-stop` and `-S` do not.

| Check | Steps | Expected | Run |
|-------|-------|----------|-----|
| Sign-in with Ring | Sign in with Pubky Ring, approve | Ring returns to the app by itself; "Finishing sign-in…", then Home with real posts | not run |
| Sign-in with Bitkit | Sign in with Bitkit, approve, switch back by hand | "Waiting for Bitkit" stays until the approval has arrived, without "Finishing sign-in…"; then Home with real posts | not run |
| Killed while Ring is in front | Start with Ring, kill the app, approve within 3 minutes | The callback starts the app in the real account, not in the feed, and the sign-in finishes | not run |
| Killed while Bitkit is in front | The same with Bitkit; open the app from the launcher icon | The real account, not the feed. A resumed sign-in does not know its wallet, so here it is "Finishing sign-in…" until the approval has arrived, then Home | not run |
| Cancel | Start with Ring, come back by hand, Cancel. Again, cancelling in Ring | "Sign-in cancelled" both times; an approval given afterwards signs nobody in | not run |
| Decline | Make Ring's approval fail | "Pubky Ring couldn't complete the sign-in" | not run |
| Restore | Signed in, launch with `-S` and no extra | Home, without a wallet | not run |
| Offline restore and retry | Signed in, `adb shell cmd connectivity airplane-mode enable`, launch; then `disable`, Retry | "Couldn't restore your session", then Home | not run |
| Reading offline | Signed in and online: scroll Home, open a post with replies and a profile, wait for their pictures. `airplane-mode enable`, open the same again, then a post not opened before | Home, the post, its replies, the profile and the pictures show; the other post shows without its replies, which say why | not run |
| Process death offline | As above, then kill the app in the background and return to it, still offline | "Couldn't restore your session"; after `disable` and Retry, the screen and place from before, from the cache | not run |
| Reconnect | Home open offline, pull; `disable`, wait a minute; pull again | The first pull says why it failed and keeps the posts; nothing changes by itself; the second brings new posts and the line goes | not run |
| Preferences withheld | Signed in for the first time, go offline while "Restoring your session…" shows after the approval | "Couldn't load your settings" or a failed restore, never Home; Retry online shows Home | not run |
| Return to the front | On Home, change the blur setting on web, leave and return | Home stays, also offline, and follows the setting once online | not run |
| Real reading | Page Home well past the first page; open a post, its replies, a profile and each tab, a picture, an article | Real posts, people and pictures; paging goes on; back returns to the same place | not run |
| Mutes | Mute an author on web who is in Home, leave and return | Their posts are gone from Home and from their profile's lists; the profile itself and a post's own screen still open, as on iOS | not run |
| Moderation | Find a moderated post, with the blur setting on and then off on web | Covered until tapped; with the setting off it shows at once | not run |
| Filter All | Content All, then Collections | Whether All lists collections, and that their cards are whole | not run |
| Leave Pubky? | Tap a web link in a post and Cancel, then Open. Turn "Show confirmation before redirecting" off on web, return, tap again | The whole address is shown; Cancel stays, Open opens the browser. With the setting off the browser opens at once | not run |
| Saved copy | Signed in, mute someone on web, launch with `-S` on a slow network | Home at once from the saved copy; the muted author's posts leave when the homeserver has answered | not run |
| Another account | Sign out, sign in with another test pubky | Home of the second one, nothing open, nothing of the first | not run |
| Post | "+", write, add a tag, Post | "Post published"; on top of Home at once and once after a refresh a minute later; on web with its tag | not run |
| Reply | The reply pill of a post, then the reply bar on its screen | Each once in the thread and counted once, also after a refresh a minute later; on web under the same post | not run |
| Repost and quote | The repost pill, Repost without words; again with words | "Reposted", then a post of its own over the original; the original counts both; the same on web | not run |
| Edit | "More", "Edit post" on one of these, change the text, Edit | "Post updated"; the new text in Home, on its screen and in the profile, and on web | not run |
| Delete | "More", "Delete post": a post nobody answered, then one with a reply, from its own screen | The first is gone; the second's screen closes and it stays as a placeholder; the same on web a minute later | not run |
| Post a photo | "+", "Add image", "Photo Library", choose a photo taken with location on, Post without text | The photo in the row, then "Post published" and the photo on top of Home at once and once after a refresh a minute later; on web too, and the file downloaded there names neither place nor camera | not run |
| Post a file | "Add image", "Choose File", choose a PDF and an MP4 with a sentence, Post | Both named in the row; the MP4 plays in Home at once and a minute later; on web the MP4 plays and the PDF downloads | not run |
| Retry a photo offline | Choose a photo, `airplane-mode enable`, Post; `disable`, Post again | The failure line with the photo still in the row, then one post with one photo | not run |
| Article | "+", write a body with a #hashtag, "Add article"; a title; in Header a photo taken with location on; look at Preview; Publish Article | "Post published"; the article with its cover on top of Home and on its own screen at once and once after a refresh a minute later; on web with title, body, cover and tag, and the cover downloaded there names neither place nor camera | not run |
| Edit an article | "More", "Edit post" on it, change title and body, Publish Article. The same on an article written on web, one of them from before v1 | "Post updated"; the new title and body with the same cover, on both screens and on web | not run |
| Retry an article offline | A title, a body and a cover, `airplane-mode enable`, Publish Article; `disable`, again | The failure line with everything still there, then one article with its cover | not run |
| Kill with an article | Half an article with a cover, go to the background, kill the app, open it | The editor with title, body and tags, without the cover | not run |
| Follow | Follow someone from their profile; open a list they are in | "Following" at once in both, and after a refresh a minute later; on web they are among the people the viewer follows, and their posts are in Home under Following | not run |
| Unfollow | Unfollow them from that list, then open their profile | "Follow" in both, also a minute later; on web they are gone from the list | not run |
| Follow offline | `airplane-mode enable`, press Follow; `disable`, press again | "Follow" again with "Couldn't reach your homeserver…"; then "Following", and one follow on web | not run |
| Tag | On a card "+", a new label, Done; on another tap somebody's tag; on a profile's overview "+" | The chips at once, bordered, the count one higher; the same on the post's own screen and after a refresh a minute later; on web with the viewer among the taggers | not run |
| Untag | Tap the same chips again, one of them from the panel the tag pill opens | One less at once, and the new label gone; the same a minute later and on web. Also a tag made on web before the account moved to v1 | not run |
| Status | Profile, choose "Away"; then one in your own words with an emoji, Done on the keyboard | Each at once under the pills; the same after a refresh a minute later and on web, where the name, bio, links and picture are as before | not run |
| Status set elsewhere | Choose a status here, then another on web; refresh here a minute later | The one from web | not run |
| Status offline | `airplane-mode enable`, choose a status; `disable`, choose it again | The status from before with "Could not update status. Try again."; then the chosen one | not run |
| Edit | Profile, Edit profile: change the bio, add a link, Save Profile | "Profile updated" and the profile with both at once; the same after a refresh a minute later and on web, where the name, status and picture are as before | not run |
| Edit beside another client | Open the form here, set a status on web, change the bio here and save | Both, here a minute later and on web | not run |
| Edit offline | Change the name, `airplane-mode enable`, save; `disable`, save again | "Could not update profile" and "Try again!" with the name still typed; then the new name, also on the viewer's cards in Home | not run |
| Settings | Settings, Platform notifications: switch one off; then another on web; come back to the app after a minute | Both are off in both, and on web nothing else has changed | not run |
| Settings offline | `airplane-mode enable`, switch one; `disable`, leave the app and come back | "Your change is saved on this device…" and the switch stays; then web has it | not run |
| Mute | Mute someone from their profile; unmute them on web; come back to the app | Their posts leave Home at once; on web they are muted; then they are back, and not among Muted users | not run |
| Backup | Settings, "Open Pubky Ring", with Ring installed and without | Ring opens; without it the notice, whose button opens Google Play | not run |
| Avatar | Edit profile, tap the picture, pick a photo taken with the camera's location on, move it, Done, Save Profile | The new picture at once in the header and on your posts in Home; on web a few minutes later, and the file there, downloaded, has no place in it (`exiftool`) | not run |
| Avatar and another account | After that sign out, and sign in with another account | Nowhere the first account's picture; `noBackupFilesDir/attachments` is empty | not run |
| Retry after offline | Write a post, `airplane-mode enable`, Post; `disable`, Post again. Offline, delete a post | "Could not create post. Try again.", then one post, not two; the deleted post comes back with "Couldn't reach your homeserver…" | not run |
| Kill with a draft | Write half a reply, go to the background, kill the app, open it | The composer with the text and the post it answers; after Discard and another kill, none | not run |
| Sign-out with the composer open | Write half a post, go to the background, `realSignOut`; sign in again | The sign-in screen without the composer; after the sign-in Home without a draft | not run |
| Sign-out | Profile, Sign out; again with the `realSignOut` command above | Both times the sign-in screen; a launch without the extra shows it too, and `noBackupFilesDir` (`adb shell run-as app.pubky.mobile.debug ls -R no_backup`) holds no session, migration, profile, preferences or recent searches file. `cache/nexus-cache` is empty and `cache/real-account-pictures` holds no picture | not run |
| Delete the account | **With a pubky made for this and nothing else.** Post, tag, bookmark and mute something; Settings, "Delete Account", Cancel; again, confirm, `airplane-mode enable` at about half; `disable`, "Delete Account" again; sign in with the same key | After Cancel all is as before; "Failed to delete account. Please try again."; then the sign-in screen; the onboarding after the sign-in, and on web no profile and no posts | not run |

### The account against a testnet

`TestnetAccountTest` (`src/androidTestDebug/`, `app.pubky.testnet`) runs `AccountGraph.on` as the app does, with `RealAccount`'s feed, in the debug build: the engine,
stores, Keystore, holder, preferences, `RustGrantClient` and the account's feed with its composers, overlays and drafts included,
against a pubky homeserver that exists only for the run. The wallet and Nexus are stand-ins.
`../scripts/ci-android-emulator.sh testnet` starts that homeserver and runs the test's methods one by one, on the script's own
emulator and no other device. CI's `android-emulator` job runs it after the other tests of the debug build, and once more over the shrunk
build ([The features under R8](#the-features-under-r8)).

```sh
scripts/ci-android-emulator.sh testnet-build               # the host side; needs Rust
scripts/ci-android-emulator.sh start                       # needs KVM
scripts/ci-android-emulator.sh testnet app-debug.apk app-debug-androidTest.apk   # needs PostgreSQL's programs
```

- **The host side** is `serve` in the crate's tests (`../rust/pubky-app-specs-ffi/src/auth/testnet/networking/device.rs`): a
  homeserver, a DHT, a PKARR relay and an HTTP relay on 127.0.0.1, and a control server that takes one line per connection:
  make an account, approve a link (the fake signer, which refuses a link through any other relay), cut the homeserver off and
  bring it back, forget the app's bearers, count bearers and grants, revoke the grants.
- **The way there** is `adb reverse` with the same port numbers, because the homeserver's record names 127.0.0.1 and a port. It
  carries TCP only, so the crate asks the PKARR relay and no DHT node. The emulator is in airplane mode with Wi-Fi and mobile data
  off, and each method first checks that it has no way to another network.
- **The library.** `TestnetRunner`, a second instrumentation, binds the app's own Rust bindings to the crate's test library
  before the application is created (UniFFI's `libraryOverride` property) and names the relay. Only that library can be pointed
  at an `http://` relay, and only one on 127.0.0.1.
- **Nexus is simulated** (`TestnetNexus`, in the test APK alone). It answers the app's own transport in Nexus's JSON, so the app's requests,
  models and cache are the real ones, and no request leaves the process. It knows only what the test told it to fetch from the
  homeserver (`catchUp`), read through the crate without the app's session, and keeps that in a file from one method to the next. So a step
  decides when Nexus has a post, an edit or a deletion. What it does with them is what this file and `../docs/architecture.md` say Nexus
  does: an edited post takes a new place in time, a deleted one that something points at stays as a tombstone, any other is gone.
- **The answers.** `TestnetWire` wraps `RustGrantClient`, notes each write, and can lose or hold back an answer after the homeserver has carried
  the write out. To have a post refused it sends the post's bytes to a path the app's grant does not cover: the 403 is the homeserver's own. `AccountGraph.on` takes the client as a parameter for this; the app passes none. The steps wait for events, not for time.
- **One process per method.** Android kills the app's process when an instrumentation ends, without telling the app, and the script
  force-stops it as well: the next method finds only what is on disk and in the Keystore. It is not a kill in the middle of a write;
  the JVM tests have those.

| Steps, each going on from the one before | What they show |
|---|---|
| `signIn` | The link reaches the wallet, its approval signs in; the session, migration flag, profile mark and preferences are saved, the pending sign-in is gone |
| … `restoreAfterKill` | The saved session restores with one new bearer and no wallet |
| … `offlineThenRetry` | With the homeserver out of reach the restore fails as `HOMESERVER_UNREACHABLE` and every record is unchanged; Retry signs in with the same session |
| … `concurrentRefresh` | Eight reads at once succeed over one new bearer. The homeserver forgets the old one only while at least two of them, sent with it, wait there together |
| … `revokedWhileSignedIn` | A read after the grant was revoked ends the login and deletes the session; the profile mark, migration flag and preferences stay |
| `signIn`, `revokedWhileDead` | The same when the grant is revoked before the app starts |
| `pendingBeforeKill`, `approvedAfterKill` | The new process waits for the same attempt, without a wallet, and the approval that comes then signs in |
| `signerRefuses` | The link's own `x-cancel` and `x-error` end the attempt with their notices and leave nothing behind |
| `signIn`, `publishAndReply` | The [write service](#writing-posts) stores a post and a reply, byte for byte as prepared, and one file for each of the post's two tags, with its target and label |
| … `lostAnswerThenRetry` | A PUT is stored and its answer thrown away above the crate; the retry leaves one post with the same bytes |
| … `editKeepsTheRest` | An edit adds a version with the new text, and keeps a file and a member the app does not know |
| … `deleteLeavesNothing` | A post and its edit are gone, the other posts are not, and deleting it again is no failure |
| … `shownBeforeNexusHasIt` | A post, a reply, a plain repost, a quote and an edit are each shown once in Home, the thread and the profile, with the stored id and text and the right counts: before Nexus has them, once it has them while Home still shows the old page, and after a refresh |
| … `shownOnceAfterAKill` | What Nexus did not have is not shown by the new process, as [below](#what-nexus-does-not-know-yet); once Nexus has it, each is shown once and counted once |
| … `composerRetriesALostAnswer` | The answer to a post and to a reply is lost: the composer keeps the text, and Post sends the same id and bytes again. One post of one version, shown and counted once, also when Nexus had it before the retry |
| … `offlineIsTakenBack` | With the homeserver out of reach a reply fails and keeps its text, and a deleted post is back with every count as before. Afterwards both go through, the reply as the object of the first attempt |
| … `deletedPostsLeaveTheCounts` | The draft left by the process before is opened and published. A deleted reply and repost nothing points at are gone, and their original's counts follow, within the limits [below](#what-nexus-does-not-know-yet) |
| … `deletedPostsLeaveTombstones` | A deleted post with a reply, and that reply, which has one too, become tombstones in Home and the threads before Nexus follows and stay so after; a post Nexus never had is just gone |
| … `signOutWhileWriting` | Sign-out while a post with a tag and the deletion of a post of two versions wait for their first answer: neither the tag nor the second deletion is sent, not after another account signed in and published either. That account sees no post, draft or cached page of the first |
| … `revokedWhileWriting` | The same when the grant is revoked. The same account signs in again, finds its draft and nothing else of the earlier login; another account that signs in removes the draft |
| `signIn`, `followAndUnfollow` | A second account follows the first: one file, with the path and members the specs give. The button says so before Nexus knows it, and the list of Following has the person once afterwards. Unfollowing deletes the file. Either is taken back when its answer is lost, and pressing again goes through though it was already done |
| … `tagAndUntag` | The same for a label the post has from its author, one of the viewer's own and one on a profile: one chip with the right people and count before and after Nexus knows it. A tag only the viewer gave, taken back, stays a chip with nobody and 0 until Nexus has it gone, as on iOS. Taking a tag back also deletes the files 0.x would have it in, which the step put there at the addresses untagging itself works out. That those are 0.x's `SocialObjectsContractTest` pins for both of a post's tag and for the first of a profile's; of a profile's second it says only that it is another |
| … `postWithFiles` | A photo and a document go up before their post, which names them by their content's address. The photo's bytes on the homeserver are the ones the app prepared, without the picked one's metadata; the document's are the ones picked. Home shows the post once with both, before and after Nexus has it |
| … `lostAnswersWithFiles` | The answer to an upload is lost, though the homeserver has that file: no post is sent, and Post uploads the same bytes again. Then the post's own is lost: Post sends the same id and bytes and no file. There is one post more and its two files |
| … `refusedPostTakesItsFilesBack` | The files are up and the post is refused with the homeserver's own 403: its new picture is gone from the homeserver, the document an earlier post has is still there, and the composer keeps text and files. Post then makes another post and uploads the picture again |
| … `oldFilesOfADeletedPost` | The [0.x files](#files-of-a-deleted-post) of deleted posts, whose posts, records and blobs the step put on the homeserver itself: each blob is deleted and then its record, also where only the homeserver's record says which blob it is. A blob that another post's record names stays until that post goes too, a social v1 file stays, and a post that stays as a tombstone keeps its files |
| `onboardingTakesTheProfileThatIsThere` | An account whose profile is gone ends its sign-in at the [onboarding](#onboarding) and not in Home. A profile that another client stores while the form is open is not written over: nothing is sent, the form shows it, and the next save is an edit of it that keeps a member the app does not know |
| … `onboardingEndsInHome` | The new process restores the session and is at the onboarding again. The answer to the first save is lost: the homeserver has the profile as it was sent, and the next try sends nothing more and takes it for its own. A suggested person is followed, which is one file; Finish signs in, and Home's feed knows the follow before Nexus does |
| … `homeAfterTheOnboarding` | A new process goes straight to Home, without the onboarding or its welcome, and writes nothing |
| `signIn`, `signOut` | The grant is ended at the homeserver, which refuses the old session; every record and Keystore key is gone |
| `deleteAccount` | An account with posts, a reply, a tag, files, a bookmark, a mute, settings, a read mark and two 0.x files [deletes itself](#deleting-the-account). The homeserver is out of reach after the third file: the deletion fails, the login stays and the rest is there. The second try deletes what is left, each file once and both profiles last, and signs out. All four directories are empty, the files of another account on that homeserver are as they were, and the key signs in again, to the onboarding |
| `migratesOldData` | An account with a follow and a post under 0.x's paths is asked before anything is copied. After the answer the crate's progress, reported on a thread of its own, reaches the app's state; both are there as social v1, the old ones stay, and the account is signed in |
| `theAccountOutlivesItsActivity` (`PubkyApplicationTest`) | With the release build's `PubkyApplication` in place of the debug build's, and nothing saved: a recreated activity shows the account of the first, which was started once |

It proves the app's Kotlin and the crate's source together, against homeserver 0.20.0. Everything about Nexus in it is simulated, the
homeserver is a testnet, and no real wallet and no real network took part. It does not prove:

- what the real Nexus does: when it has a post, the order and times it gives, or its counts and tombstones;
- the screens: the steps call the models behind Home, the thread, the profile and the composers, and press nothing. The Compose tests
  do that, over synthetic data;
- the onboarding's interests, "Follow all" and avatar, what Nexus really suggests, that it indexes a new account when asked, or an onboarding that goes on after a process
  death from the activity's saved state: the steps have no activity;
- an account that never had a profile: the testnet makes each with one, which the step deletes. Nor a profile stored between the app's look and its PUT, which
  is written over;
- 0.x files a 0.x client or the migration left: the steps write them in 0.x's form, and a line of text stands for each blob;
- files beyond a small photo and two small documents, which a provider in the test's own process hands over: no picker, video or large
  upload, and nothing that Nexus's CDN does with them;
- a deletion of an account with more files than one page of a listing (500) has, or one that Android ends in the background;
- a post refused for another reason than that 403, such as a full storage (507), or an answer lost below the crate;
- the shipped library file (the test library is built beside it from the same source and profile), the DHT, `https://` relays or the
  domain fallback on a device, arm64-v8a, or a real network and its loss.

## Writing posts

`app.pubky.compose` is iOS's `PubkyApp/Compose/`, for posts of text, pictures and files, and for articles. `PostWriteService` is constructed for the [real account](#real-account), over that
login's session, which writes to a real homeserver, and in the debug build for the
[synthetic feed](#synthetic-feed-debug), over a session that is a map in its own process. The benchmark build has none of it.

**`ComposeRules`** are iOS's: a composer counts UTF-16 units of the text as typed and takes the part of an insertion that fits,
cut between characters, while the write path checks what the specs count, code points of the trimmed text. The first link of a
text decides its kind, tags are the explicit ones and then the hashtags the post will show, five in all. The limits come from
the crate. A domain typed alone counts as a link when linkify-it, web's link finder, would take it: its list of top-level domains
is copied into the rules, where iOS asks the system's detector.

**`PostWriteService`** belongs to one login, and sends everything through `SessionHolder.perform` as that login: after a
sign-out or a switch of accounts nothing more is written, not even by a later login of the same pubky. A prepared post carries
the login it was made in, and the service of any other login refuses it and its tags.

1. `prepare` makes the post, a reply or a repost, once per attempt, and sends nothing. The crate mints the id from the time. A post with
   [attachments](#attachments) needs no text, and their types decide its kind when the text has no link.
2. `publish` PUTs that object at its own URL. A failure may be a lost answer, so the caller keeps the object and sends the same
   one again: it overwrites itself, and there is one post.
3. `writeTags` runs once the post was accepted, one PUT per tag. A tag that fails is reported and does not fail the post. A plain
   repost's tags go on the post it reposts.
4. `prepareEdit` reads the newest stored version and has the crate put another text into it; everything else in it stays.
   `publish` writes it as a new version file beside the older ones.
5. `prepareArticle` and `prepareArticleEdit` do the same for an [article](#writing-articles).
6. `delete` lists the post's versions and deletes them in the crate's order. What is already gone counts as deleted, so the same
   call goes on after a failure. The post's old files go after it ([Files of a deleted post](#files-of-a-deleted-post)); its v1 files stay.

Failures are `WriteException`s, by what the user can do: sign in again, try again, free some space, or change the post.

Ids, addresses and JSON are the crate's, through `SocialObjects` (`rust-adapter`). The service only reads fields back.

Tests: `ComposeRulesTest` and `PostWriteServiceTest` (JVM, the second over a scripted session and a stand-in for the crate),
`ComposeRulesDeviceTest` for what Android's ICU decides, `SocialObjectsContractTest`, and
[the testnet run](#the-account-against-a-testnet).

### Writing articles

The rules and the writes; [the article editor](#the-article-editor) is the screen for them.

- **`ArticleRules`** are iOS's. A title of 100 and a body of 50,000 UTF-16 units at most, from the crate's limits, neither of them blank as
  JavaScript trims; under 100 units before the body's limit, and at it, a line says so. A body that shows a picture the article does not have is stopped with iOS's
  words: `attachment:n` typed by hand, a `blob:` or blobs address, or a file of the author's own. An edit may keep the slots its post has.
- **What is read is what the reader shows**: `ArticleMarkdown` finds the images (`images`) and the plain text (`plainTexts`), whose hashtags become tags,
  not those in headings, code, emphasis, links, image texts or the title. Its reading differs from Foundation's, which iOS asks, as listed under
  [Articles and collections](#articles-and-collections): an image inside a block of HTML, which the reader shows as typed text around it, counts here, and so does an
  address that iOS cannot make a URL of. The other way round, an address the reader does not find is not checked either: one written with a named
  entity that `InlineMarkdown` does not know (it has `&colon;` and `&sol;`, not HTML's whole list), or an image by a reference whose definition has its address on the next line.
- **`PostWriteService.prepareArticle`** has the crate build the envelope. The cover goes the way of any [attachment](#attachments), through
  `AttachmentPublisher`, with the same rollback, resend and cancel; the article names it in `cover_image`, and its `attachments` stay empty.
- **`prepareArticleEdit`** puts another title and body into the newest stored version, read anew. The crate keeps what it does not know, in the post and in
  the envelope, but writes the cover it is given, so the stored one is read and passed on. As on iOS a stored `"cover_image": null` is left out of the new version; the
  app and the specs never write one.
- **A malformed article** goes through `prepareEdit` as text, as on iOS, without the limit of a post. The specs take only a whole envelope for it, so any
  other text is refused.
- **Until Nexus follows** the card and the article's own screen show the title, the body and the cover, this from the device's copy, which `LocalFiles` has by the address
  the envelope names. An edit shows at once too: an open article is read again from the new text (`PostDetailViewModel.followEdit`).
- The body is read on a background thread, both here and in the reader.

Tests: `ArticleRulesTest`, `PostWriteServiceTest`, `AttachmentPublisherTest` (a cover rolled back, sent again, and the login's end during its upload), `LocalFilesTest`,
`PublishedPostsTest` and `PostDetailViewModelTest` (JVM); `SocialObjectsContractTest` (emulator).

### The composer's state

`ComposerModel` is one composer from the first letter until the homeserver has the post: iOS's `ComposerModel`,
in its four contexts (a post, a reply, a repost or quote, an edit). It belongs to one login and runs in a scope that outlives
the activity.

- **The text is the field's alone** (`TextFieldState`). The keyboard and the model change it there, and no state is copied back into it, so
  what an input method is still composing (Japanese, a dead key, a word that may yet be corrected) is never replaced by an older text.
- **The limit waits for the keyboard.** Android's keyboards compose nearly every word, so cutting while they do would break it off. What is
  being composed can run over 2,000; the counter says so and Post is disabled. Once it is committed, as much of it lands as fits
  (`ComposeRules.fittingEdit`). The cut lies between characters as they are in the new text, so none of a joined emoji lands by half; what does
  land can still join the emoji beside it. The counter, the derived tags and the mention search follow the text while it is composed. iOS leaves
  them alone until then and takes back a whole candidate that does not fit.
- **What an edit replaced** is what the field says (`LimitedText.inputTransformation`, which only reads), so after one edit no text the user did
  not replace is lost. When there were edits in several places before the text settled, as within one composition, all from the first place to the
  last counts as replaced: where the result runs over the limit, untouched text between them can be cut too. After undo and redo, which the field does not report, the old and the new text are compared, which can leave more than one answer.
  **Known limit:** when text sent by the keyboard starts or ends like the selection it replaces, that shared part counts as untouched, because
  Compose reports only what differs. It shows only when the result would run over 2,000: put over a selected `.`, a text that ends in a `.` too
  is cut before that one. A paste from the menu has no such limit.
- **Post commits what is being composed first**, and so does the choice of a mention. What is sent is the text and the tags of the tap: a letter
  that still reaches the field before it is read-only is neither sent nor kept.
- **One post per attempt.** The first Post prepares it, and trying again sends the same object. Any change of the text or the tags drops it.
  With [attachments](#picking-and-the-composers-row) it is kept only when the post may be stored; after any other failure the next try prepares a new one.
  Post does nothing while a publish runs. Once it is accepted: the draft is forgotten, the tags are written, `OwnPosts` records it, and
  the composer is done.
- **The end of the login** (`NexusReader.isOpen`) is asked after every answer: no further step starts, and nothing is recorded or told.
- **`ComposerDrafts`** is a composer's only way to the draft store. It asks the store before it returns and never once the login has ended.
  An explicit sign-out ends the login first and removes the drafts after, and the store works in the order it is asked, so no write can come
  after the removal.
- **Mentions** (`MentionRules`, `MentionSearch`) are iOS's: the name or pubky before the caret is searched for 250 ms after the last
  letter, by name and by id, ten people at most, and an answer to older text is dropped. As on iOS and web, muted people are suggested too.
- What the user is told of a failure is one of a few lines (`ComposeFailure`), never what the crate or the homeserver said.

Tests (JVM): `ComposerModelTest` over the real write path and a scripted session, with the composing done as the input connection does it;
`MentionRulesTest`; `MentionSearchTest` on a controlled clock; `AccountFeedTest` for a draft saved at any moment of a sign-out.

### The composer's screen

`Composer` is iOS's `ComposerView` in a window of its own over the app, as the media viewer is: Cancel, the title and Post; the post a reply
answers, the text beside the viewer's avatar, what is reposted, and the tags, which scroll; and above the keyboard the last failure, then the
people suggested or the toolbar with "Add image", `@`, "Add article" in a new post, and the counter.

- **Leaving.** Cancel and system back do the same: they ask when something would be lost, close when nothing would, and do nothing while a publish runs.
- **What is answered, reposted or already attached is to look at only** (`ReadOnly`): one item for a listener, without links, buttons or
  focus. A moderated post is covered exactly as in a card, also from a listener, its pictures are not requested, and there is nothing to
  reveal it with. The post a reply answers is short: three lines, four thumbnails, a video's
  with a play triangle, and two files, and the small card of its first web link ([Link previews](#link-previews)).
- **Suggested people**: four rows at a time and never more than half of the room above the keyboard. A flagged person's picture is blurred there
  as everywhere.
- `@` and a person chosen go back to the text from the tag field, as on iOS.
- What a tag cannot hold is never part of it, and leaves the field once the keyboard no longer composes it. Done adds the tag and goes back
  to the text; with the field empty it only goes back.

Tests (CI's emulator): `ComposerInputTest` is the keyboard itself, over the field's own `InputConnection`: composing at the limit and
across emoji, deleting around what is composed, a mention chosen and Post tapped while a word is composed, a tag composed, `@` tapped
from the tag field, and what the field says an edit replaced. `ComposerScreenTest` has the
question, a failure and its line, the tags, 320 dp with twice the text size, and a moderated post above a reply and under a quote.

### The article editor

"Add article" in the toolbar of a new post turns it into an article, as on iOS and with no way back: the text becomes the body, and photos and files leave
the draft with iOS's line, "Articles support one cover image". `ComposerModel` stays the one composer, with an `ArticleDraft` for the title and the part
that is shown; the body is its text and the cover its one attachment. So everything above about the keyboard, the limit, publishing, failing and trying again holds here too.

- **Four parts**, one at a time (`ArticleEditor.kt`): Content, Title, Header and Preview. The tags are under each. An article has no toolbar, no mentions and no
  counter; under 100 characters before the body's limit, and at it, a line under the body says so and is announced.
- **The title** takes 100 UTF-16 units and refuses whole what would run over, as on iOS (`LimitedText`). A longer one that another client wrote opens as it
  is and only gets shorter.
- **The cover** comes from the photo picker: one picture, sanitized like every other, with "Remove image". Anything else is refused, and the line names the picture
  types only.
- **The preview** is the reader's own renderer over what is typed, with links that do nothing. The body is read in the background and drawn as a lazy list, as
  an open article is.
- **Publish Article** needs a title and a body. The body is checked first (`ArticleRules.blocker`), in the background; one that shows a picture the article does not have
  sends nothing, and iOS's line stays until the next edit.
- **"Edit post"** on the viewer's own article opens the title and the body, without Header and without tags; the cover stays as it is. An article
  whose envelope cannot be read opens as plain text, `long` or not, as on iOS: the field holds 2,000 characters of it or what it had, and only a whole envelope can be saved.
- **A draft** comes back as an article with its title, body, tags and half-typed tag, and without its cover, as on iOS. One saved by a version without articles still opens.
- **A rotation** keeps the part, both texts with their carets, and the cover. Nothing gives the title the focus back, and whether the focus or the keyboard survives is not tested.

**Long bodies.** On the JVM of a development machine a letter typed into 50,000 characters usually costs the model under a millisecond, and 7 ms at most when the result
has to be cut; what takes longer (hashtags, the check before a publish and the preview, up to 50 ms) runs in the background. The field itself lays its whole text out again for
each letter, as Compose's fields do. `LongArticleComposerTest` logs how long that keeps the main thread of CI's emulator (tag `LongArticleComposer`) and fails at the
5 seconds at which Android calls an app unresponsive. The debug build there, on 23 December 2026: 46 to 63 ms for a letter in 50,000 characters of short paragraphs and 21 to 115 ms in one paragraph of them, but 246 to 278 ms
in 12,500 lines and 519 to 558 ms in 25,000, so typing in a body of very many lines lags. Pasting such a body took 130, 354 and 983 ms, going to the preview under 90 ms
and back to the text 90, 397 and 455 ms. No phone has been measured.

Where Android departs from iOS, and why:

- The parts are tabs that scroll when the text is large, where iOS has a segmented control, which would cut the words off. Without a toolbar nothing is left of its bar.
- "Add article" is disabled while a post is published, where iOS hides it: the row does not jump.
- The hashtags of the body are read once it has rested for 0.3 seconds, because of its length; a publish reads them itself.
- A word that the keyboard composed over the title's limit is cut to what fits: iOS sees it letter by letter and takes those that fit.
- The preview of an edit shows the cover the article keeps. iOS looks for it among the post's files, where that of a v1 article is not, and shows none.
- While the body names `attachment:0`, which stops a publish, iOS's preview leaves the cover out; Android's shows it.
- TalkBack is offered no link actions in the preview, as its links do nothing. Picking a cover clears the line of the last failure, as attaching does in a post.

**On a low screen**, less than 200 dp over the keyboard and twice that with twice the text size, the title line and the tabs scroll with the part and the failure line takes a quarter of the
height at most; Cancel and Publish Article stay. When one layout takes the other's place the field keeps its focus and its caret's line is
brought into sight; another height of the ordinary layout moves nothing. `ComposerScreenTest` checks that line at 320 x 480 dp with twice the text size, also after a
failed publish, with a keyboard of 260 dp that the test makes up as window insets. CI's emulator says that it has a hardware keyboard and shows its own all the same, and there the same line is
checked over that one: the test fails where none is shown, and the run's output says where it began (`device-keyboard`). No keyboard has been checked by hand.

Pictures inside the body cannot be added, which is a gap on iOS too, and an edit cannot change the cover.

Tests: `ArticleComposerTest`, `ComposerModelTest`, `ComposerDraftStoreTest`, `OpenArticleTest` and `PostMenuTest` (JVM); `ArticleJourneyTest`, which also reads the bytes uploaded for a cover with
GPS data, `ComposerScreenTest` for 320 dp with twice the text size, and `LongArticleComposerTest` (CI's emulator, synthetic feed). The system's picker is not opened by a test, and
nothing was tried with TalkBack speaking.

### The way in, and what comes after

`Composers` is iOS's `ComposePresenter` and `PublishNoticeCenter`: the one composer a login can have open, the notice of what it published, and the
[deletions](#the-more-menu-editing-and-deleting). A
`Feed` has it when it was given a `Composers.Factory`, which the [real account's](#real-account) is and, of the synthetic ones, the debug build's. It ends with the login: the composer
closes, a publish sends nothing more, and an answer that comes late records nothing and shows no notice.

- **The "+"** floats over Home as on iOS. What Home scrolls ends above it, so that it covers nothing of the last card for good.
- **The notice** stays four seconds, or as long as an accessibility service asks for. View opens the new post, for a reply the post it answers, and
  for a repost without words the original; there is none for what is on screen already, nor after an edit.
- **What survives what.** A rotation, or any other recreation of the activity, finds the open composer in the process, publishing or not: nothing of it is
  in the activity's saved state. A process that ends leaves the draft and only that, saved each time the app leaves the foreground and never for a
  letter. The next process opens it again once, whether the task was kept or not, and never over a composer that is open; a tap on "+" waits until
  the draft has been read. So there is one place for each case, and an older text cannot replace a newer one. A process killed in the
  foreground loses what was typed since the last save, as on iOS.

Tests: `ComposersTest` (JVM); `ComposerJourneyTest`, `ComposerRecreationTest` in the debug app itself, also while a post is on its way, and
`AccountFeedJourneyTest` for a login that ends meanwhile (CI's emulator).

### Replies, reposts and quotes

A card and a post's own screen open the same composer, as on iOS. `PostActions` (`app.pubky.home`) is iOS's `compose` environment. A shell without
composers provides none, and there the counts are plain figures and there is no reply bar: so in the benchmark build.

- **The pills** are the counts of replies and reposts, in every list, on a post's own screen and at the end of an open article. They act on what
  the card's tags and counts belong to (`actionTarget`): for the viewer's own plain repost, the original. With that one deleted, missing or a
  collection there are none, as on a deleted post and on a collection's card. A quote is a repost with words.
- Each pill is 32 dp high as on iOS and takes taps in 48 dp. They wrap when the text is large.
- **The reply bar** lies under the thread and over none of it, and answers the screen's post itself. A deleted post and a collection have none.
- **For TalkBack** they are the card's actions "Reply to this post" and "Repost this post", iOS's hints, and not controls inside its one item.
- **What the composer is given** is the post with the text the viewer gave it since, and Nexus's own counts: `PublishedPosts` adds to those.

Tests: `PostActionsTest` (JVM) and `CardActionsJourneyTest` (CI's emulator).

### The "More" menu: editing and deleting

`PostMenu` (`app.pubky.home`) is iOS's: a pill beside the two others, in every list, on a post's own screen and at the end of an open article,
and for TalkBack an action of the card. The action's label is the button's name and then iOS's hint, for what the menu offers at that moment:
"More: Copy link or text, edit or delete this post", "More: Copy link or text, or delete this post", "More: Copy link or text, or report this post" or "More: Copy link or text". An action has no hint of its own. It acts on the card's own post, where the pills may act on a repost's original, so deleting a repost
undoes it; it is there also when that original is gone. A deleted post and a collection's card have none.

- **What it offers** is `PostMenuEntries`, iOS's `PostMenuActions`: the link on pubky.app; the text, unless the post has none or its content is an
  article's or a collection's envelope; and on the viewer's own posts "Edit post" and "Delete post". A collection has neither: it is deleted
  from [its own page](#collections). A locked post cannot be edited, as the edit would drop its lock, nor a repost whose original is not loaded. The cache has kept `lock` since
  its first format, so no copy in it lacks one. On somebody else's post, of any
  kind, "Report post" opens [its form](#reporting-a-post), where there is a support desk to send it to.
- **After a copy** the pill shows a check for a moment, and accessibility services are told (`Announcer`). The text of a covered post is marked as
  sensitive, so that the system does not show it in its own preview.
- **An edit** opens the composer with the text as it is now, and an article's in [its editor](#the-article-editor). It keeps the post's files and has no tags and no draft. As on iOS it shows the text of
  the viewer's own post also while the card covers it: "Edit post" is a deliberate step, and it needs the text.
- **A deletion** is asked about first. The post is gone, or its placeholder there, before the request starts, and back when it fails, with iOS's line
  at the top of the screen for five seconds. The post's own screen closes when it is deleted there. Success is felt and said, not shown.
- **It belongs to the login**, not to the screen: `Composers.delete` runs in the scope the composers live in, so going elsewhere or rotating
  does not stop it. A login that ends sends no further request of it.
- **An edit and a deletion of one post.** The app never starts a deletion while that post's edit is open, nor an edit while its deletion is
  pending or after its deletion was accepted. `Composers` opens no edit of a post that is being deleted or was deleted since
  the login began, also from an old copy in a list, and deletes no post whose edit is open. The composer covers every card and cannot be left
  while it saves, so the second is never met on screen. A deletion that failed may have deleted some of the versions; an edit after it is made of what is left,
  or refused when that is nothing. After a lost answer the app cannot know what the homeserver did with the request, so an edit carried out very
  late could still land after a deletion, as on iOS. iOS keeps the two apart by its screens alone; web queues them.

Tests: `PostMenuTest`, `PostActionsTest` and `ComposersTest` (JVM); `PostCardSemanticsTest`, `CardActionsJourneyTest` and `ComposerRecreationTest` (CI's emulator).

### Files of a deleted post

`LegacyFileDeletion` (`app.pubky.attachments`) is iOS's `FileDeletionService`. Once the homeserver has accepted the deletion of a post that nothing
points at, it deletes the 0.x files that post had. A post that stays as a placeholder keeps its files.

- **A social v1 file is never deleted.** Its address comes from its content, so another post, a cover or the avatar can have the same one. iOS skips
  them for that reason too. Web deletes one after it has looked through the profile and the posts for it, and leaves 0.x files.
- A 0.x file is a record that names a blob. The blob goes first and then the record, one file after the other. A blob that another known record names
  stays, and a record whose blob could not be deleted stays with it. Only the viewer's own records and blobs are asked for, spelled as the crate
  builds them (`LegacyFileAddresses`).
- Which blob a record names comes from the post as it was loaded, then from the [cache](#nexus-cache), then from the record on the homeserver. One
  that is gone or cannot be read is left alone.
- It is best effort: up to three requests for each file, 500 ms and then 1 s apart, a 404 counting as done. Nothing is shown, a failure never brings the
  post back, and the success of the deletion is told before it starts.
- All of it is sent as the login that deleted the post, and nothing once that has ended or the cache was cleared. iOS keeps the session it read at the
  start, and there the record of a blob already deleted still goes. A list that brings the post as a tombstone while its deletion is on the way also
  keeps the files, as something points at it after all.

Known limits, as on iOS: a record seen only by an earlier process protects its blob only once a cached page with it was read again, and a post whose last
reply, repost or tag the viewer has just taken away can stay a placeholder and keep its files. The synthetic feed's viewer has no post with a file, so
the clean-up is wired for a real account only.

Tests: `LegacyFileDeletionTest`, `NexusCacheTest`, `NexusRepositoryCacheTest` and `AccountFeedTest` (JVM); `LegacyFileAddressesContractTest` for the
crate's addresses (CI's emulator); and `oldFilesOfADeletedPost` of [the testnet run](#the-account-against-a-testnet) for the deletions at a real homeserver.

### Following

A pill in a profile's header, under the ones that copy and share, and a circle at the end of a person's card in Followers, Following and Friends:
iOS's `FollowButton`, with its words, half opacity while its write is on its way, and no button for the viewer. A shell that cannot write has none.

- **`SocialWriteService`** (`app.pubky.social`) is that part of iOS's: a follow is one PUT of the crate's object, and its end deletes the 0.x file and then the
  v1 one, where what is already gone counts as deleted. It belongs to one login and sends through `SessionHolder.perform`, as `PostWriteService` does.
- **`Follows`** is iOS's `FollowModel`, part of the login's `Composers`: every button of a person asks it (`LocalFollows`), so they agree. A press shows at once,
  one write per person is on its way at a time, a refused one is taken back, and an accepted one holds against Nexus's word for the rest of the login.
  The write goes on when the screen is left or rotated, and ends with the login: then nothing more is sent, shown or dropped.
- An accepted write drops the cached pages iOS drops: both profiles, the first pages of Home under My network, Following and Friends, the viewer's own
  Following and Friends and the other's Followers. In one step and only within the login's epoch, as [what is recorded](#what-nexus-does-not-know-yet).
- **A refused write** says so in the banner of a failed deletion, which comes after it when both failed, as on iOS. A lost answer counts as refused; pressing
  again is safe, as the same file is written or deleted again.
- **For TalkBack** both are buttons of their own, "Follow" or "Following", said to be selected when following, whose double tap is said to "follow" or
  "unfollow". The circle is 32 dp to look at and 48 dp to touch, over the card, which is one button.
- As on iOS the counts of followers and following stay Nexus's; web changes them with the press.

Tests: `FollowsTest` and `AccountFeedTest` (JVM), `SocialObjectsContractTest`, and `FollowJourneyTest` (CI's emulator).

### Own profile and status

The Profile destination, and a link to oneself, show the viewer's own profile as iOS does: titled "You", with its own empty texts, without Follow, with
[Sign out](#real-account) where an account is signed in (also when the profile cannot be loaded), and with the status as a button at the end of the
header. Where nothing can be written, the status is a line as on any profile.

- **Every change of the profile** goes through `ProfileWriteService.update`, iOS's `publishedProfile` and `profileObject` under
  `LocalProfileModel.withWriteLock`. All of a profile is one file, so a change is made to the file as the homeserver has it: read right before, changed in the
  fields the user changed, and stored once by the crate with the read file as `existingJson`. Every other field and every member of the profile that the app does
  not know survives, whatever another client wrote before the read. A profile that is gone is not made again, and one that cannot be read as a profile is not written over.
- **One at a time**, in the order they were made: a lock of the login's, held from the read to the answer. Both requests go through `SessionHolder.perform` as
  that login, so nothing is stored after its end, also when it ends between the two or while a change waits for its turn.
- **The status** (`ProfileStatusModel`, iOS's) shows at once and is taken back when it is refused, with iOS's words in the banner. Stored, it shows until Nexus
  serves a newer profile than the one it was chosen over, by Nexus's own times, so a status set on another client since then wins. It is part of
  the login's `Composers` (`OwnProfile`): it outlives the screen and a rotation, and not the login.
- **The picker** is Material's bottom sheet with iOS's eight statuses and a field for one's own words, cut at the specs' 50 UTF-16 units between
  characters. It opens at its full height, where iOS's starts at half, and a rotation keeps it with what was typed.

Known limits, on iOS too and not on the web: a member the app does not know *inside a link* is lost, as the crate's binding takes a link as title and address only; and a stored
profile the specs refuse (a `mailto:` link of 0.x, say) refuses a status too.

Where it departs from iOS: a profile without links or bio keeps `null` in the file, where iOS writes an empty list. The status button is
48 dp high, and iOS's 32. What is opened from the Profile destination stays there, and a link to oneself elsewhere opens on that screen's back stack, with a Back button.

Tests: `ProfileWriteServiceTest`, `ProfileStatusModelTest`, `ProfileStatusTest` and `AccountFeedTest` (JVM), `SocialObjectsContractTest`, and
`OwnProfileJourneyTest` (CI's emulator).

### Edit profile

iOS's Edit profile in its `.edit` mode (the other is the [onboarding](#onboarding)'s; `EditProfileModel`, `ProfileFormRules`, `LocalProfileModel`), opened by "Edit profile" in the viewer's own header and by "Add Link" in
its Links: the name, the bio, the links with "Add link", and the avatar. Where nothing can be written there is neither.

- **The form** (`EditProfileModel`) is filled in once, from the cached profile while that is fresh and else from Nexus, with what this login last saved over it. The
  rules and words are iOS's, the limits the crate's (`ProfileLimits`). A field is checked as it is typed and all of them again by Save, which puts an error under each row that has one.
- **A save sends what differs** from what the form was filled in with, through [`ProfileWriteService.update`](#own-profile-and-status), so a status or name set by another client since then
  stays. It works in the login's scope and goes on when the screen is left or rebuilt; "Profile updated" and the profile then show, wherever the user is, as on iOS. A failure is told in the
  banner, and the form keeps what was typed. Nothing is written, shown or told once the login has ended.
- **What was saved shows at once** (`SavedProfile`, in the login's `OwnPosts`): name, bio, links and picture in the header, on the viewer's cards and where they are mentioned, for the rest of
  the login, while Nexus keeps its say on the status. The viewer's two cached pages go in one step and only in this login's epoch.
- **Leaving** is iOS's: Cancel and back drop what was typed without a question, and Cancel is off while a save is under way. A rotation keeps the form and the "Add link" sheet with what is in them; after
  process death the form starts anew.
- **A new avatar** is one picture from the system's photo picker, taken in as an [attachment](#attachments) is: copied, decoded once at up to 2048 pixels and upright, and the copy
  deleted. A pick that is still loading is cancelled, and what there is of its copy deleted, by the next pick, "Remove", leaving the form and the login's end. `AvatarCropScreen`
  cuts a square out of it behind a circle: dragged, spread up to three times, or with Done alone the largest square in the middle. The square goes through `PicturePreparer`, so
  what is uploaded has no metadata, and up it goes through `AttachmentPublisher.uploadAlone` before the profile that names it. A refused save keeps the crop for the next try.
- **Its file** (in `AttachmentScratch`) is what the form, the header and the viewer's cards draw until the login ends, as Nexus's address of an avatar is the same until it has the new one. It is
  deleted when another replaces it, it is removed, the form is left without saving, or the login ends, and by the purges at the process's start and a sign-out. In memory it is kept under its
  random name, so it is never drawn for another picture or another account.

Known limit, on iOS too: the form takes `mailto:` and `tel:` links, as the web's rules do, and the specs refuse them, so such a save says "Could not update profile".

Where it departs from iOS: a picture for the avatar can have 20 MB at most and has to be a PNG, JPEG, GIF, WebP or HEIC, as an attachment's, where iOS takes any it can decode; the crop is
deleted as soon as the form is left, where iOS leaves it to the next launch or sign-out; errors are said by TalkBack as they appear, and Cancel and Save, and the two buttons of the header, stand under each other at the large font sizes.

Tests: `ProfileFormRulesTest`, `EditProfileModelTest`, `SavedProfileTest` and `CropFrameTest` (JVM), and `EditProfileJourneyTest`, `AvatarCropScreenTest` and
`DeviceAvatarToolsTest` (CI's emulator).

### Tagging

iOS's `TagModel` and `TagsEditor`, on every card with pills, on a collection's card, at the end of an open article, in a profile's "Tagged as" and in its Tagged tab. Nothing
opens by tag yet. A shell that cannot write shows labels, as before.

- **A chip** adds the viewer's tag or removes it. It is bordered when it is the viewer's too, and faded while its write is out. The "+" opens a field for
  another label, 20 whole characters at most, so an emoji is never split; the crate refuses more than 20 code points. Done adds it, and an empty field
  closes when it is left. "Tagged as" shows six chips and how many more there are.
- **The tag pill** opens the panel in place of a card's chips, with the field, unfocused, over a row per tag: its chip and who applied it, 20 at a time from
  `v1/post/{author}/{id}/tags` (`ProfileTagsViewModel`, which the Tagged tab uses for a profile). The rows scroll within 320 dp. The pill's count stays
  Nexus's, as on iOS.
- **`SocialWriteService`** writes a tag as one PUT of the crate's object on the target's v1 address. Its end deletes the 0.x files, which are named after the
  target's address of either layout, and then the v1 one; already gone counts as deleted.
- **`OwnTags`** is the state, part of the login's `OwnPosts`, and `Tagging` what writes, part of its `Composers` (`LocalTagging`). A change shows at once
  wherever the target is drawn: the count, whose it is, and a new label as a chip at the end. One write per target and label is on its way at a time, a
  refused one is taken back, and an accepted one holds for the rest of the login and drops the cached post or profile, as `Follows` does.
- **A label the crate refuses** is not sent, and the banner says what a label can be. A refused write says so in the banner, after that of a follow and before
  that of a deletion, as on iOS.
- **The tags of a plain repost** go on the original, and show there once written (`OwnTags.showWritten`). Any other post is recorded with its own.
- **What is blurred** is judged by Nexus's tags alone: `OwnPosts.shown` leaves them as they are, and only what draws tags asks `OwnTags`. iOS does the same.
- **A deletion** counts the viewer's tags that Nexus lacks: a post only they point at stays as a tombstone.
- **For TalkBack** a card stays one item, and its chips and "+" are no controls of their own: "Show this post's tags" is one more action, out of those its links
  and files share. What it opens is after the card, each an item: the field, the chips, whose double tap is said to "add your tag" or "remove your tag", and
  the people. On a profile the chips and the "+" are items too.
- **A collection's card** has no pill, as on iOS, so its panel opens only with the action, "Show this collection's tags". A repost of a collection offers it beside
  its own "Show this post's tags". On the collection's page the row of chips is an item that says the tags, after the card's: part of the card's item, it would make
  TalkBack say that the card scrolls. Its chips are no controls there either. Without a tag the row is no item, as it would say nothing.
- **The card above a reply**, which iOS does not have, and the preview in the composer show a collection's tags as labels.
- The keyboard makes the screens above the bottom bar shorter (`imePadding`), so the field stays in sight.

Where it departs from iOS: the "x" that closes the field stands beside it, in a target of 48 dp. An add that is refused goes back to what was shown, where iOS
goes back to Nexus's word and can show a tag the viewer has just removed.

Tests: `OwnTagsTest`, `DeletedPostsTest`, `ComposerModelTest`, `ProfileViewModelsTest` and `AccountFeedTest` (JVM), `SocialObjectsContractTest`, and
`TagJourneyTest` and `CollectionTagJourneyTest` (CI's emulator).

### Bookmarks

A post is saved from the last pill of its card, which opens the "Save post" sheet, and found again under Collections, in Bookmarks: iOS's `BookmarkModel`,
`PostSaveSheet`, `BookmarksCard` and `BookmarksScreen`, with their words. Below its Bookmarks row the sheet has the viewer's
[collections](#collections). A shell that cannot write has no pill, and its Collections stays "Coming soon".

- **Bookmarks are private.** They are read and written only through the signed-in session, under `/priv/social/v1/bookmarks/`, and Nexus is never asked for a list of
  them. The app reads the whole directory, turns it into addresses and asks Nexus for those posts by id (`NexusRepository.fetchBookmarked`), newest post first, ten to a
  page. Nothing of them is in a log, an exception or a text of the app's own objects.
- **What stays on the device** is what iOS keeps: the first page of the list, in the account's [cache](#nexus-cache). An explicit sign-out
  wipes it with the rest of the cache (`AccountFeed.removeAll`). Everything else is in memory and ends with the login.
- **`BookmarkService`** writes the crate's object, one file per post, so sending it again is safe, and deletes that file; already gone counts as deleted. Nearly
  every file's name holds the address it saves, so the listing is enough; one named after a hash (`~…`) is read. A file that names nothing or cannot be read is left
  out and hides no other.
- **`Bookmarks`** is the state, part of the login's `Composers` (`LocalBookmarks`). A press shows at once wherever the post is drawn, one write per post is on its way at a
  time, a refused one, or one whose answer is lost, is taken back, and an accepted one holds for the rest of the login and drops the cached post, the viewer's profile and
  the lists of what they saved.
- **The list** has what was just saved on top for 15 minutes, unless Nexus's answer has it already. A post removed there stays until its sheet closes, so that nothing
  moves under the finger. Collections are left out: one that is saved is one that is followed. It pages, keeps its place and shows its states as Home does.
- **The sheet** belongs to the shell and the login: a rotation keeps it. It says how a press ended, for four seconds, or five for a failure, or longer when an accessibility service asks for that.
- **The count** on the card in Collections is that of the homeserver's list with the presses still on their way.
- **For TalkBack** "Save post" is one more action of the card, out of those its links and files share, and a saved post's card says "Saved". The row in the sheet is a check box.

Where it departs from iOS:

- iOS reads every file of the directory. Here only the names are, but for hashes.
- **The count after a press.** Both apps count the homeserver's list once it is known, followed collections included, which the list of bookmarks leaves out. For 15 minutes
  after a press iOS shows the cached count of Nexus from before it plus the presses instead, when it has one; Nexus does not count private bookmarks, so with 5 saved and a
  cached count of 0, one more shows 1. Here the homeserver's list counts then too.
- The homeserver's list, read once for the pills, is read again whenever the Bookmarks list loads.
- Nothing is shown, sent or dropped once the login has ended.

As on iOS, a refusal that arrives after the sheet was closed is taken back without a word, and a post removed while the list is paged can make the next page skip one until
the list is refreshed.

Tests: `BookmarksTest`, `BookmarksListTest`, `BookmarkServiceTest`, `FeedFilterTest` and `AccountFeedTest` (JVM), `SocialObjectsContractTest`, and `BookmarksJourneyTest`
and `CardActionsJourneyTest` (CI's emulator).

### Collections

The Collections destination, a collection's own page and Follow: iOS's `CollectionsView`, the collection's part of `PostDetailView`, and `CollectionHeroActions`, with
their words; and what the viewer does to their own: `LocalCollectionsModel`, `CollectionWriteService`, `NewCollectionModel` and `NewCollectionSheet`. As on iOS a collection's name, description, cover, layout and order cannot be changed.

- **The destination** has three sections, each a list of its own with Home's holder and paging rules: My Collections, under the [Bookmarks](#bookmarks) card and with the
  viewer's picture; Followed Collections, the bookmarks that are collections; and Discover Collections, everybody's by popularity. A section loads, fails and shows ten more
  ("Show more") by itself. Only Discover says that it is empty. A page that failed leaves "Show more" to ask again, and pulling down asks for all of them.
- Its place is kept over a rotation, and after process death it returns to the row that was at the top when the first pages have it, else to the top.
- **A collection's page** is what its card opens anywhere, and a link to it. It is titled "Collection" and has the card, "Posts" with how many the collection names, and
  those posts in its order, all at once. What Nexus does not know is left out. It has no replies and no reply bar. The posts are cached for five minutes under the
  collection (`NexusRepository.fetchCollectionItems`).
- **Follow** is in the card on that page, for somebody else's collection. Following is saving it as a bookmark, so all of [Bookmarks](#bookmarks) holds for it, privacy
  included. The app's banner says how it ended, also when the page has been left.

- **The "Save post" sheet** lists the viewer's collections under Bookmarks: a check box each, "Load more" while Nexus has more, and what went wrong when they cannot be loaded;
  each opening asks again until they are there. The field under them makes a collection of that name, shown as Cards, that holds the post. What was typed survives a rotation
  and goes with the sheet.
- **New Collection** (`NewCollectionSheet`, `NewCollectionModel`) opens from "New" beside My Collections and the dashed card under them, once it is known whether the viewer has any: who
  has none sees the intro first. The form has a title, a description, the layout and a background image, with the specs' limits in code points. A save sends the cover first, then the
  collection, whose page then opens; the banner says "Collection created". The sheet cannot be closed meanwhile. A failure keeps the form and the cover. A cover that was stored
  before its collection was refused stays on the homeserver, as on iOS: the next try finds it there. The form is the login's (`CollectionCuration.form`): a rotation keeps it, and
  the end of the process does not, as on iOS. Nor does it write a draft.
- **Its cover** (`CoverPicker`) is one picture from the system's photo picker, taken in as an [attachment](#attachments): copied, prepared, and the copy deleted.
  A photo is drawn anew without metadata. A GIF goes up byte for byte, its comments included, as on iOS and as an attachment does, but unlike an attachment only when its first
  picture can be decoded. Only the prepared file is shown in the form and uploaded. A newer pick, "Remove image" and closing beat one still being prepared, whose file goes. Once the collection is
  stored its card draws the cover from the device for as long as `OwnPosts` keeps it.
- **A change of the members** (`CollectionWriteService.setMembership`) reads the newest version from the homeserver first, whatever Nexus or the app knows, and stores the next one
  with that member put in front or taken out. Everything else stays as it was read: what another client put in meanwhile, notes, a lock, and fields the app does not know. When
  the homeserver has the change already nothing is sent. A post is the same one under its 0.x and its v1 address. The specs' limits (`CollectionRules`: 100 members, a name of
  100 characters) are the crate's.
- **One write at a time.** All of a login's writes to collections, a deletion too, wait for the one before (`CollectionCuration`): of two at once, one would store the collection
  without what the other put in, and one still on its way would bring a deleted collection back. A row shows its spinner meanwhile and switches once the homeserver has it.
- **`OwnCollections`**, part of `OwnPosts`, is what was accepted, for the rest of the login: what each collection holds, on every card, list and page; those made and deleted; and
  for five minutes after a press how many collections hold a post, then Nexus's count again. A post taken out stays on the collection's page until its sheet closes.
- **The pill** of a card is iOS's: brand-coloured when the post is bookmarked or in a collection of the viewer's, plain when only others' hold it, with how many do. TalkBack reads
  "Save post (3)" and "Saved".
- **Delete** is in the card on the page of the viewer's own collection and asks first. The page closes when the deletion begins; a refused one brings the collection back and the
  app's banner says so. Its cover stays on the homeserver, as on iOS.

Where it departs from iOS: when a collection's refreshed post names other posts than the cached one did, they are asked for at once, where iOS shows the cached ones until
they are stale. The cover is prepared when it is picked, not when the form is saved, so a photo's original never waits on the disk, and a GIF over 5 MB or a picture that cannot be made small
enough is refused in iOS's words at once. It has to be a PNG, JPEG, GIF, WebP or HEIC, as an attachment. The form's buttons scroll with its fields, where iOS pins them over the keyboard. A failure of a section is read out by TalkBack. A write whose login has ended changes nothing, and what still waited for its turn is not sent.

Where nothing can be written there is no Follow, no Delete and no New Collection, and Collections stays "Coming soon".

Tests: `CollectionRulesTest`, `CollectionCurationTest`, `NewCollectionModelTest`, `CollectionPageTest`, `OwnCollectionPageTest`, `CollectionsDestinationTest`, `BookmarksTest` and `BookmarksListTest` (JVM), and
`SocialObjectsContractTest`, `CollectionsJourneyTest`, `OwnCollectionJourneyTest`, `NewCollectionJourneyTest` and `CoverPickerTest` (CI's emulator).

### What Nexus does not know yet

Nexus indexes a homeserver seconds to minutes late. `OwnPosts` is what the viewer did meanwhile, in memory and part of a login's
`Feed`: iOS's `LocalPostsModel`, `EditedPostsModel` and `DeletedPostsModel`. Each entry applies for 15 minutes at most, by the clock
when it is read; the viewer's [tags](#tagging), which are there too, for the whole login.

- **`PublishedPosts`** holds a published post as Nexus will report it, until a loaded list has it (`reconcile`). It goes on top of the
  recent-first lists without a tag that would admit it, a reply after the loaded ones. A count is Nexus's from before the
  earliest of them plus all of them, or Nexus's count now when that is higher. `record` is told the replies and reposts from before,
  and takes the viewer's own two counts from their cached profile, or from the post published before this one when that dropped the
  profile, where iOS then adds to Nexus's count and can count one twice. Where neither knew the counts, or the cached profile had
  the post already, each outstanding post can be counted twice in those two, until a list brings it or its 15 minutes are up, as on iOS.
  When the earlier of two reposts of one post is deleted before Nexus has either, it leaves the count of reposts, where on iOS its share
  stays; once its own entry has expired or a list brought it, the count is one too high here too, until the later entry goes.
  A known limit, as on iOS: when the viewer answers or reposts one post twice and Nexus has only the first of the two, the count is one
  too low until it has both.
- **`EditedPosts`** puts the new text on every copy indexed up to the moment the homeserver accepted the edit, a reposted one included.
  A later copy is Nexus's answer, and a tombstone always stays one.
- **`DeletedPosts`** acts before the request starts and takes it back when that fails or is cancelled. A post with replies, reposts or tags,
  the viewer's own that Nexus lacks included, stays as a tombstone; any other leaves the lists and its parent's and the viewer's
  counts. A second deletion of the same post sends nothing while the first is on its way.
  Two known limits, as on iOS: a deleted repost that Nexus had counted stays in the count until Nexus has followed, and a deleted
  reply that it had counted is taken off once more between then and the end of its entry, so the count reads one too low.

Recording drops the cached pages that show the old state (`NexusCache.remove`), in one step and only while the cache still has the
epoch of that login; iOS removes them one by one, whoever's the cache is by then. The old state can come back into the cache: a request
under way, or a new one while Nexus is still behind, stores it again, as on iOS. The overlays, not the cache, are what covers it. Once the login has ended (`NexusReader.isOpen`)
nothing is shown, recorded or dropped, and a post prepared in another login is not recorded, where iOS relies on its models
going away with their screen.

The screens ask it, and with nothing recorded they show the very objects Nexus gave:

- **Cards** take a post as Nexus gave it and show `OwnPosts.shown` of it and of the post it reposts (`LocalOwnPosts`): the edited text,
  then the counts, or a tombstone. So does what a reply answers, and an article on its own screen. Tags are untouched,
  so what is blurred stays blurred; whatever draws tags adds the viewer's own itself ([Tagging](#tagging)). The counts are worked out once, from Nexus's.
- **Home and a profile's lists** (`VisibleFeed`) put the new posts on top and leave out the deleted ones and those by muted authors, new
  ones included. The holder keeps only what Nexus gave, so the cursor, the end and the asking for the next page stay its own. A new
  post that arrives while the very top is shown is seen, as after a refresh; anywhere else the list stays where it is.
- **A post's own screen** puts new replies after the loaded ones and asks for the next page when the last loaded one is on screen. It
  opens a post Nexus does not know yet from the viewer's own copy, with "No replies yet." where the replies cannot be loaded, as on
  iOS. The post and its replies are asked for at once, so replies that fail first wait for the answer about the post: once Nexus has it,
  that is an error like any other. With every loaded reply deleted, the next page is asked for, with its spinner or its Try again.
  What a reply answers, which iOS does not show, falls back to that copy too. A post deleted elsewhere becomes the placeholder there.
- **The viewer's own profile** counts their new and deleted posts and replies.
- Each list tells `OwnPosts` what Nexus gave it (`reconcile`) in an effect. As on iOS, a post one list has brought then leaves another that
  was loaded before, until that one refreshes.

The composer records what is published and edited, and [`Composers.delete`](#the-more-menu-editing-and-deleting) what is deleted. Tests: `PublishedPostsTest`, `EditedPostsTest`, `DeletedPostsTest`, `OwnPostsTest`, `VisibleFeedTest`,
`PostDetailViewModelTest`, and `AccountFeedTest` for the end of a login (JVM); `OwnPostsJourneyTest` records into the synthetic feed
(emulator).

### Drafts

`ComposerDraftStore` keeps one `ComposerDraft` per account: what it is for (a post, or a reply or repost with that whole post, so that it
reopens without a request), the text, an article's title, the tags and the tag being typed. There is none of an edit and no photo or file in it. One file per account in
`noBackupFilesDir/composer-drafts`, written as the [viewer preferences](#viewer-preferences) are (`AccountFiles`, which both use).
A damaged draft, or one that names another account, counts as none. An explicit sign-out removes every draft after the preferences
and before the attachments and the cached feed; a login that ended by itself leaves it for the same account. The activation of another account removes it, as
it does everything kept for the one before; iOS keeps it. The composer over the synthetic feed keeps its own in `composer-drafts-synthetic`.

Tests: `ComposerDraftStoreTest`, and `AccountGraphTest` for the ends of a login.

## Attachments

`app.pubky.attachments` turns a picked photo or file into what a post uploads: iOS's `PubkyApp/Media/` and
`AttachmentIntake`. It uploads to the [real account's](#real-account) homeserver, or to the map of the debug build's synthetic feed.

**`AttachmentScratch`** is the drafts' files, in `noBackupFilesDir/attachments` under random names. A file is deleted when its
attachment is dropped (`remove`). `purge` empties the directory and also stops the copies under way. That works within one instance, so
there is one per process (`AttachmentScratch.of`). `PubkyApplication` purges it when the process starts, and `AccountGraph` at an
explicit sign-out, after the drafts and before the cached feed. A login that ends by itself leaves the files to whoever holds them.

**`AttachmentIntake`** takes a pick (`UriContent`) and answers with an attachment or a typed refusal.

- Only a `content:` address is accepted, and none that leads back into this app: its own provider, or an open file that lies in its
  private storage.
- The item is copied once, in 64 KiB parts, and made read-only. The copy stops one byte after the limit, whatever size the provider
  declared. A provider that fails, gives nothing or reports an error at the end of its pipe, and a full disk, are a failed load.
- A provider may never answer. The call runs on a thread the caller does not wait for once it is cancelled; a pipe is polled, so that
  thread ends too, and one stuck inside the provider ends when that lets it. Neither leaves a file. Four such calls run at once in the
  process, on threads beside those of `Dispatchers.IO`: providers that hang hold up later picks and nothing else.
- The checks are iOS's in its order: loaded, type, size. `AttachmentTypes` goes by the exact extension of the name, a photo by its first
  bytes. A document's name and declared size can refuse it before anything is copied, as on iOS. A picture under any allowed name is
  sanitized like a photo (20 MiB at most); any other file is kept byte for byte (100 MiB at most). An SVG or an animated WebP is
  refused, and so is a file that is empty.

**`PicturePreparer`** draws a picture anew with `ImageDecoder` (API 28) into an 8-bit sRGB bitmap and encodes that, so nothing but the
pixels reaches the output: no EXIF, GPS, XMP, IPTC, source profile or HDR gain map. Formats, edges, qualities and the 5 MiB limit are
iOS's; a GIF is copied unchanged. `Bitmap.compress` tags its output with a generic sRGB profile. The original is deleted once the
sanitized file exists.

- A JPEG, WebP or HEIC comes out upright. A PNG with an orientation of its own (`eXIf`, rare) comes out as it is stored, as the platform's
  decoder ignores that and every app that uses it shows the picture so.
- The decoder samples a large picture down while it reads it, up to 256 Mi pixels, by the size it declares. One it would hold whole may take
  about 256 MiB: 64 Mi pixels for WebP, HEIC and most interlaced PNGs, 32 Mi for an interlaced PNG with 16-bit colour, and for a progressive JPEG (or
  one with its components in separate scans) 64 Mi at 4:2:0 and 42 Mi at 4:4:4. More is refused, and so is one there is no memory for.

**A video from the photo library** is uploaded as an MP4 without its place, device and times, as on iOS (`VideoRemuxer`), or not at all.
`PickOrigin.PHOTO_LIBRARY_WITH_VIDEOS`, a post's, is the only origin that takes one; `PHOTO_LIBRARY`, for an article's cover and an avatar, takes a
picture and refuses a video by its bytes, whatever picker it came from.

- The first bytes say which way an item goes, never its provider: a picture by `PictureType`, MP4 and QuickTime to [`VideoCleaner`](#videos-of-the-photo-library).
  Anything else (WebM, AVI) is an unsupported type.
- In iOS's order: the size (the copy stops one byte after 100 MiB), the cleaning, and the size of the clean file. What was picked is deleted whatever came of it. Only
  the clean file can become the attachment, so a video that cannot be cleaned is refused; it never goes the way of a document.
- Over the limit it is "File exceeds the 100MB limit."; everything the cleaner refuses, a QuickTime video of an iPhone too, is "A file could not be loaded.", iOS's
  line for a video it cannot export.
- It gets a random name, as a picture does: a phone's own often holds the time of the recording. The provider is not asked for it.
- One video is cleaned at a time, off the main thread. Pictures and files do not wait for it.

Android's `MediaExtractor` and `MediaMuxer` cannot be relied on to clean a video, by their source (AOSP `MPEG4Writer.cpp` and `MPEG4Extractor.cpp`, read
from Android 9 to 16):

- Every MP4 the muxer writes gets a `com.android.version` tag with the phone's Android version, and on devices built so its manufacturer
  and model too (`addDeviceMeta`). No API turns it off.
- The timing depends on the version. Edit lists, which say when each track starts, are not applied to a video's times on Android 9 at
  all, on 10 only in part, and on none beyond their first entries, so picture and sound can drift apart. CI has one emulator, with the newest version.

An MP4 chosen as a document goes byte for byte, as on iOS and web.

**`AttachmentUploadService`** uploads them for one login: iOS's `MediaWriteService`, up to the post. `describe` asks the crate for every
address first (`MediaFiles`, over `v1_create_file_from_path`), so a file that cannot be described means no request at all. The post is
made with those addresses, `upload` stores the files, and the caller sends the post.

- Two uploads run at once, each an existence check and then a PUT. After a failure none starts, those under way are waited for, and
  the first failure in the order of the attachments is the result. What was stored stays for the next attempt.
- `rollback` is for a post the homeserver definitely refused. It deletes only the files the check found definitely absent (404 or 410): up to
  three DELETEs each, 500 ms and then 1 s apart, and a 404 is success. It answers the addresses that are gone.
- Attachments with the same bytes and type have one address, and are one upload and one rollback. iOS uploads each of them: two that
  start together can both find the file absent, PUT it at the same time and delete it twice.
- Everything runs through `SessionHolder.perform` for the login it was made for, so after a sign-out nothing more is sent, not even once the
  same account is back. What `describe` and `upload` answer names that login too, and a service for another refuses to upload it and
  rolls nothing of it back.

**`AttachmentPublisher`** joins the parts for one login: iOS's `MediaWriteService.publish` and `resend`. `publish` sanitizes the pictures, makes
the post, uploads the files, and sends the post and then its tags. What a failure means for the next try depends on how the post was answered:

| The post | Its files | The next try |
|----------|-----------|--------------|
| Was never sent: a picture that cannot be prepared, or a failed upload | What was stored stays | `publish`: a new post, uploaded again |
| Was definitely refused: a 4xx but 408, or a 507 | Those the check found absent are deleted (`rollback`) | `publish` |
| May be stored: no answer, a 408 or any other 5xx (`PostOutcomeUnknownException`) | Kept | `resend`: the same post, nothing uploaded, and nothing ever rolled back, whatever the answer |

A cancel sends nothing more and rolls nothing back. A 401 that the session may recover from comes without a status, as on iOS, and counts as
"may be stored": that can leave a file behind and never deletes one too many.

Two posts of one login can have the same file, and so the same address. A first try therefore has the publisher to itself from the first check of
its files until its post is answered and, if it was refused, rolled back; the next one waits. By then the file is gone, and the second uploads it,
or it is there, and the second never deletes it. An avatar waits for the same turn (`uploadAlone`), so that a refused post cannot take the avatar's
file away; a save can so wait for a large upload to end. This needs one publisher per login. iOS does not wait. Neither covers another device, or a
deletion whose answer was lost and that the homeserver carries out late.

### Picking and the composer's row

"Add image" opens iOS's two items: "Photo Library", the system's photo picker, and "Choose File", its document picker. Neither needs a
permission. It is not there in an edit, and off while a post is published and once ten are attached.

- **What can be picked.** Photo Library: pictures, HEIC among them, and videos (above); for an article's cover pictures alone. Choose File: every file is offered; JPEG, PNG, GIF and WebP
  pictures, MP4 and the other types of `AttachmentTypes` are taken, by the extension of the name, and anything else is refused, a `.heic` too.
- **`DraftAttachments`** is what a composer has. Each pick takes its place at once, as "Loading image" or "Loading file" ("Loading video" once an item of
  the photo library is copied and turns out to be one), and Post waits until
  every one is checked. What is refused leaves, and the line over the toolbar says why, one line to a reason with its count, as on iOS, and is announced. What
  was picked beyond ten is counted as such. The next pick or removal clears the line.
- **The row** has a tile for each, with its picture or its icon and name, and a button to remove it, 48 dp to touch. None can be
  removed while a post is published. A listener hears "Image 1 of 3", the file's name, "Loading …" and "Remove attachment".
  A video of the photo library is "Video 1 of 3": its random name is not said.
- **Trying again.** A failure keeps the text and the row. When the post may be stored, the next Post sends the same one and uploads nothing; a
  changed text, tag or row makes it a new one. A pick that was refused, or taken back while it loaded, changes nothing of it.
- **Its files** are deleted when one is removed, the draft is discarded or the login ends; those a running publish reads, once it has stopped.
- **Rotation.** The picker answers the activity, whichever that is by then, and the answer goes to the composer that asked, known by an id in the saved
  state; to no other, and once.
- **Process death.** A [draft](#drafts) has no attachments, as on iOS. When the system ends the process, also behind an open picker, the text
  comes back, the row is empty, and what the picker answers then is dropped. Nothing says so. A draft of attachments alone is
  gone, and no composer opens. The files left behind go at the next start.

**A new post shows its files from the device** (`LocalFiles`, iOS's `LocalPostsModel`): in Home, on its own screen, in the viewer and in the
players, for 15 minutes after it was published, also once Nexus has the post but not yet its files. The copies are deleted when a list
is loaded or a post published after that, and at the end of the login. When the time is up while a video plays in a
card, it starts again from the CDN, as on iOS. In the full-screen viewer it stops, and the next Play uses the CDN; iOS keeps its playback state there.
Content cannot lead to a file: the path goes beside the address, never in it, and `Pictures` and the player still refuse a `file:` address.
A file that is no picture, video or audio opens its CDN address in the browser, as on iOS, which fails until the CDN has it.

Where Android departs from iOS: a file's name is asked of its provider in the background, so a file that will be refused holds a place for a
moment, where iOS refuses it by name at once; the document picker does not grey out what is refused; "Choose File" has a file's icon; a phone
without the photo picker gets the system's document picker for it, which can return more than there is room for; a
phone without either says that the items could not be loaded. An empty file has a line of its own.

Tests: `ComposerAttachmentsTest`, `LocalFilesTest` and, for a sign-out during an upload, `AccountFeedTest` (JVM); `AttachmentsJourneyTest` (emulator, synthetic feed) from the picker's answer to the
published post, with files of the system's MediaStore; `ComposerScreenTest` for 320 dp with twice the text size. The system's pickers themselves
are not opened by a test, and nothing was tried with TalkBack speaking.

### Videos of the photo library

`VideoCleaner` makes an MP4 without place, device and times from a staged video: iOS's `VideoRemuxer`. `AttachmentIntake` hands it every video of the photo library (above).

It writes a new file instead of editing the copy, because that is easier to prove clean: no box is copied as it is, so the metadata that phones and apps
write has no way in. The output is made of constants, of numbers read from one field and written to another, of the decoder's configuration
(its header checked, its parameter sets told by type and length), and of the samples of the kept tracks. `Mp4File` reads boxes, `Mp4Movie` the movie and its tables, `SampleEntries`
the codecs, and `CleanMp4` writes: the movie first, then the samples in the order they had.

- **Kept:** one video track (H.264 or HEVC) and at most one of sound (AAC): every sample byte for byte, times, edit lists, sync samples, rotation, size, pixel shape,
  colour by number, HDR10 and Dolby Vision boxes, and the light around an iPhone's camera.
- **Not carried over:** everything else in the movie, its tracks and around them: `udta`, `meta`, `uuid`, XMP, padding, a trailer, other
  tracks, bytes of the media data that no kept track refers to, times of creation, names of handlers and encoders, the language, sample groups and
  dependency hints. A 360° video loses the `uuid` box that says so, and shows flat.
- **Refused as not known:** any other codec (AV1, H.263, AMR, Dolby Vision's own `dvh1`), an unknown box where the codec is described, an ICC profile, text in a codec's
  configuration (x265 puts its settings there), parameter sets that are only among the samples, a second video or sound, fragments, encryption, samples in another
  file, a changed speed, a matrix that is no quarter turn or mirror, and more than 524,288 samples, 32 tracks or 1024 boxes in one place. QuickTime (`.mov`) is refused as no MP4.
- **Refused as damaged:** a size, count or place that does not fit its box, the media data or the other tables, chunks that overlap (also with a dropped track's), a
  box there may be one of twice, a video without a picture, and video samples that are not whole units of their codec, each with a header and none empty.
- **Refused as contradictory:** a profile or level that the parameter sets do not have; colour, HDR, aperture and pixel shape outside the format's range; an edit or a
  composition offset beyond the track, a pause longer than the video, and a picture moved elsewhere than its turn needs. There is room for rounding: the longest sample or a
  tenth of a second, a second for a pause, 16 pixels. One empty sample among others stays: no recorder is known to write it, and it carries nothing.
- `moov` before or after `mdat`, several `mdat`, 64-bit sizes and `co64` are handled. Memory is bounded by the number of samples; the samples go through one 64 KiB buffer.
- It takes a staged file and never deletes it, as on iOS. The clean one is a read-only file of the scratch; after a refusal, a cancel or a purge there is none.

Known limits:

- **What is inside the encoded video and sound stays, as on iOS.** Encoders put messages (SEI) between the pictures: HDR10+ and Dolby Vision
  brightness, messages of Apple's encoder under an identifier of its own, and, in videos an app has encoded again with x264 or x265, that
  encoder's name and settings. The format allows any text there, and some drones and dashcams are reported to put positions in it.
- A video trimmed without encoding it again still holds the pictures its edit list hides. They are samples, and are kept.
- **Parameter sets are not read.** SPS, PPS and VPS belong to the encoded video too: bytes after the end of one stay.
- **What the tables call a sample is one, if nothing contradicts it.** In a damaged or a made-up file they can lead to other bytes. Sound has no structure to contradict
  them. A video's units are checked by length and header only, so bytes that begin like a unit pass, and so does a last unit whose end was replaced. No ordinary writer makes either.
- A message hidden on purpose in numbers that are valid, such as times or sizes, is not looked for.

`VideoCleanerTest` (JVM) builds files box by box: every kind of metadata with a marker that must not be in the output's bytes, every refusal, and
3000 files changed at random with a fixed seed. `VideoCleanerOnDeviceTest` (emulator) cleans a video of the platform's own encoder and muxer and compares what the
platform reads before and after, then plays it. `AttachmentIntakeTest`, `ComposerAttachmentsTest` (JVM) and `AttachmentsJourneyTest` (emulator, through the
MediaStore) follow one from the picker's answer to the bytes that are uploaded. No video of a real phone was tried, and no HDR one on a screen.

### Tests of the parts

`AttachmentPublisherTest` (JVM: the order, both kinds of failure, sending again, two posts with one file, a cancel and the login's end),
`AttachmentUploadServiceTest`, `AttachmentTypesTest` and `AttachmentIntakeTest` (JVM); `RustMediaFilesTest` (`rust-adapter`) and
`StagedUploadTest`, the descriptor from a path and what staging and hashing 100 MiB allocate; the testnet's `deleteLeavesNothing`, a real
upload and rollback; `StagingTest` over the platform's resolver and pipes and the system's
media store, with what staging 100 MiB allocates, and `PicturePreparerTest`, which reads the bytes of what would be uploaded (emulator).

## Migration gate

An account whose data is still in the 0.x layout is migrated to social v1 before the app may use it.
`app.pubky.migration` is iOS's `PubkyApp/Migration/`: the copying is the crate's (`run_social_v1_migration`), the
decisions are `MigrationGate`'s, step by step as `SocialMigrationModel`. The account engine runs it.

A sign-up skips steps 1 to 4, as on iOS: the account is only marked, without a screen, by the run of step 3 that stops at old data. Only if that run
finds some is the user asked. The run reads the flag itself, so a flag or old data that cannot be read is a run to retry (step 5), never a question. If an
update of this account was agreed to on this device before, the run goes on with it. The engine knows a sign-up from the attempt, which the saved
sign-in names too, so it still does after the app was killed while the wallet was open. Killed in the gate, the next launch is a restore as any other.

1. A record on this device that says "migrated" passes without a request.
2. The account's flag is read. A current one passes and is recorded. A refused grant ends the session. Any other
   failure is "not checked" on a restore; on a sign-in the gate goes on, and asks the user, because the run reads the
   flag again.
3. Unless the user agreed to an earlier run, the gate looks for old data. With none, the account is only marked,
   without a screen, by a run told to stop if it finds some after all. If that look fails, the account is treated as
   having old data.
4. With old data, or in doubt, the user is asked (`Confirm`) before anything is copied.
5. A run that could not reach everything, or ended without a report, is retried after 2, 5 and 15 seconds, then
   `Blocked` until the user retries. A full homeserver, one without private storage and an unexpected stop block at
   once.
6. `Summary` only when a run with a screen skipped items or dropped a profile picture or links.

Progress arrives on the crate's thread and is shown on the main thread, in order, the newest only when several wait.
What is still on its way when a run ends is dropped.

`signOutFromMigration` works in every stage. It cancels the gate's coroutine, which tells the crate to stop, and signs
out without waiting for that: a cancelled gate shows and records nothing more, and the session's object is freed once
the crate has let go of it. The old run may still finish the one request it was making.

**The record** (`MigrationRecordStore`): iOS's fields, as JSON, one file per account in `noBackupFilesDir/migration/`,
so it is left out of backups as the session is. It holds no secret. A damaged or unreadable one counts as none, as does
one whose revision does not fit iOS's `UInt32`, and a failed write is dropped: the flag on the homeserver decides, and
the cost is a check or a question asked again. An explicit sign-out removes every account's, a refused session none.

**Killed at any point**, the next launch restores the session and runs the gate again. An agreement is recorded before
the first run starts, so it goes on without asking; iOS records it only after a run has reported, so there an app
killed during the first run asks again. Killed at the summary, the account is signed in and the summary is not shown
again.

**The screen** is iOS's `SocialMigrationView`: `MigrationScreen` draws one stage and calls four actions,
`MigrationRoute` connects it to the engine, and the [account's screens](#account-screens) open it. Its copy is in `strings_migration.xml`. It scrolls
when a large font size needs it. System back is taken and does nothing: the way out is to sign out, where a stage offers
it. TalkBack is told of each new stage and step, and names the screen by the first stage only; the count can be read but is not announced. As on iOS, nothing keeps
the display awake.

Tests (`src/test/`): `MigrationGateTest` (every outcome, the retries on virtual time, late progress, a crate that is
slow to stop), `MigrationRecordStoreTest`, and `AccountEngineMigrationTest` (installation, refusals, sign-out in every
stage, callbacks, process death). They stand in for the crate, whose own tests cover what a run writes: nothing here
has migrated an account.
`MigrationScreenTest` (`src/androidTest/`) drives every stage and action of the screen, back, and twice the font size on
a small display.

## Viewer preferences

`ViewerPreferences` (`app.pubky.preferences`) knows whom the signed-in viewer muted, whether they blur moderated content,
whether a web link asks ["Leave Pubky?"](#leave-pubky) and which notifications they switched off, and changes all of it. A signed-in Home needs
the mutes and the blur before it may show anything. It is iOS's `PreferencesModel` and `PreferencesSyncService`, without `last_read`.
`AccountGraph` constructs it, as the engine's `AccountData`, and calls `load(login)` once signed in and
on each return to the front. The shell shows only
once it is `Known` for the signed-in account ([Account screens](#account-screens)).

### Reading

| Read | From |
|------|------|
| Settings | `/priv/app.pubky/v1/settings.json` through the session; only when that is missing, the public `/pub/pubky.app/settings.json`. The switches the app knows, `updatedAt` and `version` are understood; everything else in the file is kept as it is, to be written back. A missing field has its default (both on). What is not a JSON object is a failure. |
| Mutes | The names in `/priv/social/v1/mutes/`, all pages, with no 0.x fallback. No directory is no mutes. A name that is no pubky is ignored. |

| `state` | When |
|---------|------|
| `NotKnown` | No account, or its first read (or a retry) is still running and no copy of both halves was saved. |
| `Known` | Settings and mutes are both known. `isFresh` is false when the last read did not get both, or the first one is still running, and an earlier one stands in. |
| `Unavailable` | One of them could not be read and was never read before: withhold content, offer `retry()`. |

- A saved copy of both halves is known at once, before the homeserver is asked, as iOS starts from its store, and is replaced by the answer. It
  stays in use until an answer comes, however long that takes, so somebody muted elsewhere since can be seen until then. The 12 s below bound
  only the wait for an answer; the next return to the front asks again.
- A failed read is never "no mutes, blur on". An account that has neither file nor mutes does get that answer.
- Each half that was read replaces its saved half, whatever became of the other. Saved settings outlive the homeserver's only
  when they are strictly newer (iOS's and web's rule) or the homeserver has none. At the same stamp the homeserver's win, where iOS keeps and
  pushes its own. Two devices can reach the same stamp by themselves; a change made here
  and not sent goes on top of the homeserver's file then as well. Settings that are partly defaults nobody chose (`isWhole` is false: the account had no file yet, or an
  earlier build saved the copy and read less of the file), or of which only a part could be read from the file, are shown, and never win against a file that is there.
- The copy (`ViewerPreferencesStore`) is a JSON file per account in `noBackupFilesDir/viewer-preferences/`, replaced
  atomically. It names its pubky, and one that is damaged or another account's counts as none; one saved before the link setting was read means on. It holds no credential, so it
  is not encrypted. Changes not sent yet are in it too. Activating another account removes the others' copies, an explicit sign-out all of them; a refused grant
  leaves them.
- An answer counts only while its login is current, in the holder too, so a late one changes neither state nor disk. A
  refused grant ends the login through `SessionHolder.perform`; `AccountGraph` then clears the state in memory (`forget`).
- `NotKnown` lasts at most 12 s of coroutine time, as the [profile check](#profile-check). A half that has not answered by then
  counts as failed. Its request goes on, since a public read cannot be cancelled: a retry waits for the same one, and an answer that
  still comes is shown and saved while the login lasts.
- Once the login has ended, a refused grant included, nothing is known in memory and the policy blurs again.

### Changing

`set(setting, isOn)`, `setMuted(pubky, isMuted)` and `unmuteAll()` show at once (`state`) and save the copy; they do nothing unless the
state is `Known`. What went wrong is in `failure`, with whether the change was taken back (`isUndone`).

| Written | How |
|---------|-----|
| Settings | One `PUT` of the whole `/priv/app.pubky/v1/settings.json`, 0.6 s after the last change (iOS `pushDebounce`), with sorted keys |
| A mute | `PUT /priv/social/v1/mutes/<pubky>.json`, path and content from the shared crate |
| An unmute | `DELETE` of the crate's paths for it, the 0.x one first |

- **Settings are written only straight after they were read, on top of what was read.** A read that fails is followed by no write, and neither is a
  file that cannot be understood, or one whose `privacy` or `notifications` is no object, of which the other group is shown when the usual rules take the file, with this
  device's values for the one that cannot be read (its defaults, if none are known) and the unsent changes on top. A single switch with a value the app does not understand
  has its default here and keeps its value there until the viewer changes that switch. So nothing on the homeserver is replaced unseen: only the switches the viewer changed here are laid over its file, and `moderationBot` and members the app
  does not know go back as they came. One write at a time; what is changed meanwhile goes with the next one, except a switch set again to the very
  value the homeserver then refuses, which goes back with it.
- A change is stamped with the time, and always later than both files. Changes that were not sent (`unsent`) are saved with the copy and sent by the next sync, unless
  the homeserver's file has become newer meanwhile: then that one counts, as on iOS.
- **A refused settings change goes back** (a 4xx that repeating cannot help, or 507): the homeserver's value shows again. After any other failure the outcome is not known,
  or the homeserver was out of reach: the change stays and goes with the next sync. One whose answer alone was lost is recognised there and not sent twice.
- **A mute that fails goes back**, whatever the failure, as on iOS. Presses during a write are followed by another until the homeserver has the last choice.
  A mute never touches the settings' stamp.
- The listing is the truth except for people muted or unmuted since it was asked for, and those whose write was then open.
- An account with a settings file in neither place gets one with what is known here, at a sync, as on iOS. A failure of that, which the viewer did not ask for, is not shown.
- A sync is a `load`: after a sign-in or restore and at each return to the front. There is no other trigger for a reconnect, as on iOS.
- Everything runs in the login's own scope and is written as that login through `SessionHolder`: once it has ended nothing more is sent, shown or saved.
- Neither the state, the settings, the saved copy nor a failure prints a pubky or a value.

### Whom it serves

- `PreferencesPolicy` is the state as a feed's `ViewerPolicy`, in snapshot state. It blurs while nothing is known, but cannot
  name the muted then, so it is no permission to show a feed. The real account's feed uses it.

Tests (`src/test/`): `ViewerPreferencesReaderTest` (paths, the fallback, parsing), `ViewerPreferencesStoreTest`, and
`ViewerPreferencesTest` (failures and reconnect, restart, account switch, late answers, sign-out). `ViewerSettingsTest` has the exact bytes of the
file, `PreferenceChangesTest` the changes: two clients in turn over one homeserver, refusals, lost answers, offline and back, quick presses, an old listing, a login that ends during a write.
`ListAllPagesTest` in `rust-adapter` covers the paging, `SocialObjectsContractTest` a mute's paths and bytes from the real crate. [The testnet run](#the-account-against-a-testnet) reads both halves from a homeserver.

## Settings

`SettingsRoute` (`app.pubky.settings`) is iOS's `SettingsView`, opened by the bottom bar's Settings where the viewer can write; elsewhere that
destination is still "Coming soon". A bar of tabs, then the open tab's card, in iOS's order and words:

| Tab | Holds |
|-----|-------|
| Account | Sign out (a signed-in account only, at once, as on the own profile), Edit profile ([the form](#edit-profile)), "Backup your account", which opens Pubky Ring, and "Delete your account" ([below](#deleting-the-account)) |
| Platform notifications | Nine switches. They are only stored, for the other clients: as on iOS, the app's own [list](#notifications) leaves nothing out for them |
| Privacy and Safety | "Show confirmation before redirecting" ([Leave Pubky?](#leave-pubky)) and "Blur censored posts or profile pictures" ([Moderation and mutes](#moderation-and-mutes)); both count at once |
| Muted users | Everyone muted, by name, each opening their profile, with Unmute, then "Unmute all users" |
| FAQ | iOS's questions, each showing its answer when tapped, "Send feedback" ([the form](#feedback)), the User Guide and Support (Telegram), and the app's version |
| Terms of Service & Privacy | Both pages of pubky.app, and "Acknowledgements", the [licence notices](#licence-notices) |

- Every change is [`ViewerPreferences`](#changing)' to make. One that fails is told in the banner every failed write has, and the text says whether it was taken back or kept.
- The pages open in the browser, as the sign-in screen's do, without "Leave Pubky?", since the app names them itself.
- "Open Pubky Ring" finds Ring as a sign-in does ([Wallet hand-off](#wallet-hand-off)): the new app first, then the old one, with iOS's `pubkyring://`.
- The open tab survives a rotation, another destination and the end of the process. Profiles and Edit profile open on Settings' own back stack; a saved profile shows the
  viewer's own profile, as on iOS.
- Accessibility: each tab says its title and whether it is selected. A switch's whole row is one item, with its label, its role and its state. From one and a half times the text size on, Unmute stands under the person.

Where it departs from iOS:

- Under the FAQ none of the network diagnostics of iOS's debug build.
- The legal pages open in the browser, where iOS shows them in a sheet of its own; Back returns to the app. An open answer survives a rotation.
- A question says whether it is open as Android does (expanded, collapsed); on iOS it is "selected".
- "Acknowledgements" is here; the iPhone has it in iOS Settings > Pubky, which Android has no counterpart of.
- When Ring is missing or does not open, a notice says so, and for a missing one offers its Google Play page; iOS does nothing.
- The text for a failed mute says it was undone. iOS says it was kept on the device, although it takes it back.
- Before the synthetic feed has read its preferences, for a moment after the start, the tabs that need them are empty.

Covered by `SettingsJourneyTest`, `HelpAndLegalJourneyTest` and `AcknowledgementsJourneyTest` (emulator).

## Feedback

[Reporting a post](#reporting-a-post) shares all of this but what is said there. "Send feedback" under Settings' FAQ opens iOS's form (`app.pubky.support`): the viewer, a field, a counter once something is typed, and Send once
that is more than spaces, then "Feedback Received". It is there where the viewer can write, so not in the benchmark build.

- **What is sent** (`SupportService`) is one POST to `https://pubky.app/api/feedback`, the web app's own route, which files it in Pubky's support desk:
  the JSON `{pubky, comment, name}` and nothing else, so no cookie, session or credential. It goes through the client Homegate's messages do, which
  never repeats a request and follows no redirect; iOS's system client does follow them.
- **What comes of it.** A 2xx is sent. Otherwise the form shows the route's own `error`, else "Request failed with status <n>", and without an answer "Could not submit feedback.
  Try again."; the text stays, and the next tap is another message. After a lost answer the first may have arrived. A tap while one is on its way does nothing.
- **The name** is the one saved last in this login, else Nexus's, read when the form opens and once more by Send if that failed. Without one, "Could not load profile", and nothing is sent.
- **The field** holds 1,000 UTF-16 units and never cuts a character; the counter shows code points. What a keyboard is still composing is held to the limit
  when that ends, or by Send, as in [the composer](#the-composers-state).
- **Closing** with unsent text asks "Do you want to close it?". Neither Cancel nor Back does anything while the message is on its way.
- **It belongs to the login** (`Support`, part of `Composers`). A rotation keeps the form, its text and a message on its way. The end of the process drops them, as on iOS: the text
  is in no draft and not in Android's saved state. When the login ends the form goes, a message already on its way still arrives, and nobody is told of it.
- **Nothing made up reaches the real desk.** Only the [real account](#real-account) gets a `SupportService` over the network (`RealAccount`). The synthetic feed and the
  scripted account have `ScriptedSupport`, which answers in the process and names a host that never resolves; any other graph has none, and then there is no button. No test sends to pubky.app.

Differs from iOS: it covers the screen as the composer does, where iOS has a sheet; and iOS has a second way to it, a card in its discovery drawer, which Android does not have.

Tests: `SupportServiceTest`, `SupportFormTest`, `SupportTest` and `ScriptedSupportTest` (JVM); `FeedbackJourneyTest` and `HelpAndLegalJourneyTest` (CI's emulator).

### Reporting a post

"Report post" in the "More" menu of somebody else's post opens iOS's form: one of web's nine issues, then the reason, then "Report Sent" (`ReportModel`).

- **What is sent** is one POST to `https://pubky.app/api/report` with `{pubky, postUrl, issueType, reason, name}`; `postUrl` is the link the menu copies. Without an answer the form says
  "Could not submit report. Try again.".
- **Copyright Infringement** sends nothing. The form closes and `https://pubky.app/copyright` opens as any other link does, so after "Leave Pubky?" unless that is turned off.
- **As on iOS** there is no way back from the reason to the issue, Cancel and Back throw the reason away without asking, the counter always shows, and there is neither "Report user"
  nor a report from the viewer's own plain repost of a post.
- **For TalkBack** the issues are radio buttons in a group named "Issue types", and the buttons of the second step are "Cancel report" and "Submit report", or "Submitting report" meanwhile. A failure and the thanks are announced.

Tests: `ReportModelTest`, `PostMenuTest`, `PostActionsTest` and the four above (JVM); `ReportJourneyTest` (CI's emulator).

### Deleting the account

"Delete your account" at the end of Settings' Account tab opens a sheet that asks and, once confirmed, deletes everything the app keeps on the
viewer's homeserver, then signs out. It is iOS's `DeleteAccountModel` and `AccountDeletionService`, in iOS's words (`app.pubky.deletion`,
`strings_account_deletion.xml`). The account at the homeserver and the key stay: the key signs in again, to an account without a profile. It is there
wherever the viewer can write. Over the [synthetic feed](#synthetic-feed-debug) it empties the map in the process and closes. There is no account to sign out, but the made-up login ends as a real one: until the app is started again nothing more can be written.

- **What goes** (`AccountDeletionService`): every file under `/pub/pubky.app/`, `/pub/social/v1/`, `/priv/social/v1/` and `/priv/app.pubky/v1/`, and nothing else. All four are listed
  whole, and every address is checked, before the first DELETE: one that is not under the directory it was listed for, or could lead out of it (`..`), stops the deletion with nothing deleted. So does a
  listing that fails or breaks off.
- **Order**: by address, last first, as iOS and web, so that a tag goes before its post and a reply before its parent. Both `profile.json` go at the very end, the 0.x one and then the v1 one: as long as that is there the account
  opens as before, and a deletion that stopped can be repeated.
- **Each file** gets up to three DELETEs, 500 ms and 1 s apart; a 404 is done. A file that stays stops the deletion. Nothing is rolled back; the next try lists what is left.
- **The login**: every request goes through `SessionHolder.perform` as the login that confirmed. Once that has ended, by a sign-out or a refused grant, no DELETE is sent and no listing begun,
  and nothing goes out as the next login, of the same account or another. A listing of several pages that is already running can still ask for its next pages through its own, old session, as on iOS; nothing is
  deleted after it. The app then shows the sign-in screen, and no failure.
- **Other writes wait.** The deletion holds the lock of `ProfileWriteService` that every status, saved profile and first profile takes, the one of `CollectionWriteService` for every new collection, its cover and every post put into or taken out of one,
  and the one of `ViewerPreferences` for the settings file. A write under way
  ends first and is then listed. One asked for meanwhile waits until the login *has ended*, not only until the last DELETE, and then finds no login to write as, so nothing brings `profile.json` or `settings.json` back. The settings are held because a
  return to the front reads them and would send this device's when the homeserver has none. The collections are held because "Save post" can be closed while they are still being written, one after the other. After a failure those that waited go on, and the next try finds what they wrote.
  A saved feed needs no lock: its form is a window over Home that nothing closes while it writes, so nobody reaches Settings meanwhile.
- **That wait ends after 30 seconds**, for all three locks together (`AccountDeletionService.WAIT_LIMIT`), because a homeserver can take a write and never answer it, and nothing else ends one. Then nothing was listed or
  deleted, no lock is kept, and the sheet is back at its question with the usual failure. The limit is for the wait alone: once the deletion has begun nothing ends it by time, and a listing or DELETE of its own that is never answered holds it up, as on iOS.
- **It lives as long as the login's `Composers`**, not the screen: leaving the app or a rotation stops nothing. There is no foreground service, so Android may end the process in the background. Then the deletion has stopped, nothing says so at the
  next start, and the user starts it again; it goes on with what is left.
- **The sheet** is the shell's, over everything. While it runs, back, a tap beside it, a drag and TalkBack's dismiss do not close it, and both buttons are off. The confirming button counts "Deleting… N%"; a live region says the start and each
  quarter. A failure shows in the sheet for five seconds, or as long as an accessibility service asks for, and is read out.
- An error, a log and a `toString()` here name no address: an `AccountDeletionException` has a reason and nothing else.

Where it departs from iOS:

- The cache is not wiped first. That would end the login's reader for good, so that after a failure the app would be signed in and show nothing. The sign-out at the end wipes it.
- A listing whose cursor comes back, or whose later page is a 404, is a failure ([`listAll`](#grant-client-and-session-holder)); iOS takes what it has for the whole.
- An address is also refused for a `.` or `..` segment, encoded or not, or a control character. iOS checks the directory's prefix and that something follows it.
- Settings and collections wait too, and the wait for other writes has a limit. On iOS a settings sync, or a post still being put into a collection, can land after its file was deleted.
- iOS asks for background time and reports a failure when that runs out; see above.
- The failure stands above the question instead of over it, so that it covers nothing in large text.

As on iOS and web, a write outside those locks that was already on its way when the deletion began (a mute, a bookmark, a follow, a tag, the read mark of the notifications, the picture of a profile being saved) can land after its directory was listed and stay. So can any request whose answer
was lost and which the homeserver carries out late. Nexus keeps a deleted post that others answered or tagged as a placeholder.

Tests: `AccountDeletionServiceTest` (addresses, order, attempts, progress, a login that ends), `AccountDeletionTest` (the sheet's states), `AccountDeletionGraphTest` (over the account's own engine, preferences and profile: the sign-out, a retry, writes that race it, another account), `ProfileWriteServiceTest`, `CollectionCurationTest` (a cover on its way),
`DeleteAccountJourneyTest` (CI's emulator) and `deleteAccount` in [the testnet run](#the-account-against-a-testnet).

## Never committed

`local.properties`, keystores and signing properties, `build/` and `.gradle/` output, `rust-adapter/generated/`,
generated UniFFI bindings (`uniffi/`), and native libraries (`jniLibs/`, `*.so`). `../.gitignore` lists them.
