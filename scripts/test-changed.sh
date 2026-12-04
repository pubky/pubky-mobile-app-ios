#!/usr/bin/env bash
#
# Shows or runs the deterministic CI test plan for local changes against a base ref (default: origin/main).
# Always runs the full unit-test suite when build-affecting files changed (~12 s), and narrows XCUITests
# only when every changed file maps to known feature owners (falling back to the full UI suite otherwise).
#
# Usage:
#   scripts/test-changed.sh [--base <ref>] [--dry-run] [--destination "<xcodebuild dest>"] [--force-full]
#
set -euo pipefail

BASE="origin/main"
DRY_RUN=0
FORCE_FULL=0
DEST="${DEST:-}"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --base) BASE="$2"; shift 2 ;;
    --dry-run) DRY_RUN=1; shift ;;
    --force-full) FORCE_FULL=1; shift ;;
    --destination) DEST="$2"; shift 2 ;;
    -h|--help) sed -n '2,9p' "$0"; exit 0 ;;
    *) echo "test-changed: unknown argument '$1'" >&2; exit 2 ;;
  esac
done

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
# Plan against the working checkout (committed + staged + unstaged + untracked files) to match what xcodebuild builds.
PLAN_ARGS=(--repo-root "$REPO_ROOT" --base "$BASE" --include-working-tree --json)
if [[ "$FORCE_FULL" -eq 1 ]]; then
  PLAN_ARGS+=(--force-full)
fi

PLAN_JSON="$(python3 "$REPO_ROOT/scripts/ci-plan.py" "${PLAN_ARGS[@]}")"
echo "$PLAN_JSON"

if [[ "$DRY_RUN" -eq 1 ]]; then
  exit 0
fi

RUN_BUILD="$(printf '%s' "$PLAN_JSON" | python3 -c 'import json,sys; print("true" if json.load(sys.stdin)["run_build_and_unit"] else "false")')"
UI_MODE="$(printf '%s' "$PLAN_JSON" | python3 -c 'import json,sys; print(json.load(sys.stdin)["ui_test_mode"])')"

if [[ "$RUN_BUILD" != "true" ]]; then
  echo "test-changed: docs/non-build change only; no Xcode tests required."
  exit 0
fi

if [[ -z "$DEST" ]]; then
  echo "test-changed: set DEST or pass --destination 'platform=iOS Simulator,name=iPhone 17' to run xcodebuild (or pass --dry-run)." >&2
  exit 2
fi

echo "test-changed: running full PubkyAppTests (~12 s)..."
xcodebuild -project "$REPO_ROOT/PubkyApp.xcodeproj" -scheme PubkyAppUnit -destination "$DEST" test

if [[ "$UI_MODE" == "skip" ]]; then
  echo "test-changed: no UI-affecting changes; skipping PubkyAppUITests."
  exit 0
fi

UI_ARGS=()
while IFS= read -r arg; do
  [[ -n "$arg" ]] && UI_ARGS+=("$arg")
done < <(printf '%s' "$PLAN_JSON" | python3 -c 'import json,sys; print("\n".join(json.load(sys.stdin)["ui_only_testing_args"]))')

echo "test-changed: running PubkyAppUITests ($UI_MODE): ${UI_ARGS[*]}"
xcodebuild -project "$REPO_ROOT/PubkyApp.xcodeproj" -scheme PubkyAppUI -destination "$DEST" ${UI_ARGS[@]+"${UI_ARGS[@]}"} test
