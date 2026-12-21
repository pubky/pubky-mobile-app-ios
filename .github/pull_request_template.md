<!-- Title: a Conventional Commit, e.g. `fix(compose): …`. Rules: AGENTS.md. -->

### Summary

<!-- What changed and why, one bullet per change. Link the issue if there is one. -->

### Platforms

<!-- iOS, Android, Shared (`rust/` or `shared/`), or Docs/CI only. For a shared change, name each consuming app and
how it was checked. If a user-visible behaviour changed, link the row updated in docs/feature-parity.md. -->

### Design

<!-- Figma frame link for the changed UI, or `N/A`. Never invent a link. -->

### Tests

<!-- Tests added or changed, one line each with the behaviour it proves. Then the commands run and their results
(test counts, failures). -->

### Simulator or emulator check

<!-- For iOS: the fixture and flags launched with (`-uiFixture restored -uiEditFixtures`) and the flow driven. For
Android: the emulator image, the build variant and the flow driven. Attach a screenshot or video for either. `N/A`
when nothing user-visible changed. -->

### Not verified

<!-- What was not run and why: physical-iPhone steps (Ring and Bitkit hand-offs, real Keychain, see
docs/acceptance.md), what an Android emulator cannot show (wallet hand-offs and the Keystore on real hardware), a
platform checked only in CI, live checks, anything blocked. `None` only if everything above ran. -->
