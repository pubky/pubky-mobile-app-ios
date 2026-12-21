# Android emulator acceptance

There is no physical Android phone for this project: every Android check runs on an emulator, and every result here
is an emulator result. Nothing in this file says a behaviour was verified on a phone. What only hardware can show
(real radios, vendor builds of Android, the hardware-backed Keystore, real camera and picker behaviour) stays listed
as not run.

The steps arrive with the journeys they check, starting with the Rust integration's minified smoke run. For each run,
record the emulator image (API level, ABI, Google APIs or not), the host (MacBook or CI runner), the build variant,
and the revision.

## Record

| Date | Revision | Variant | Emulator image and host | Steps | Result |
|------|----------|---------|-------------------------|-------|--------|
| 2026-12-21 | `eab166b` (#90, with #88 and #89) | debug; minified (R8) | API 37.2 Google APIs x86_64, 16 KiB pages (`google_apis_ps16k` r8), emulator 37.3.10; GitHub Linux runner with KVM ([run](https://github.com/pubky/pubky-native/actions/runs/50869351825/job/157018576692), [evidence](https://github.com/pubky/pubky-native/actions/runs/50869351825/artifacts/17468231914): logs, instrumentation output, screenshot; kept until 2027-01-04) | `scripts/ci-android-emulator.sh`: every instrumented test on debug; `RustCrateSmokeTest` on minified; a cold start of the minified app | Emulator only. Debug: `OK (4 tests)`. Minified Rust smoke test: `OK (3 tests)`. Minified cold start: ok, still running after 5 s, home screen shown, no crash. Not covered: arm64-v8a, API 28, 4 KiB pages, a real TLS handshake, hardware |
