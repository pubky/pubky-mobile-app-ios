# Merging: checks that must pass

Moved from [`AGENTS.md`](../AGENTS.md). The independent review that condition (b) below names is that file's
"Independent review" section.

`main` has no branch protection, so this is a rule whoever merges follows (a maintainer decision). Merge only when
every check CI's planner (`scripts/ci-plan.py`, run by `preflight`) selects for the PR's paths has passed. A job the
planner skips is not applicable: the `ui-test`, `rust-linux` and `android` checks pass when the plan skipped their job.
`preflight`'s job summary shows the plan and its reasons.

| Paths changed | Must pass |
|---------------|-----------|
| Docs and other non-build files only | `preflight` and lint's `SwiftFormat` |
| Apple paths (`PubkyApp*/`, `PubkyApp.xcodeproj/`, `Config/`, `Packages/`, `project.yml`, the Apple-only scripts and `.github/actions/setup/`) | `preflight`, `SwiftFormat`, `build-and-unit-test`, `project-drift` when planned, and every `ui-test (…)` shard the planner selects, then `ui-test` |
| `android/` and the files in `ANDROID_ONLY_EXACT_FILES` in `scripts/ci-plan.py`, each added, modified or deleted in place | `preflight`, `SwiftFormat`, `android-build`, `android` and the emulator job (below) |
| Shared `rust/` and `shared/` | every platform: the Apple jobs with their UI tests, `rust-linux-tests` and `rust-linux`, the Android jobs and the emulator job |
| A rename or copy (or another status than add, modify or delete) of any path outside the non-build files, an Android-only one included | every platform, plus `project-drift` when planned |
| `ci.yml`, the planner and its tests, any unknown path | every platform, plus `project-drift` when planned |

- The `android-emulator` job must pass for every change under `android/`, `rust/` and `shared/`.
- The table is what the planner schedules. Separately, the merge rule for UI tests: a change under `PubkyApp/`,
  `Config/` or `project.yml`, and a `rust/` change outside the exception below, waits for every `ui-test (…)` shard
  CI runs for it to pass, none left running. For any other Apple path (a change only to unit tests, for example),
  the requirement is whatever `scripts/ci-plan.py` schedules.
- One exception, for a `rust/` change: the iOS `ui-test (…)` shards may be left running and not waited for only when
  all three hold. (a) Every changed Rust line is test-only (`#[cfg(test)]`), Android-only
  (`cfg(target_os = "android")`), or comments and docs. (b) The independent review confirmed that the locked
  dependency and feature tree for the iOS targets (`aarch64-apple-ios` and `aarch64-apple-ios-sim`) is unchanged.
  (c) `build-and-unit-test` passed.
- A UI-test run left running is still a backstop: if it fails because of the merged change, `main` is broken, and
  fixing it comes before any other merge.
