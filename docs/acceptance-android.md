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
