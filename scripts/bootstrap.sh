#!/usr/bin/env bash
#
# Builds PubkyAppSpecsKit, the app's one Rust library, from rust/pubky-app-specs-ffi into the git-ignored
# Packages/PubkyAppSpecsKit/Vendor/ directory. Needs Rust and Xcode.
#
# Usage:
#   scripts/bootstrap.sh [--simulator-only]
#
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ARGS=()

while [[ $# -gt 0 ]]; do
  case "$1" in
    --simulator-only) ARGS+=(--simulator-only); shift ;;
    -h|--help) sed -n '2,8p' "$0"; exit 0 ;;
    *) echo "bootstrap: unknown argument '$1'" >&2; exit 2 ;;
  esac
done

if ! command -v cargo >/dev/null 2>&1; then
  echo "bootstrap: cargo not found; install Rust (https://rustup.rs) to build PubkyAppSpecsKit" >&2
  exit 1
fi

"$REPO_ROOT/rust/pubky-app-specs-ffi/build_ios.sh" ${ARGS[@]+"${ARGS[@]}"}
