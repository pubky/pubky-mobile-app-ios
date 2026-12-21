# Physical iPhone acceptance

Simulator tests alone do not complete the milestone. Run every step below on a physical iPhone with Pubky Ring
installed and an existing account, then fill in the record at the bottom. Ring auto-denies its confirmation sheet
after 60 seconds, which several steps rely on.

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

## Sign in with Bitkit

Run these on a physical iPhone, in a Debug build, with Bitkit 3.0.1 or newer, an onboarded wallet and a pubky on Bitkit's
Profile screen. Install the build, stop any Xcode session and open the app from the Home screen: a debugger stops iOS
suspending the app, and B3 exists to catch what a suspension does. Note the Bitkit version, and whether that pubky was made
in Bitkit or adopted from Ring. Sign out of the app before each run, so the profile check runs. Bitkit never returns to the app and
sends nothing on a cancel, so every step comes back by hand. Run B1 first: a first-time prompt can be seen only once.

| # | Step | Expected |
|---|------|----------|
| B1 | With Bitkit running, the first tap of **Sign in with Bitkit** on this phone. If iOS asks whether to open Bitkit, tap Cancel once and note which notice shows, then try again and Open. | Bitkit opens its Authorize sheet. Note whether a prompt appeared. |
| B2 | Force-quit Bitkit, with its PIN on. Tap **Sign in with Bitkit**, enter the PIN, check the sheet shows pubky.app and `/pub/pubky.app` READ, WRITE, tap Authorize, OK, and come back within 5 s with the iOS back link. | The correct account: Home, or the onboarding for a pubky with no `pubky.app` profile. Note the pause after coming back. |
| B3 | With Bitkit running and unlocked, Authorize within 10 s, stay in Bitkit for 60 s, then come back. Three runs. | Signed in each time, with no "Couldn't restore your session" and no failed profile. |
| B4 | Cancel in Bitkit, come back, tap **Cancel** in the app, then sign in again. | "Waiting for Bitkit", never "Finishing sign-in…"; then "Sign-in cancelled"; the next sign-in works. |
| B5 | Signed in through Bitkit, terminate the app from the app switcher and reopen it. | The session restores with Bitkit not involved. |
| B6 | Signed in through Bitkit, write a post, delete it and edit the profile. | The writes work. |
| B7 | Signed in through Bitkit, tap **Sign Out**, relaunch, then sign in with Bitkit again. | Signed out, and stays so across the relaunch; Bitkit still authorizes the next sign-in. |

"Not installed" is tested on the simulator, which has no Bitkit: run a Debug build with no `-uiFixture` and tap
**Sign in with Bitkit**. Expected: "Bitkit isn't available", with no store link. **Never uninstall Bitkit from a phone for
this: it's a wallet.**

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
| B1 | not run as written | Bitkit version: 3.1.0 · pubky made in Bitkit or adopted from Ring: not recorded · iOS prompt: not recorded. The first tap on this phone came from a throwaway probe build earlier the same day. |
| B2 | pass, in part | Sign in, Authorize in Bitkit, come back by hand: "Waiting for Bitkit", then signed in. Not run: force-quitting Bitkit first, its PIN, checking the sheet's permissions. Pause after coming back: not recorded. |
| B3 | pass | Two runs, not three. |
| B4 | pass | |
| B5 | pass | |
| B6 | pass, in part | A post written and deleted; the profile edit was not run. |
| B7 | pass, in part | Signed out, then signed in with Bitkit again (each run started signed out); the relaunch while signed out was not run on its own. |

The Bitkit steps ran on 2026-11-10 on the same iPhone 15 Pro, with Bitkit 3.1.0 and a Debug build of `357623d` (merged
as `27e8f3d`, same tree), from a shortened list of the steps above; each note says what that list left out. Ring step
1 passed again on that build.

First device install required trusting the developer certificate once (Settings > General > VPN & Device
Management), as expected for a Personal Team build.

Verified without the device (2026-09-15): UniFFI contract gate on the iOS 26.5 simulator (arm64); 80 unit tests
including the app-hosted Keychain test; 7 XCUITest journeys; `build-for-testing` for `generic/platform=iOS` with
code signing disabled (compiles and links the device static library); Release build contains no fixture symbols.

## Record, 21 December 2026: Pubky 0.20, pubky-social-specs 1.0, uploads through the held session

The iOS Phase 1 changes, merged as [#76](https://github.com/pubky/pubky-native/pull/76) (Pubky SDK 0.20 and
issuer-bound session recovery), [#77](https://github.com/pubky/pubky-native/pull/77) (pubky-social-specs 1.0) and
[#78](https://github.com/pubky/pubky-native/pull/78) (uploads through the held session), were run by hand on the phone
on a build of the stacked branch. This record is taken from those PRs' descriptions. A step they do not mention is
marked not recorded, and one they say was not run is marked not run.

| Field | Value |
|-------|-------|
| Date | 2026-12-21 |
| iPhone model / iOS version | iPhone 15 Pro, iOS 27.2.1 |
| Pubky Ring version | 2.1 (7) |
| Bitkit version | 3.2.1 (209) |
| App build (commit) | Debug build of `bf18c3f`, the head of the stacked #78 branch, which contains #76 and #77; not run on #76 or #77 alone |
| Install | Over the existing app (also 0.1.8 (11), commit unknown), which was signed in through Ring |
| Xcode | not recorded |
| Account | the tester's own account, on the production homeserver over a real network; not named in the PRs |
| Bitkit pubky made in Bitkit or adopted from Ring | not recorded |
| Opened from the Home screen with no Xcode session | not recorded |

| # | Result (pass / fail / not run / not recorded) | Notes |
|---|-----------------------------------------------|-------|
| 1 | pass, in part | Sign in through Ring worked. Whether Ring returned by itself or the return was by hand, and the second run of the step, were not recorded. |
| 2, 3 | not recorded | |
| 4 | pass | The session restored on the first open after the install without a Ring approval, and again after terminating and reopening. |
| 5 | pass | Sign out stayed signed out across a relaunch. |
| 6–8 | not recorded | |
| 9–14 | not run | Ring invite sign-up was not run on the phone. |
| B1 | not recorded | |
| B2 | pass, in part | Sign in with a manual return. Not recorded: force-quitting Bitkit first, its PIN, the sheet's permissions, coming back within 5 s, coming back through the iOS back link, the pause after coming back. |
| B3 | pass, in part | One run, not three, signing in after 60 s in Bitkit. Not recorded: Bitkit running and unlocked first, Authorize within 10 s. |
| B4 | not recorded | |
| B5 | pass | Restore after terminating. |
| B6 | pass | Post, delete and profile edit. |
| B7 | pass | Sign out across a relaunch, then sign in with Bitkit again. |

Also run and reported as passing, outside the steps above:

- Ring: with the app terminated while Ring showed its sheet, approving and reopening within 3 minutes ended signed in.
- On the Ring session: a text post; photo (from the library), file (from the Files app) and video posts, each published
  and shown with its attachment; tagging and untagging a new post; removing a tag added before the test; deleting the new
  posts and an older photo post; a profile edit with a new bio and avatar.
- Writes on the Bitkit session: post, delete and profile edit (B6).

Not run on the phone: Ring invite sign-up (steps 9–14), upload cancellation, a timed large upload (the video's size
and duration were not recorded, and it may have been under 50 MB), a failed publish and retry, a collection cover, and
a direct-only homeserver with a test account.

Not proven by this run:

- The Keychain upgrade to SDK 0.20. The app replaced on the phone was also 0.1.8 (11) and its commit is unknown, so
  the restore shows a session surviving a reinstall, not surviving the move to SDK 0.20.
- Legacy-format deletion and untagging. Whether the older tag and the older photo post were stored in the legacy
  format was not checked.

No screenshots were taken on the phone. The run made production writes on the tester's own account. Simulator, CI and
macOS results for these PRs are in the PR descriptions and are not phone results.

If signing or a device is unavailable, mark every step **pending** and say so in the notes. If the vendored SDK fails
the UniFFI contract gate on the device, record the exact failure here before changing SDK scope or auth strategy.
