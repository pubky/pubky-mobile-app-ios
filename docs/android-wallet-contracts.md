# Android wallet contracts: Pubky Ring and Bitkit

What the Android app can rely on when it hands a sign-in or sign-up to Pubky Ring or Bitkit on Android: the wallets'
application IDs, the links they accept, whether they return to the app, and what the app's manifest needs. The Android
plan ([`android-plan.md`](android-plan.md), M1) requires these facts before M3. The product decisions M3 builds on are
under "Decisions"; what is still undecided is under "Open questions".

**Scope of these results.** Every fact below comes from reading the wallets' public source at the commits listed under
"Sources", on 21 December 2026, plus the web app at the parity baseline and Android's platform documentation. Nothing
here was run: no wallet was installed and no link was opened on an emulator or a phone. What only a run can show is listed
under "Not verified", with the check M3 has to make. When a wallet's source and this file disagree, the source wins: fix
this file.

## Sources

| Source | Version read | Commit |
|--------|--------------|--------|
| [pubky/pubky-ring](https://github.com/pubky/pubky-ring) | `v2.1`, the latest release (25 November 2026), `versionName "2.1"`, `versionCode 32` | [`5265013`](https://github.com/pubky/pubky-ring/tree/526501341d4b10c7af0208bb68f333cb8cfe93e0) |
| pubky/pubky-ring `main` | Checked for changes since `v2.1` | [`95c0ba9`](https://github.com/pubky/pubky-ring/tree/95c0ba9559ad486d485a91f60502d72908186ab8) (18 December 2026) |
| [synonymdev/bitkit-android](https://github.com/synonymdev/bitkit-android) | `v3.2.1`, the latest release (21 December 2026), `versionName "3.2.1"`, `versionCode 202` | [`6f354e0`](https://github.com/synonymdev/bitkit-android/tree/6f354e028cc965eedc1db552b87f30a93c3bbdba) |
| synonymdev/bitkit-android `master` | Checked for changes since `v3.2.1` | [`3277459`](https://github.com/synonymdev/bitkit-android/tree/3277459f10ce27da433f34a054e92da3527194e0) (21 December 2026) |
| [facebook/react-native](https://github.com/facebook/react-native) | `v0.88.1`, the version Ring `v2.1` pins in `package.json` (the commit the tag points to) | [`c30b7f8`](https://github.com/facebook/react-native/tree/c30b7f86850d47422637a64c70508e7411dbd8ea) |
| Web app (`pubky/pubky-app`) | The parity baseline in [`workspace.toml`](../workspace.toml) | [`86298dd`](https://github.com/pubky/pubky-app/tree/86298ddaece3e67ee130c9a9a6379eb42f285bb4) |

Neither wallet's Android pubky-auth contract changed between the release and the branch head: on Ring, `main` adds a
passkey credential provider but leaves the deep-link intent filter, the link parser and the callbacks as they were;
on Bitkit, the manifest, `PubkyAuthHandlerRegistrar.kt` and `PubkyAuthRequest.kt` are identical and only the version
lines in `app/build.gradle.kts` differ.

Links to wallet files below are pinned to the release commits (`RING` = pubky-ring at `5265013`, `BITKIT` =
bitkit-android at `6f354e0`).

## Summary

| Wallet | Application ID | Links it opens on Android | Returns to the app? | Notes |
|--------|----------------|---------------------------|---------------------|-------|
| Pubky Ring | `to.pubky.ring` (release and debug; no suffix) | `pubkyauth://` with any host (including `signin_grant` and `signup_grant`), and `pubkyring://` | **Yes, if asked.** It opens the link's `x-success`, `x-cancel` or `x-error` URL. Without them it stays open and the user switches back by hand. | Ring's own code expects a replacement Android app, `app.pubkyring`, that is not on Google Play yet. Release APKs are ARM only. |
| Bitkit | `to.bitkit` (store and GitHub release). Builds from source: `to.bitkit.dev` (regtest), `to.bitkit.tnet` (testnet). No debug suffix. | `pubkyauth://signin_grant` and `pubkyauth://signup_grant`, **only while** Paykit is on and Bitkit holds a pubky's secret key. `pubkyauth://signup`, `direct_signup`, `signup_grant` and `pubkyring://signup` only while Paykit is on and Bitkit has no pubky. **Not** `bitkit://pubky-auth/signin`. | **No.** It ignores x-callback parameters, shows its own success state and stays open. The user switches back by hand. | The iOS `bitkit://pubky-auth/signin` rewrite does not apply to Android. |

## Pubky Ring on Android

### Application ID

- `applicationId "to.pubky.ring"` with no `applicationIdSuffix` on any build type, so debug and release builds share
  it ([RING `android/app/build.gradle:105`](https://github.com/pubky/pubky-ring/blob/526501341d4b10c7af0208bb68f333cb8cfe93e0/android/app/build.gradle#L105),
  build types at [`:140`](https://github.com/pubky/pubky-ring/blob/526501341d4b10c7af0208bb68f333cb8cfe93e0/android/app/build.gradle#L140)).
  A Ring built locally replaces an installed store build only if it has the same signature, so an emulator gets one
  or the other.
- Ring's README links Google Play as `details?id=to.pubky.ring`
  ([RING `README.md:9`](https://github.com/pubky/pubky-ring/blob/526501341d4b10c7af0208bb68f333cb8cfe93e0/README.md#L9)).
  That listing answered HTTP 200 on 21 December 2026.
- **A replacement app ID is announced in Ring's code.** `v2.1` names `to.pubky.ring` the *legacy* Android ID
  ([RING `src/hooks/useReplacementRelease.ts:6-8`](https://github.com/pubky/pubky-ring/blob/526501341d4b10c7af0208bb68f333cb8cfe93e0/src/hooks/useReplacementRelease.ts#L6-L8)).
  It shows a "move your identities to the new app" sheet once the latest GitHub release carries an APK named
  `pubky-ring-app.pubkyring-*.apk`. The sheet links Google Play `details?id=app.pubkyring`
  ([RING `src/sheets/LegacySunsetSheet.tsx:11`](https://github.com/pubky/pubky-ring/blob/526501341d4b10c7af0208bb68f333cb8cfe93e0/src/sheets/LegacySunsetSheet.tsx#L11)).
  On 21 December 2026 the `v2.1` release has no such asset, and that Play listing answered HTTP 404. `app.pubkyring`
  is Ring's iOS bundle ID today. The Android build still sets `to.pubky.ring`, on `main` too, so the replacement's
  ID is announced in code but not released.
- `minSdkVersion = 24`, `targetSdkVersion = 36`
  ([RING `android/build.gradle:4-6`](https://github.com/pubky/pubky-ring/blob/526501341d4b10c7af0208bb68f333cb8cfe93e0/android/build.gradle#L4-L6)).
- Release APKs on GitHub are `app-arm64-v8a-release.apk`, `app-armeabi-v7a-release.apk` and
  `app-universal-release.apk`. The universal APK also carries only the two ARM ABIs, because
  `reactNativeArchitectures=armeabi-v7a,arm64-v8a`
  ([RING `android/gradle.properties:31`](https://github.com/pubky/pubky-ring/blob/526501341d4b10c7af0208bb68f333cb8cfe93e0/android/gradle.properties#L31)).
  Ring's own E2E job builds for an `x86_64` API 36 emulator from source
  ([RING `.github/workflows/android-e2e.yml:46-56`](https://github.com/pubky/pubky-ring/blob/526501341d4b10c7af0208bb68f333cb8cfe93e0/.github/workflows/android-e2e.yml#L46-L56)).

### Links it opens

One exported, `singleTask` `MainActivity` with a `VIEW` + `DEFAULT` + `BROWSABLE` filter for the schemes `pubkyring` and
`pubkyauth`, with no host or path restriction
([RING `android/app/src/main/AndroidManifest.xml:34-53`](https://github.com/pubky/pubky-ring/blob/526501341d4b10c7af0208bb68f333cb8cfe93e0/android/app/src/main/AndroidManifest.xml#L34-L53)).
No App Links (`https`) are declared.

The parser ([RING `src/utils/inputParser.ts`](https://github.com/pubky/pubky-ring/blob/526501341d4b10c7af0208bb68f333cb8cfe93e0/src/utils/inputParser.ts))
does the following:

- Normalises `pubkyring://pubkyauth://…`, `pubkyring://signin?…` (and `signup`, `direct_signup`) and a trailing `/`
  before `?` to `pubkyauth://<route>?…` ([`:269-299`](https://github.com/pubky/pubky-ring/blob/526501341d4b10c7af0208bb68f333cb8cfe93e0/src/utils/inputParser.ts#L269-L299)).
  It then parses the link with the Pubky SDK's `parseDeepLink` (`@synonymdev/react-native-pubky` 0.15.0).
- `signin` and `signin_grant` need `relay`, plus either `secret` or, for grants, `af=v1` (signed approval) with `epk`
  ([`:259-267`](https://github.com/pubky/pubky-ring/blob/526501341d4b10c7af0208bb68f333cb8cfe93e0/src/utils/inputParser.ts#L259-L267)).
  `caps` is passed through. Grants carry `cid` (client ID) and `cpk` (client public key)
  ([RING `src/utils/actions/signupAction.ts:63-82`](https://github.com/pubky/pubky-ring/blob/526501341d4b10c7af0208bb68f333cb8cfe93e0/src/utils/actions/signupAction.ts#L63-L82)).
- `signin_grant` may name the only pubky allowed to approve it with `spk` (z-base-32, at most once). With `spk`, Ring
  opens that pubky or refuses the request
  ([RING `src/utils/expectedSigner.ts`](https://github.com/pubky/pubky-ring/blob/526501341d4b10c7af0208bb68f333cb8cfe93e0/src/utils/expectedSigner.ts)).
- `signup` and `signup_grant` need `hs` (the homeserver's public key). `st` (signup token) is optional: Ring passes
  `signup_token ?? ''` to the homeserver
  ([`:331-372`](https://github.com/pubky/pubky-ring/blob/526501341d4b10c7af0208bb68f333cb8cfe93e0/src/utils/inputParser.ts#L331-L372)).
  Whether a homeserver accepts an empty token is that homeserver's policy.
- x-callback parameters `x-success`, `x-error`, `x-cancel` and `x-source` are read from the still-encoded query and
  decoded once. A legacy `callback` stands in for `x-success`
  ([`:197-238`](https://github.com/pubky/pubky-ring/blob/526501341d4b10c7af0208bb68f333cb8cfe93e0/src/utils/inputParser.ts#L197-L238)).
  `parseInput` also decodes the whole link up to three times before parsing. That is why the iOS app's callbacks carry
  one query parameter and no `&` ([`architecture.md`](architecture.md), "Sign-in: the grant flow"). The JavaScript is
  shared, so the same rule holds on Android.

### Does it return to the app?

Yes, through the x-callback URLs the link carries. Nothing is sent when the link carries none.
([RING `src/utils/xCallback.ts`](https://github.com/pubky/pubky-ring/blob/526501341d4b10c7af0208bb68f333cb8cfe93e0/src/utils/xCallback.ts),
[RING `src/screens/ConfirmAuth.tsx:135-226`](https://github.com/pubky/pubky-ring/blob/526501341d4b10c7af0208bb68f333cb8cfe93e0/src/screens/ConfirmAuth.tsx#L135-L226),
[RING `src/utils/actions/authAction.ts:111-175`](https://github.com/pubky/pubky-ring/blob/526501341d4b10c7af0208bb68f333cb8cfe93e0/src/utils/actions/authAction.ts#L111-L175)). There are two
paths. Normally Ring shows a confirmation sheet. With auto-auth turned on in Ring, it skips the sheet: there is no
fade delay, no deny or timeout, and therefore no `x-cancel`.

| Event in Ring | Opens |
|---------------|-------|
| Approval succeeded | `x-success`. On the sheet, after its fade (`FADE_DURATION + 300` ms); with auto-auth, at once |
| On the sheet only: the user denies, dismisses it (including Android Back, through `beforeRemove`), or 60 s pass without approval (`CONFIRM_AUTH_TIMEOUT_MS`) | `x-cancel` |
| `performAuth` returned an error | `x-error` with `errorCode=AUTH_FAILED&errorMessage=…` appended. On the sheet, **not** for a `DeviceAuthError` (a failed or cancelled device check such as the biometric prompt): Ring shows a toast, or nothing when cancelled, and opens no callback ([`ConfirmAuth.tsx:184-193`](https://github.com/pubky/pubky-ring/blob/526501341d4b10c7af0208bb68f333cb8cfe93e0/src/screens/ConfirmAuth.tsx#L184-L193)). With auto-auth, every error opens it. |
| Approval threw (on the sheet) | `x-error` with `errorCode=AUTH_ERROR&errorMessage=…` |
| Sign-up paths | `x-error` with `OFFLINE`, `SIGNUP_FAILED` or `SIGNUP_ERROR` ([RING `src/utils/actions/signupAction.ts`](https://github.com/pubky/pubky-ring/blob/526501341d4b10c7af0208bb68f333cb8cfe93e0/src/utils/actions/signupAction.ts)) |

Ring does not check the callback's scheme or host. It opens whatever URL it was given with React Native's
`Linking.openURL`, and swallows a failure. On Android, `openURL` starts an implicit `ACTION_VIEW` intent. It adds
`FLAG_ACTIVITY_NEW_TASK` whenever the resolved package is not Ring itself, which includes when Ring cannot see the target
under package visibility
([react-native `IntentModule.kt:117-133`, `:255-279`](https://github.com/facebook/react-native/blob/c30b7f86850d47422637a64c70508e7411dbd8ea/packages/react-native/ReactAndroid/src/main/java/com/facebook/react/modules/intent/IntentModule.kt#L255-L279)).
Ring declares no `<queries>` for our app, and does not need any: `startActivity` with an implicit intent is not filtered by
package visibility.

As on iOS, a callback is only navigation. Ring publishes the approval to the relay before it opens `x-success`, so the
approval may still be in flight when the callback arrives. Only the relay's approval establishes identity.

## Bitkit on Android

### Application ID

- `applicationId = "to.bitkit"`, `minSdk = 28`
  ([BITKIT `app/build.gradle.kts:191-192`](https://github.com/synonymdev/bitkit-android/blob/6f354e028cc965eedc1db552b87f30a93c3bbdba/app/build.gradle.kts#L191-L192)).
  One flavour dimension, `network`, sets the suffix: `dev` → `to.bitkit.dev` ("Bitkit Regtest"), `mainnet` → `to.bitkit`,
  `tnet` → `to.bitkit.tnet` ("Bitkit Testnet") ([`:205-227`](https://github.com/synonymdev/bitkit-android/blob/6f354e028cc965eedc1db552b87f30a93c3bbdba/app/build.gradle.kts#L205-L227)).
  No build type adds a suffix, so `mainnetDebug` is also `to.bitkit`.
- Google Play `details?id=to.bitkit`
  ([BITKIT `app/src/main/java/to/bitkit/env/Env.kt:237`](https://github.com/synonymdev/bitkit-android/blob/6f354e028cc965eedc1db552b87f30a93c3bbdba/app/src/main/java/to/bitkit/env/Env.kt#L237)).
  That listing answered HTTP 200 on 21 December 2026. The `v3.2.1` GitHub release ships only `mainnet` APKs, for
  `arm64-v8a`, `armeabi-v7a`, `x86_64` and universal, with `SHA256SUMS.txt`.
- The web app sends Android Bitkit links to `to.bitkit`, or to `to.bitkit.dev` on its staging deployment ("Staging pairs
  with the regtest Bitkit build")
  ([web `src/libs/deeplink/deeplink.ts:10-13`](https://github.com/pubky/pubky-app/blob/86298ddaece3e67ee130c9a9a6379eb42f285bb4/src/libs/deeplink/deeplink.ts#L10-L13)).

### Links it opens, and when

`MainActivity` (exported, `singleTask`) declares a `VIEW` filter for `bitkit`, `slash`, `slashauth`, `bitcoin`,
`lightning`, `lnurl*` and other schemes. It does not declare `pubkyauth`
([BITKIT `app/src/main/AndroidManifest.xml:151-172`](https://github.com/synonymdev/bitkit-android/blob/6f354e028cc965eedc1db552b87f30a93c3bbdba/app/src/main/AndroidManifest.xml#L151-L172)).
Pubky links reach Bitkit only through two `activity-alias`es that ship **disabled**
([`:213-252`](https://github.com/synonymdev/bitkit-android/blob/6f354e028cc965eedc1db552b87f30a93c3bbdba/app/src/main/AndroidManifest.xml#L213-L252)):

| Alias | Filters | Enabled when |
|-------|---------|--------------|
| `.ui.MainActivityPubkyAuth` | `pubkyauth`, hosts `signin_grant` and `signup_grant` | Paykit UI on **and** Bitkit has a pubky **and** Bitkit holds that pubky's secret key itself |
| `.ui.MainActivityPubkySignup` | `pubkyauth`, hosts `signup`, `direct_signup` and `signup_grant`; `pubkyring`, host `signup` | Paykit UI on **and** Bitkit has no pubky |

`PubkyAuthHandlerRegistrar` flips the aliases with `setComponentEnabledSetting` as that state changes
([BITKIT `app/src/main/java/to/bitkit/services/PubkyAuthHandlerRegistrar.kt:52-74`, `:110-114`](https://github.com/synonymdev/bitkit-android/blob/6f354e028cc965eedc1db552b87f30a93c3bbdba/app/src/main/java/to/bitkit/services/PubkyAuthHandlerRegistrar.kt#L52-L74)).
"Paykit UI on" means the build did not set `PAYKIT_UI_DISABLED` (default `false`,
[`app/build.gradle.kts:84`](https://github.com/synonymdev/bitkit-android/blob/6f354e028cc965eedc1db552b87f30a93c3bbdba/app/build.gradle.kts#L84))
and the in-app Paykit setting is on (default `true`,
[`SettingsStore.kt:55`](https://github.com/synonymdev/bitkit-android/blob/6f354e028cc965eedc1db552b87f30a93c3bbdba/app/src/main/java/to/bitkit/data/SettingsStore.kt#L55)).
So, on Android:

- An installed Bitkit is not always a Bitkit that can sign in. A Bitkit with no pubky, with Paykit off, or with a pubky
  whose key it does not hold (one it reads from Ring) has no enabled `signin_grant` handler. What a request that still
  reaches Bitkit through its scanner gets depends on which condition fails:
  - **Paykit off:** a generic scan error ("decoding" title, generic description), with no Pubky-specific message
    ([BITKIT `AppViewModel.kt:6140-6155`](https://github.com/synonymdev/bitkit-android/blob/6f354e028cc965eedc1db552b87f30a93c3bbdba/app/src/main/java/to/bitkit/viewmodels/AppViewModel.kt#L6140-L6155)).
  - **No pubky loaded yet:** a separate branch. The approval sheet opens only when Bitkit can read the identity of the
    key it stores itself (`localIdentityPublicKey()`: a saved session and a local secret key, never for a Ring-sourced
    identity) ([`:11399-11403`](https://github.com/synonymdev/bitkit-android/blob/6f354e028cc965eedc1db552b87f30a93c3bbdba/app/src/main/java/to/bitkit/viewmodels/AppViewModel.kt#L11399-L11403),
    [`PubkyRepo.kt:2049-2059`](https://github.com/synonymdev/bitkit-android/blob/6f354e028cc965eedc1db552b87f30a93c3bbdba/app/src/main/java/to/bitkit/repositories/PubkyRepo.kt#L2049-L2059)). Otherwise it
    shows a toast ([`:11430-11446`](https://github.com/synonymdev/bitkit-android/blob/6f354e028cc965eedc1db552b87f30a93c3bbdba/app/src/main/java/to/bitkit/viewmodels/AppViewModel.kt#L11430-L11446)):
    - "Pubky Identity Required" when there is no identity at all;
    - "Couldn't Load Your Pubky Profile" when an identity exists but cannot be loaded.

    The exact wording is in [BITKIT `app/src/main/res/values/strings.xml:901-906`](https://github.com/synonymdev/bitkit-android/blob/6f354e028cc965eedc1db552b87f30a93c3bbdba/app/src/main/res/values/strings.xml#L901-L906).
  - **A pubky whose key Bitkit does not hold:** the toast "Use Pubky Ring: Bitkit can't read the key for this pubky
    from Pubky Ring" ([`:11419-11426`](https://github.com/synonymdev/bitkit-android/blob/6f354e028cc965eedc1db552b87f30a93c3bbdba/app/src/main/java/to/bitkit/viewmodels/AppViewModel.kt#L11419-L11426)).
- **Bitkit can sign up on Android.** A `signup_grant` link creates a pubky when Bitkit has none, and approves with the
  existing pubky when it has one ([`AppViewModel.kt:11386-11403`](https://github.com/synonymdev/bitkit-android/blob/6f354e028cc965eedc1db552b87f30a93c3bbdba/app/src/main/java/to/bitkit/viewmodels/AppViewModel.kt#L11386-L11403)).
  This differs from iOS, where Bitkit cannot open a sign-up request from a link (parity row A1).
- **No `bitkit://pubky-auth/…` route.** The string `pubky-auth` appears nowhere under `app/src/main`. Bitkit's own
  journeys say iOS opens sign-in "through `bitkit://pubky-auth/signin`; only Android has the raw `pubkyauth` scheme"
  ([BITKIT `journeys/pubky-auth/README.md:5-9`](https://github.com/synonymdev/bitkit-android/blob/6f354e028cc965eedc1db552b87f30a93c3bbdba/journeys/pubky-auth/README.md#L5-L9)).
  The iOS app's `AuthSigner.handoffURL` rewrite must not be ported. A `bitkit://pubky-auth/signin` link would reach
  `MainActivity` through the `bitkit` scheme. What Bitkit then shows was not checked.

Parameters: Bitkit parses the link with the Paykit SDK's `parsePubkyAuthUrl`, which gives it `cid`, `relay` and `caps`
([BITKIT `PubkyRepo.kt:2067-2095`](https://github.com/synonymdev/bitkit-android/blob/6f354e028cc965eedc1db552b87f30a93c3bbdba/app/src/main/java/to/bitkit/repositories/PubkyRepo.kt#L2067-L2095)).
On top of that, `PubkyAuthRequest.kt` reads three things:

- `spk`, the expected signer, at most once and z-base-32. A mismatch is refused with a toast.
- `hs` (required) and `st` (optional) on sign-up links.
- `x-bitkit-claim`, Bitkit's own companion claim.

([BITKIT `app/src/main/java/to/bitkit/models/PubkyAuthRequest.kt`](https://github.com/synonymdev/bitkit-android/blob/6f354e028cc965eedc1db552b87f30a93c3bbdba/app/src/main/java/to/bitkit/models/PubkyAuthRequest.kt#L343-L364)).
It rejects a relay it cannot display canonically.

### Does it return to the app?

No. Nothing in `app/src/main` reads `x-success`, `x-cancel`, `x-error` or `callback`, and nothing in the approval flow
starts another app's activity. After approval the sheet switches to its success state and waits for the user to dismiss
it. A new identity just dismisses the sheet
([BITKIT `PubkyAuthApprovalViewModel.kt:317-324`](https://github.com/synonymdev/bitkit-android/blob/6f354e028cc965eedc1db552b87f30a93c3bbdba/app/src/main/java/to/bitkit/ui/screens/profile/PubkyAuthApprovalViewModel.kt#L317-L324)).
A denial or a dismissal sends nothing to the calling app either. The user comes back by hand, and the app learns the
outcome only from the relay or its own deadline. This matches what the iOS app records for Bitkit on iOS, but on Android
it comes from Android's source, not from the iOS behaviour.

## What the web app does on Android

At the parity baseline, web wraps a canonical `pubkyauth://signin_grant` or `signup_grant` link in an `intent://` URI with
`scheme=pubkyauth` and `package=` the signer's ID (`to.pubky.ring`, or `to.bitkit`, or `to.bitkit.dev` on staging). This
way "Android opens that app directly without an app chooser or a saved 'Always' default". It sets no
`S.browser_fallback_url`, so when the package cannot handle the link (not installed, or "Bitkit without a local Pubky
key") Chrome opens that package's Play listing
([web `src/libs/deeplink/deeplink.ts:34-51`](https://github.com/pubky/pubky-app/blob/86298ddaece3e67ee130c9a9a6379eb42f285bb4/src/libs/deeplink/deeplink.ts#L34-L51),
[`src/hooks/useMobileAuth/useMobileAuth.tsx:101-106`](https://github.com/pubky/pubky-app/blob/86298ddaece3e67ee130c9a9a6379eb42f285bb4/src/hooks/useMobileAuth/useMobileAuth.tsx#L101-L106)).
The `bitkit://pubky-auth/signin` rewrite (`toBitkitIosAuthUrl`) is applied only when `isIosDevice()`.

## What the iOS app does today, for comparison

Not changed by this document.

- **Schemes.** It asks for `pubkyauth` and `pubkyring` in `LSApplicationQueriesSchemes` and registers `pubkyapp` for
  callbacks (`PubkyApp/Info.plist`).
- **Ring.** It opens the SDK's `pubkyauth://` link with `pubkyapp://auth/<success|cancel|error>?attempt=<uuid>`
  callbacks (`PubkyApp/Auth/XCallbackURLBuilder.swift`, `AuthCallback.swift`).
- **Bitkit.** It rewrites a sign-in grant to `bitkit://pubky-auth/signin?…` (`PubkyApp/Auth/AuthSigner.swift`). It
  signs up only through Ring.
- **Not installed.** A failed `open` shows "Pubky Ring isn't available" with a "Get Pubky Ring" link to
  `https://pubkyring.app/`, or "Bitkit isn't available" with no store link (`PubkyApp/Views/SignInView.swift`,
  [`architecture.md`](architecture.md), "Signing in with Bitkit").

## Decisions

The maintainer decided these on 21 December 2026. M3 builds sign-in from them.

1. **Both Rings installed** (`to.pubky.ring` and its announced replacement `app.pubkyring`): the app opens the new one,
   `app.pubkyring`. Decided 21 December 2026.
2. **A wallet is missing:** the app links to that wallet's Google Play page, as web does on Android. This applies to
   Ring and to Bitkit. Decided 21 December 2026.
3. **Bitkit is installed but cannot sign in:** the app shows a short message that suggests using Ring. The wording is
   in the sign-in screen's notice (`notice_bitkit_cannot_sign_in_detail`). Decided 21 December 2026.
4. **Bitkit regtest (`to.bitkit.dev`) in debug builds:** M3 first checks that a regtest Bitkit's pubky works with the
   homeserver and relay the debug app uses. If it does, debug builds use `to.bitkit.dev`. If it does not, the result
   goes back to the maintainer before anything else is built on it. Decided 21 December 2026.

The maintainer decided on 23 December 2026:

5. **Sign-up is the iPhone's.** The invite code (`st`) comes from Homegate's phone step, and the homeserver (`hs`) is the configured
   one, not the one Homegate names, as on iOS and web. The user then chooses Ring or Bitkit. This answers the earlier
   question whether an Android sign-up needs a token and which homeserver it names. Invite links, a typed code, the
   Lightning payment and Pubky Passport stay out (21 December 2026, A1).

What follows for each wallet:

| | Ring | Bitkit |
|---|---|---|
| Link | The SDK's `pubkyauth://signup_grant?…&hs=…&st=…`, unchanged, in an explicit intent | The same |
| Already has a pubky | Makes a new one, except that it reuses the one it saved under the same `st`, so trying again with the same code is safe | Approves with the pubky it has and makes none. No link says otherwise, and the app cannot tell beforehand |
| Cannot do it | It always declares its handler | No handler with Paykit off, or with a pubky whose key is in Ring: `CANNOT_SIGN_IN`, and the message suggests Ring (decision 3) |
| Afterwards | Comes back through the callbacks; its sign-up errors all read as "ran into an error" | Never comes back: the user has to |

## What the Android app needs (input to M3)

These follow from the facts above and the decisions. Where a step carries a decision, it says which; the rest are M3's
to settle. The emulator checks under "Not verified" confirm them.

1. **Open the request with an explicit package.** Use the SDK's `pubkyauth://signin_grant?…` (or `signup_grant`)
   unchanged for both wallets, in an `ACTION_VIEW` intent with `setPackage(<wallet ID>)`. When both wallets are
   installed and Bitkit's alias is enabled, both claim `pubkyauth://signin_grant`. An implicit intent would then show
   the system chooser, or follow a default the user saved earlier. This is what web avoids with `package=`.
2. **Package visibility (API 30+).** `getPackageInfo`, `queryIntentActivities` and `resolveActivity` filter out
   packages the app has not declared, apart from the few cases Android makes visible automatically
   ([Android: automatic visibility](https://developer.android.com/training/package-visibility/automatic)). One such case
   is an app that launches one of ours with `startActivityForResult()`. Ring's callbacks do not trigger it, because Ring
   sends them with a plain `startActivity()` (the React Native `IntentModule.kt` cited above). The wallets must be
   declared explicitly. The manifest needs:

   ```xml
   <queries>
       <package android:name="app.pubkyring" />
       <package android:name="to.pubky.ring" />
       <package android:name="to.bitkit" />
   </queries>
   ```

   `app.pubkyring` is there because of decision 1: the app has to see Ring's replacement to prefer it.

   Debug builds add `to.bitkit.dev` in a debug-only manifest under `src/debug/`, but only once the regtest check of
   decision 4 has passed. Testnet Bitkit (`to.bitkit.tnet`) is not part of any decision.

   On API 28 and 29, the minimum this app supports, there is no filtering and `<queries>` is ignored.
3. **Pick the Ring (decision 1).** If `app.pubkyring` is installed, the Ring request goes to it, even when
   `to.pubky.ring` is installed too. Otherwise it goes to `to.pubky.ring`.
4. **Tell "not installed" from "installed but cannot sign in".** With `<queries>`, `getPackageInfo` failing means the
   wallet is not installed. Bitkit installed with an empty `queryIntentActivities(Intent(ACTION_VIEW, link).setPackage(<Bitkit ID>))`
   means its sign-in handler is disabled (no pubky, Paykit off, or a key it does not hold). `startActivity` with a
   package that has no matching enabled activity throws `ActivityNotFoundException`. Catch it as "not available", as
   iOS treats a failed `open`. `<Bitkit ID>` is the Bitkit the build has selected: `to.bitkit`, or `to.bitkit.dev` in a
   debug build that uses regtest Bitkit (step 9).
5. **Callbacks are for Ring only.** Register an exported `VIEW` + `DEFAULT` + `BROWSABLE` filter for the callback
   scheme. Keep iOS's shape: `<scheme>://auth/<kind>?attempt=<uuid>`, one query parameter, no `&`. Validate it as
   `AuthCallback` does, and never treat it as evidence of approval. Ring starts it with `FLAG_ACTIVITY_NEW_TASK`, so the
   activity's `launchMode` and `onNewIntent` handling must deliver it to the running instance and not stack a second
   one. Bitkit needs no callback. Settled: its link keeps the x-callback parameters, as on iOS, and the app relies
   on Bitkit ignoring them (not verified on Android).

   **Settled: callbacks are filtered by the pending attempt before they are buffered.** The account engine tells
   `AuthCallbackInbox` which attempt is pending, and callbacks for any other do not enter it, so a flood from another app
   cannot push out Ring's own. Until the launch has decided, the first eight different callbacks wait for it. A flood that
   began before Ring's callback, in that moment, can still keep it out; that costs navigation only: the sign-in ends by
   the user's own cancel or its deadline, because only the relay's approval signs in
   ([`android/README.md`](../android/README.md), "Wallet hand-off"; `AuthCallbackInboxTest`).
6. **A debug scheme.** `app.pubky.mobile.debug` installs beside the release build ([`android/README.md`](../android/README.md)).
   If both registered the same callback scheme, Ring's `x-success` would show a chooser. Ring opens any scheme it is
   given, so each build type can register its own, for example `pubkyapp` for release and `pubkyapp-debug` for
   debug, set by a manifest placeholder. The app builds its callback URLs from the same value. The Android scheme is
   Android's own; it does not change iOS's `pubkyapp`.
7. **When the wallet is not there (decision 2).** The app links to the missing wallet's Google Play page, as web does
   on Android: `details?id=to.pubky.ring` for Ring, the listing web uses today (`app.pubkyring` has no Play listing
   yet, see "Pubky Ring on Android"), and `details?id=to.bitkit` for Bitkit. This differs from iOS, which links
   `https://pubkyring.app/` for Ring and nothing for Bitkit. `to.bitkit.dev` has no Play listing:
   `details?id=to.bitkit.dev` answered HTTP 404 on 21 December 2026. What a debug build that uses it links instead is
   an open question below.
8. **When Bitkit cannot sign in (decision 3).** Bitkit installed with its sign-in handler disabled (step 4) gets a short
   message that suggests using Ring, not a Play link and not the generic "not available" state.
9. **Bitkit in debug builds (decision 4).** Before debug builds send Bitkit requests to `to.bitkit.dev`, M3 checks that
   a regtest Bitkit's pubky works with the homeserver and relay the debug app uses (see "Not verified"). Only if it
   does do debug builds use it, as web staging does. If it does not, the result goes back to the maintainer, and
   nothing else is built on it until then.

## Open questions

- **When Ring's replacement ships.** Does `app.pubkyring` replace `to.pubky.ring` on Android, and when? Owner: the Ring
  maintainers. This repository learns the answer through the A2 row owner (Orlando, in
  [`feature-parity.md`](feature-parity.md)). It also settles which Play listing the missing-Ring link names once
  `app.pubkyring` is on Google Play.
- **The missing-wallet link for regtest Bitkit.** If debug builds end up using `to.bitkit.dev` (decision 4), decision 2's
  Play link has no page to open: that listing answered HTTP 404 on 21 December 2026. What the link does there affects
  debug builds only; M3 proposes the answer in its PR.

## Not verified

Nothing above was run. Each item is the check M3 has to make on an emulator: a GitHub runner, or the maintainer's
MacBook with an ARM64 image. This Linux server has no KVM. Record each result in
[`acceptance-android.md`](acceptance-android.md) as an emulator result, with the image and the wallet versions.

- **Installing the wallets.** Ring `v2.1`'s release APKs are ARM only: on an `x86_64` runner, build Ring from source
  with `-PreactNativeArchitectures=x86_64` as Ring's CI does, or use an ARM64 image. Bitkit `v3.2.1` has an `x86_64`
  APK. Check both against their published checksums or signatures.
- **Ring opens the link.** With `LINK` set to the crate's `signin_grant` link with `pubkyapp-debug` callbacks:

  ```sh
  LINK='pubkyauth://signin_grant?…'
  adb shell "am start -a android.intent.action.VIEW -p to.pubky.ring -d '$LINK'"
  ```

  opens Ring's approval sheet, and so does the same link sent from the app's `startActivity` with `setPackage`.
  `adb shell` joins its arguments and runs them through the device's shell, so the link is quoted twice: the double
  quotes are removed by the local shell, which expands `$LINK`, and the single quotes by the device's shell, which
  would otherwise end the command at the first `&`. A link with a `'` in it needs that character percent-encoded
  (`%27`). Without the inner quotes, `am` receives the link only up to its first `&`.
- **Ring's callbacks reach a debug build.**
  - On approval, `x-success` opens `app.pubky.mobile.debug` and only it, with the release build installed too. It
    arrives in the running activity through `onNewIntent`, without a second instance.
  - Deny, Back and the 60 s timeout each deliver `x-cancel`.
  - A forced failure delivers `x-error` with `errorCode`.
  - The callback URL survives Ring's decoding byte for byte.
- **Bitkit's handler state.**
  - On a fresh Bitkit, `queryIntentActivities` with `setPackage("to.bitkit")` returns nothing for `signin_grant`, and
    `startActivity` throws `ActivityNotFoundException`.
  - After a pubky is created in Bitkit, with Paykit on, the same link opens Bitkit's approval sheet.
  - With Paykit turned off, it stops again.
- **Bitkit and the x-parameters.** A `signin_grant` link carrying the app's `x-success`, `x-cancel`, `x-error` and
  `x-source` still opens Bitkit's approval sheet. Approving publishes to the relay, and Bitkit stays open on its
  success state. Repeat without the x-parameters, if M3 decides to strip them for Bitkit.
- **Both Rings installed (decision 1).** With `to.pubky.ring` and `app.pubkyring` both installed, the Ring button
  opens `app.pubkyring` and only it; with only `to.pubky.ring` installed, it opens that. This needs an `app.pubkyring`
  build, which is not released (see "Pubky Ring on Android"); until one exists, the check cannot be run.
- **Regtest Bitkit in debug builds (decision 4).** On a `to.bitkit.dev` built from source, create a pubky and approve a
  `signin_grant` from the debug app. The approval reaches the debug app through the relay it uses, and the resulting
  session works against the homeserver it uses. If the check passes, debug builds use `to.bitkit.dev`; if it fails,
  bring the result back to the maintainer.
- **Bitkit cannot sign in (decision 3).** With a Bitkit that has no pubky, and again with Paykit off, the Bitkit button
  shows the message that suggests Ring, and no Play link.
- **Explicit routing with both installed.** With Ring and an enabled Bitkit installed, a bare implicit `pubkyauth://signin_grant`
  intent shows the chooser. That is the reason for `setPackage`. Each signer button opens only its own wallet, even
  after the user saved "Always" for the other in the chooser.
- **Package visibility.** Start from a clean state on an API 30 or later image:
  - both wallets freshly installed, and the app uninstalled and reinstalled (`adb uninstall`) before the check;
  - in that state, a build without the `<queries>` entries cannot see either wallet with `getPackageInfo`, and a build
    with them can.

  On an API 28 image, both are visible without `<queries>`.
- **Neither installed (decision 2).** Each signer button shows a notice whose link opens that wallet's Google Play page,
  with no crash and no live attempt left behind. Regtest Bitkit (`to.bitkit.dev`) is the exception: it has no Play page,
  and what its button does is an open question above.
- **Manual return.** After Bitkit approves, or after Ring approves without callbacks, switching back through Recents
  and through Back both reach the waiting screen. The approval then arrives from the relay, including after the app's
  process was killed while it waited.
- **Sign-up.** A `signup_grant` from the app is accepted by Ring, and by a Bitkit with no pubky, with the homeserver
  and invite code of decision 5. Nobody has run this yet: Android's sign-up has met no real wallet, Homegate or homeserver.

An emulator cannot show the wallets on real hardware: the hardware-backed Keystore, biometric approval, or how a
phone's own launcher handles the switch back. Those stay unverified until a phone exists (there is none for Android
today).
