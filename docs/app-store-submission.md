# App Store Connect Submission Pack

Ready-to-paste metadata, App Privacy declarations, Age Rating answers, and App Review Notes for **Pubky** (`app.pubky.mobile`), aligned with Synonym Software, S.A. de C.V.'s existing listings ([Pubky Ring](https://apps.apple.com/us/app/pubky-ring/id6739356756), [Bitkit](https://apps.apple.com/us/app/bitkit-bitcoin-wallet/id6502440655)) and this app's [PrivacyInfo.xcprivacy](../PubkyApp/PrivacyInfo.xcprivacy).

> Every copy field below obeys Apple Guideline 2.3.10 (no mentions of Android or Google Play) and reflects only features live in this build (no Shop, no Locks, no Push Notifications).

---

## 1. App Information & Listing Metadata

| Field | Value | Notes / Limits |
|-------|-------|----------------|
| **App Name** | `Pubky` | ≤ 30 chars (5) |
| **Subtitle** | `Open Social, Owned by You` | ≤ 30 chars (25). Alt: `Your Keys, Your Social Web` (26) |
| **Bundle ID** | `app.pubky.mobile` | Already registered |
| **Seller / Provider** | `Synonym Software, S.A. de C.V.` | Developer ID `1634634090` |
| **Copyright** | `Synonym Software, S.A. de C.V. ©2026` | Matches Bitkit convention |
| **Primary Category** | `Social Networking` | |
| **Secondary Category** | `News` *(optional)* | Or leave unset |
| **Primary Language** | `English (U.S.)` | |
| **Version** | `1.0.0` *(or `0.1.8`)* | Decide whether initial App Store launch is `1.0.0` |
| **Marketing URL** | `https://pubky.app/` | Matches Pubky Ring (`200 OK`) |
| **Support URL** | `https://pubky.app/settings/help` | `200 OK` (or `https://pubky.app/faq`; confirm with Corey/Jacobo what Ring uses) |
| **Privacy Policy URL** | `https://pubky.app/privacy-policy` | Live `200 OK` |
| **Terms of Use URL** | `https://pubky.app/terms-of-use` | Live `200 OK` (also linked in-app & on sign-in footer) |
| **EU DSA Trader Status** | Confirm with Legal / JC | Both Pubky Ring and Bitkit are currently marked non-trader on the EU App Store |

### Promotional Text (≤ 170 chars — editable without a new build)

```text
Unlock the web with Pubky. Own your identity, curate custom feeds with community tags, publish posts and articles, and stay in control—no passwords, no ad tracking.
```
*(164 chars)*

### Keywords (≤ 100 chars, comma-separated, no spaces after commas)

```text
social,decentralized,pubky,privacy,self-custody,community,tags,feeds,microblogging,articles,open web
```
*(100 chars)*

### Description

```text
Unlock the web. Your keys, your content, your rules.

Pubky is an open social network where you own your identity and your data—powered by self-custodial public keys instead of corporate accounts or passwords.

Use Pubky to:
- Publish posts, replies, reposts, quotes, photos, videos, audio, files, and long-form markdown articles
- Discover what matters through community tags, Hot feeds, full-text and multi-tag search, and your own custom feeds
- Organize and follow curated Collections and private Bookmarks
- Control your experience with content moderation blur, user muting, post reporting, and full in-app account deletion
- Sign in securely with Pubky Ring or Bitkit—your private keys never leave your key manager

No ads. No tracking. Your social graph travels with you across the open Pubky ecosystem.

Crafted by Synonym Software, S.A. de C.V.
```

### What's New in This Version (1.0.0 / initial release)

```text
Welcome to Pubky for iPhone! Sign in with Pubky Ring or Bitkit, publish posts, media, and articles, build custom tag feeds and collections, and enjoy an open social web with no ads or tracking.
```

---

## 2. Age Rating & Content Compliance

Pubky is an open user-generated-content social network whose sign-in footer requires users to confirm they are **18+**.

- **Target Rating:** `17+` (Apple's highest rating tier; shown as `17+` / `18+` depending on storefront).
- **Questionnaire guidance:**
  - **Unrestricted Web Access:** `Yes` (posts can contain links to arbitrary web pages, opened with optional confirmation prompt).
  - **User-Generated Content / Mature or Suggestive Themes / Profanity / etc.:** answer `Infrequent/Mild` or `Frequent/Intense` consistent with an open social network (ensuring `17+`).
  - **Gambling / Contests:** `No`.
  - **Export Compliance:** `ITSAppUsesNonExemptEncryption = false` (already set in `Info.plist`; uses standard HTTPS/TLS and OS cryptography only).
- **Guideline 1.2 (UGC) safeguards already built into the app:**
  - Explicit Terms of Use & Privacy Policy acceptance on sign-in and accessible in Settings.
  - Content moderation blur (`Settings ▸ Privacy ▸ Blur censored posts or profile pictures`, on by default).
  - Per-post **Report post** (9 categories + free-text reason, filed to Pubky's Chatwoot support desk, plus copyright infringement route).
  - Per-user **Mute / Unmute** (hides all posts and content from muted accounts immediately).
  - Full in-app **Delete Account** (`Settings ▸ Account ▸ Delete Account`, Guideline 5.1.1(v)).

---

## 3. App Privacy ("Nutrition Label")

Derived 1-to-1 from [PubkyApp/PrivacyInfo.xcprivacy](../PubkyApp/PrivacyInfo.xcprivacy).

- **Data Used to Track You:** **None** (`NSPrivacyTracking = false`, no ad/attribution/analytics SDKs).
- **Data Linked to You** (Purpose: **App Functionality** only, Tracking: **No**):
  - **Contact Info → Phone Number** — collected only during optional new-account Fair Access SMS invite verification (`homegate.pubky.app` hashes the number to prevent abuse).
  - **Identifiers → User ID** — the user's cryptographic public key (`pubky`), used as `viewer_id` and homeserver storage owner.
  - **Contact Info → Name** — display name entered in the user's public profile (`profile.json`).
  - **User Content → Photos or Videos** — images/videos attached to posts, profile avatars, and collection covers (EXIF/location metadata stripped before upload except GIFs).
  - **User Content → Customer Support** — post reports and feedback submitted to Pubky's support desk (`/api/report`, `/api/feedback`).
  - **User Content → Other User Content** — posts, articles, replies, reposts, tags, follows, mutes, bookmarks, saved feeds, collections, bio/links, and synced preferences.
- **Data Not Linked to You** (Purpose: **App Functionality** only, Tracking: **No**):
  - **Search History** — search queries sent to Nexus search endpoints without the user's public key.
  - **Browsing History** — external link URLs sent to `pubky.app/api/og-metadata` without the user's public key to fetch link previews safely.
  - **Diagnostics → Crash Data** — redacted crash stack traces sent to Sentry (no user ID; pubky keys, homeservers, emails, and phone numbers scrubbed before send).
  - **Diagnostics → Other Diagnostic Data** — OS version, device model, app version, and redacted screen/tap breadcrumbs attached to Sentry crash reports.

---

## 4. App Review Information & Notes

Paste the following into **App Store Connect → App Review Information → Notes** (filling in the two bracketed placeholders before clicking Submit — never commit live secrets to git):

```text
SIGN-IN & DEMO ACCOUNT INSTRUCTIONS

Pubky uses self-custodial public-key authentication instead of email/password accounts. Private keys stay in a separate key manager app — either Pubky Ring (already live on the App Store: https://apps.apple.com/app/pubky-ring/id6739356756) or Bitkit (https://apps.apple.com/app/bitkit-bitcoin-wallet/id6502440655).

To test signing in as an existing user (fastest path, no SMS needed):
1. Install "Pubky Ring" from the App Store on the review device.
2. Open Pubky Ring and import our dedicated reviewer test key:
   - Recovery phrase / backup: [INSERT DEDICATED REVIEWER TEST RECOVERY PHRASE OR .pkarr INSTRUCTIONS]
   - Passphrase (if using encrypted backup): [INSERT PASSPHRASE OR REMOVE LINE]
3. Open Pubky and tap "Sign in with Pubky Ring".
4. Tap "Authorize" in Pubky Ring. You will return to Pubky automatically and land on the Home feed.

To test new-account sign-up without using a personal phone number:
- Tap "New here?" on the sign-in screen to view the Fair Access phone verification flow. If you would like to test completing sign-up with a pre-issued invite code instead of SMS, please reply in Resolution Center and we can provide a fresh single-use invite code, or test with the existing reviewer account above.

USER-GENERATED CONTENT & ACCOUNT DELETION (Guidelines 1.2 & 5.1.1(v)):
- Report content: Tap the "..." menu on any other user's post → "Report post".
- Mute/block a user: Open any user's profile → tap "Mute" (manage muted users under Settings → Muted users).
- Sensitive media blur: Enabled by default under Settings → Privacy → "Blur censored posts or profile pictures".
- Delete account: Settings → Account → "Delete Account" removes all user data across the account's homeserver storage and signs out.

CONTACT FOR REVIEW QUESTIONS:
- Name: Orlando Goncalves
- Email: [INSERT REVIEW CONTACT EMAIL]
- Phone: [INSERT REVIEW CONTACT PHONE]
```

> **Tip:** Consider attaching a short 30–60 second screen recording from a physical iPhone showing **Sign in with Pubky Ring → Authorize → Home feed → Post / Report / Delete Account** in the App Review Attachment field. Apple reviewers appreciate seeing cross-app deep-link auth work cleanly on-device.

---

## 5. Required Screenshots & Pre-Submission Checklist

- [ ] **6.9" iPhone display screenshots** (required — e.g. 1320×2868 or 1290×2796, 3–10 images): Home feed, Post detail / thread, Compose / Article, Hot / Search, Profile, Settings.
- [ ] **Contact info & dedicated reviewer test key** filled into App Review Notes (kept in App Store Connect only, never committed).
- [ ] **Version number decision:** confirm whether to submit `0.1.8` or bump to `1.0.0` (with the placeholder-removal polish commit included) and upload the final Release archive to App Store Connect.
- [ ] **Contact / Submission owner:** confirm Support URL (`https://pubky.app/settings/help` vs `https://pubky.app/`) and EU DSA non-trader selection with JC / Corey / Jacobo.
