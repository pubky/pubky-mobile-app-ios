# Physical iPhone acceptance

Simulator tests alone do not complete the milestone. Run every step below on a physical iPhone with Pubky Ring
installed and an existing account, then fill in the record at the bottom. Ring auto-denies its confirmation sheet
after 60 seconds, which several steps rely on.

Steps 1 to 8 tap the deep-link **Sign in with Pubky Ring** button, which `FeatureFlags.ringDeepLinkSignIn` now hides:
run them on a build with the flag set to `true`. Steps 15 to 22 sign in from the list of the pubkys Ring shares through
the keychain. They need Pubky Ring v2.0 or later and an app build signed by team `KYH47R284B`, the team Ring hard-codes
in its access group `KYH47R284B.pubky.shared`. The record below was signed by Personal Team `M2WLPY92FY`, which cannot
read that group: such a build shows the empty card in step 15 and cannot pass any of them. Check the signed app with
`codesign -d --entitlements - <app>` if no rows appear.

| # | Step | Expected |
|---|------|----------|
| 1 | Tap **Sign in with Pubky Ring**, approve in Ring, let Ring bring you back. Repeat, but switch back to the app manually before Ring does. | Profile screen with the correct pubky, name and configured avatar, both times. |
| 2 | Start sign-in, wait about 45 s on Ring's confirmation sheet, then approve. | Success as in step 1. |
| 3 | Start sign-in, do nothing in Ring for 60 s. | Ring auto-denies; app shows "Sign-in cancelled"; tapping sign-in again works immediately. |
| 4 | While signed in, terminate the app from the app switcher and reopen it. | Brief "Restoring your session…", then the profile screen without another approval. |
| 5 | Tap **Sign Out**, then terminate and reopen. | Sign-in screen both times. |
| 6 | Start sign-in, tap **Cancel** in the app before approving, then approve late in Ring. | Ring's return is ignored ("Sign-in expired" notice at most); no session; the next sign-in works immediately. |
| 7 | Start sign-in, switch back to the app manually **without** approving, tap **Cancel**. Repeat three times. | The first two cancels return to the sign-in screen; after the third, tapping sign-in shows "A previous sign-in is still finishing". Quit and reopen the app: sign-in works again. |
| 8 | Uninstall Ring (or block the `pubkyauth` scheme), tap sign-in. | "Pubky Ring isn't available" with the **Get Pubky Ring** link. |
| 9 | Debug build, run from Xcode with the debugger attached. **New here?**, a number of your own, the code that arrives, **Verify Code**, **Continue with Pubky Ring**, tap Authorize in Ring. Each verified code uses one of the number's verifications (Homegate's defaults are 2 a week and 4 a year; production's limits are not confirmed). | Ring shows "Configuring Pubky", then "Signup Successful", then Authorize. Back in the app: "Finishing sign-in…", then the onboarding's profile step. Note the seconds from Authorize to the profile step, the Ring version, and whether Xcode's console shows "Homegate's homeserver … is not the configured …" (no line: Homegate minted the code for the configured homeserver). If it ends on "Could not determine the account profile. Try again.", tap Retry and note it. |
| 10 | If step 9 ends on "Sign-in failed", read Xcode's console for `Sign-up session failed: …`, then tap Continue again (the same code is still there). | Ring skips the sign-up and goes straight to Authorize. If that also fails, the sign-in-link rewrite does not hold on this device: stop and plan the grant flow. |
| 11 | On Ring's Authorize screen of a sign-up, tap Deny (or wait 60 s), then Continue again. | Back on Install with no notice. Ring goes straight to Authorize with the same pubky, then the profile step. |
| 12 | Use a test pubky. Repeat step 11 up to the Deny, so Install holds the code and Ring holds the pubky it signed up with it. Delete that pubky in Ring, then tap Continue in the app. | Ring makes a new key, and its sign-up with the used code fails. Note what Ring shows and what Install shows; expected: "Pubky Ring couldn't complete the sign-in / Ring ran into an error while authorizing. Try again from the start." Continue again fails the same way; Back is the only way out. |
| 13 | With Ring holding no pubky (a fresh Ring install), **New here?** through to Continue. | The sign-up works, with no "No Pubkys exist". Note what Ring shows on its very first launch, before its terms. |
| 14 | Verify a code so Install shows. Tap the App Store badge, then force-quit the app from the app switcher. Reopen it and tap **New here?**. | Install directly, with no phone step; Continue works with that code. |
| 15 | With Ring holding the account's pubky (open Ring once after installing or updating it), open the app signed out. | "Your pubkys in Pubky Ring" lists a card for each of Ring's pubkys, with the name and avatar Nexus has (the short pubky for one it does not know). |
| 16 | Tap the account's card. | The card shows "Signing in…" and Cancel, the other cards are disabled, and Ring does not open. Then Home with the correct pubky and name. Note the seconds from the tap to Home. |
| 17 | Keep the account's recovery phrase for step 18. Delete every pubky in Ring, uninstall Ring, then open the app signed out. | "Sign in with Pubky Ring" with **Get Pubky Ring**, which opens Ring's App Store page. Note whether any card remains (keychain items can outlive the app that wrote them). |
| 18 | Install Ring, open the app signed out ("No pubkys found" with **Open Pubky Ring**), tap **Open Pubky Ring**, import the account's pubky in Ring, then switch back to the app. | The account's card appears on the return, with no relaunch. |
| 19 | Use a test pubky. In Ring, create a new pubky (no sign-up), switch back, and tap its card. | "This pubky isn't set up yet"; the list stays, and Ring does not open. |
| 20 | On the signed-out list, lock the iPhone, wait a few seconds, then unlock it. | The same cards after unlocking. |
| 21 | In Ring, delete the test pubky of step 19, then switch back to the app. | Its card is gone on the return, with no relaunch; the account's card stays. |
| 22 | Sign in as in step 16, then Settings ▸ **Sign Out**. | The sign-in screen with the same cards; Ring still holds the account's pubky. |

## Record

| Field | Value |
|-------|-------|
| Date | 2026-09-15 |
| iPhone model / iOS version | iPhone 15 Pro (iPhone16,1); iOS version not recorded |
| Pubky Ring version | not recorded (latest App Store release at time of testing: v1.19, 2026-09-04) |
| App build (commit) | 58a7abb (milestone commits 184903f..58a7abb) |
| Xcode | 26.6 (17F113), iOS 26.5 SDK, Swift 6.3.3; Personal Team `M2WLPY92FY`, automatic signing |
| Account | Warlando, `h3trkwbj8p4df99xid7tq955eu6s54zhgh5yrigmttz3soz5g7cy` (no avatar uploaded, so the placeholder is the expected rendering; the web app's facehash fallback is client-side only) |

| # | Result (pass / fail / pending) | Notes |
|---|-------------------------------|-------|
| 1 | pass | Automatic return via `x-success` (iOS back link shows "Pubky Ring") and manual return both land on the profile with the correct pubky and name. |
| 2 | pass | Approval after ~45 s in Ring succeeds. |
| 3 | pass | Ring's 60 s auto-deny returns to the app with "Sign-in cancelled"; the next sign-in starts immediately. |
| 4 | pass | Terminate and reopen restores the session through "Restoring your session…" without a new approval. |
| 5 | pass | Sign out persists across relaunch. |
| 6 | pass | Cancel in-app, then late approval in Ring: no session created, next sign-in works. |
| 7 | pass | Three manual-return-then-cancel cycles reach "A previous sign-in is still finishing"; quit and reopen recovers. |
| 8 | pass | With Ring unavailable the sign-in screen shows the explanation and the Get Pubky Ring link. |
| 9 | pending | Ring version: · Authorize to profile step: · Homegate homeserver line: |
| 10 | pending | |
| 11 | pending | |
| 12 | pending | |
| 13 | pending | |
| 14 | pending | |
| 15 | pending | Needs a build signed by team `KYH47R284B`; not yet run. Ring version: · App team: |
| 16 | pending | Tap to Home: |
| 17 | pending | |
| 18 | pending | |
| 19 | pending | |
| 20 | pending | |
| 21 | pending | |
| 22 | pending | |

First device install required trusting the developer certificate once (Settings > General > VPN & Device
Management), as expected for a Personal Team build.

Verified without the device (2026-09-15): UniFFI contract gate on the iOS 26.5 simulator (arm64); 80 unit tests
including the app-hosted Keychain test; 7 XCUITest journeys; `build-for-testing` for `generic/platform=iOS` with
code signing disabled (compiles and links the device static library); Release build contains no fixture symbols.

If signing or a device is unavailable, mark every step **pending** and say so in the notes. If the vendored SDK fails
the UniFFI contract gate on the device, record the exact failure here before changing SDK scope or auth strategy.
