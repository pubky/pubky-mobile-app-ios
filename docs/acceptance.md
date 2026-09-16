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

First device install required trusting the developer certificate once (Settings > General > VPN & Device
Management), as expected for a Personal Team build.

Verified without the device (2026-09-15): UniFFI contract gate on the iOS 26.5 simulator (arm64); 80 unit tests
including the app-hosted Keychain test; 7 XCUITest journeys; `build-for-testing` for `generic/platform=iOS` with
code signing disabled (compiles and links the device static library); Release build contains no fixture symbols.

If signing or a device is unavailable, mark every step **pending** and say so in the notes. If the vendored SDK fails
the UniFFI contract gate on the device, record the exact failure here before changing SDK scope or auth strategy.
