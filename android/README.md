# Pubky for Android

Nothing here builds yet. This directory is where the Android app will live: Kotlin and Jetpack Compose, built with
Gradle, calling the same Rust crate as the iPhone app (`../rust/pubky-app-specs-ffi/`).

What it must do is the iPhone app's behaviour, journey by journey, as listed in
[`../docs/feature-parity.md`](../docs/feature-parity.md). The rules for changes are in
[`../AGENTS.md`](../AGENTS.md).

The PR that adds the Gradle project replaces this file with the setup steps and the build and test commands, and
adds Android's sections to `AGENTS.md` and `.gitignore` as `AGENTS.md` lists them under "Platforms and layout".
