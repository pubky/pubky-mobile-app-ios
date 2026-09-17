# Pubky App iOS

Native SwiftUI iPhone app for Pubky. This milestone delivers **Sign in with Pubky Ring → approve → return → see
your pubky, name and avatar**, with Keychain session persistence and sign-out, on top of the pinned, unmodified
[`pubky-core-ffi`](https://github.com/pubky/pubky-core-ffi) cookie auth flow.

## Requirements

- Xcode 26.6 with the iOS 26.5 platform installed (simulator runtime and device support).
- iOS 17.0 or later on the device / simulator.
- A physical iPhone with [Pubky Ring](https://pubkyring.app/) installed for the end-to-end sign-in; the simulator
  can build and run every screen through debug fixtures but cannot open Ring.
- [XcodeGen](https://github.com/yonaskolb/XcodeGen) only if you change `project.yml` (`brew install xcodegen`).
- Rust via [rustup](https://rustup.rs) to build `PubkyAppSpecsKit` (`bootstrap.sh` adds the iOS targets).

## Clean checkout, in this order

```sh
git clone <this repo> pubky-app-ios && cd pubky-app-ios
scripts/bootstrap.sh                 # fetch + verify the pinned SDK artifacts (~125 MB)
cp Config/Local.xcconfig.example Config/Local.xcconfig   # then set DEVELOPMENT_TEAM (device builds only)
open PubkyApp.xcodeproj
```

`scripts/bootstrap.sh` downloads `bindings/ios` from `pubky/pubky-core-ffi` at the revision in `Dependencies.lock`,
places it under the git-ignored `Packages/PubkyCoreKit/Vendor/`, and refuses to continue if any SHA-256 differs.
Until it has run, the `PubkyCoreKit` package cannot resolve and the project does not build. With a local checkout of
the FFI repo you can skip the network: `scripts/bootstrap.sh --from-local ../pubky-core-ffi`.

The second package, `PubkyAppSpecsKit` (write-object builders from the `pubky-app-specs` crate), is built by the
same `bootstrap.sh` run from `rust/pubky-app-specs-ffi/` and vendored into the ignored
`Packages/PubkyAppSpecsKit/Vendor/`. That step needs Rust (`rustup`; the script adds the iOS targets) and takes a
couple of minutes the first time. `SKIP_SPECS_KIT=1 scripts/bootstrap.sh` skips it. The framework is deliberately
**dynamic** and built with the same UniFFI version as pubky-core-ffi (0.25.3); see `docs/architecture.md` for why.
To track a new `pubky-app-specs` release, bump the version in `rust/pubky-app-specs-ffi/Cargo.toml` and rerun.

## Build and test

```sh
# App + unit tests + UI tests on a simulator
xcodebuild -project PubkyApp.xcodeproj -scheme PubkyApp \
  -destination 'platform=iOS Simulator,name=iPhone 17 Pro' test

# UniFFI contract smoke test inside the SDK package
xcodebuild -project PubkyApp.xcodeproj -scheme PubkyCoreKit \
  -destination 'platform=iOS Simulator,name=iPhone 17 Pro' test

# Live contract checks: real Nexus + homeserver reads for a public account (network required).
# Run before a device build; not part of the PubkyApp scheme. Override the account with
# PUBKY_LIVE_ACCOUNT in the scheme's environment.
xcodebuild -project PubkyApp.xcodeproj -scheme PubkyAppLive \
  -destination 'platform=iOS Simulator,name=iPhone 17 Pro' test

# Device build of the app and its tests (does not run them)
xcodebuild -project PubkyApp.xcodeproj -scheme PubkyApp \
  -destination 'generic/platform=iOS' build-for-testing
```

Debug builds accept `-uiFixture <signedOut|waiting|finishingPrevious|error|restoring|authenticated|restored>` as a
launch argument to select a scripted journey with fake SDK, Keychain and Nexus; release builds contain no fixture
path. The XCUITests in `PubkyAppUITests` use these fixtures.

## Layout

```
project.yml                 XcodeGen spec; regenerate PubkyApp.xcodeproj with `xcodegen generate`
Config/                     Shared.xcconfig (committed) includes Local.xcconfig (ignored, team id)
scripts/bootstrap.sh        SDK fetch + verification (Dependencies.lock = revision + SHA-256 per artifact), then specs build
rust/pubky-app-specs-ffi/   UniFFI crate over pubky-app-specs; build_ios.sh produces PubkyAppSpecsKit's framework
Packages/PubkyCoreKit/      Swift 5-mode package wrapping the vendored pubky-core-ffi xcframework and bindings
Packages/PubkyAppSpecsKit/  Swift 5-mode package wrapping the vendored pubky-app-specs dynamic framework
PubkyApp/                   App target (Swift 6 language mode, strict concurrency)
  App/                      @main, dependency wiring
  SDK/                      PubkySDKClient, LivePubkySDKClient, execution lanes, SDKResponseDecoder
  Auth/                     PubkyAuthService, x-callback URL builder, callback validation, deadline clock
  Session/                  SessionStore, KeychainSessionStore, InMemorySessionStore
  Nexus/                    Nexus models, endpoints, client, TTL cache, local-first repository
  Profile/                  ProfileService (Nexus details + avatar URL)
  Model/                    AppSessionModel state machine, HomeTimelineModel, PostDetailModel
  DesignSystem/             Figma tokens: fonts, spacing, button styles
  Views/                    SwiftUI screens (sign-in, home timeline, post detail, profile, states)
  Debug/                    #if DEBUG fakes and -uiFixture journeys
PubkyAppTests/              Swift Testing unit tests (app-hosted; includes the real-Keychain test)
PubkyAppUITests/            XCUITest journeys
docs/                       Architecture notes and the device acceptance record
```

See [`docs/architecture.md`](docs/architecture.md) for how sign-in works, why the await is lazy, and the
limitations inherited from the pinned SDK. [`docs/acceptance.md`](docs/acceptance.md) is the physical-iPhone
acceptance record.

## Bumping the SDK pin

1. Edit the `revision` line in `Dependencies.lock` to the new `pubky-core-ffi` commit.
2. `rm -rf Packages/PubkyCoreKit/Vendor && scripts/bootstrap.sh --write-lock` (or `--from-local <checkout> --write-lock`).
3. Run the `PubkyCoreKit` scheme tests (UniFFI contract gate) on a simulator and `build-for-testing` for a device.
4. Re-verify the revalidation error strings in `RevalidationFailure` against the new `src/lib.rs`
   (`revalidate_session`), and the response shape `[error.to_string(), payload]` in `src/utils.rs`.
5. Update `THIRD_PARTY_NOTICES.md` if the upstream license changed, then commit `Dependencies.lock`.

## License

Application code: see the repository license. Vendored SDK artifacts: see `THIRD_PARTY_NOTICES.md`.
