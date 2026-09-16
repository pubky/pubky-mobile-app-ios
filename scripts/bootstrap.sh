#!/usr/bin/env bash
#
# Fetches the pinned pubky-core-ffi iOS bindings into the git-ignored
# Packages/PubkyCoreKit/Vendor/ directory and verifies every artifact against
# Dependencies.lock. Idempotent: artifacts that already match are left alone.
#
# Then builds the second package, PubkyAppSpecsKit, from rust/pubky-app-specs-ffi (needs Rust).
#
# Usage:
#   scripts/bootstrap.sh                 # download from GitHub at the pinned revision
#   scripts/bootstrap.sh --from-local DIR  # extract from a local pubky-core-ffi git checkout
#   scripts/bootstrap.sh --write-lock    # (pin bump) refresh the SHA-256 lines in Dependencies.lock
#
# Environment:
#   PUBKY_CORE_FFI_LOCAL   same as --from-local
#   SKIP_SPECS_KIT=1       do not build PubkyAppSpecsKit
#
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
LOCK_FILE="$REPO_ROOT/Dependencies.lock"
PACKAGE_DIR="$REPO_ROOT/Packages/PubkyCoreKit"
VENDOR_DIR="$PACKAGE_DIR/Vendor"
UPSTREAM_REPO="pubky/pubky-core-ffi"

WRITE_LOCK=0
LOCAL_CHECKOUT="${PUBKY_CORE_FFI_LOCAL:-}"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --write-lock) WRITE_LOCK=1; shift ;;
    --from-local) LOCAL_CHECKOUT="$2"; shift 2 ;;
    -h|--help) sed -n '2,18p' "$0"; exit 0 ;;
    *) echo "bootstrap: unknown argument '$1'" >&2; exit 2 ;;
  esac
done

# upstream path -> vendored path (relative to Vendor/)
ARTIFACTS=(
  "bindings/ios/pubkycore.swift|Sources/PubkyCoreKit/pubkycore.swift"
  "bindings/ios/pubkycoreFFI.h|Headers/pubkycoreFFI.h"
  "bindings/ios/module.modulemap|Headers/module.modulemap"
  "bindings/ios/PubkyCore.xcframework/Info.plist|PubkyCore.xcframework/Info.plist"
  "bindings/ios/PubkyCore.xcframework/ios-arm64/Headers/module.modulemap|PubkyCore.xcframework/ios-arm64/Headers/module.modulemap"
  "bindings/ios/PubkyCore.xcframework/ios-arm64/Headers/pubkycoreFFI.h|PubkyCore.xcframework/ios-arm64/Headers/pubkycoreFFI.h"
  "bindings/ios/PubkyCore.xcframework/ios-arm64/libpubkycore.a|PubkyCore.xcframework/ios-arm64/libpubkycore.a"
  "bindings/ios/PubkyCore.xcframework/ios-arm64-simulator/Headers/module.modulemap|PubkyCore.xcframework/ios-arm64-simulator/Headers/module.modulemap"
  "bindings/ios/PubkyCore.xcframework/ios-arm64-simulator/Headers/pubkycoreFFI.h|PubkyCore.xcframework/ios-arm64-simulator/Headers/pubkycoreFFI.h"
  "bindings/ios/PubkyCore.xcframework/ios-arm64-simulator/libpubkycore.a|PubkyCore.xcframework/ios-arm64-simulator/libpubkycore.a"
)

fail() { echo "bootstrap: $*" >&2; exit 1; }

[[ -f "$LOCK_FILE" ]] || fail "missing $LOCK_FILE"

REVISION="$(awk '$1 == "revision" { print $2 }' "$LOCK_FILE")"
[[ "$REVISION" =~ ^[0-9a-f]{40}$ ]] || fail "Dependencies.lock has no valid 'revision <sha1>' line"

sha256_of() { shasum -a 256 "$1" | awk '{ print $1 }'; }

expected_sha256() {
  # $1 = upstream path
  awk -v p="$1" '$1 != "revision" && $2 == p { print $1 }' "$LOCK_FILE"
}

fetch_artifact() {
  # $1 = upstream path, $2 = destination file
  local upstream="$1" dest="$2" tmp
  mkdir -p "$(dirname "$dest")"
  tmp="$(mktemp "$dest.XXXXXX")"
  if [[ -n "$LOCAL_CHECKOUT" ]]; then
    git -C "$LOCAL_CHECKOUT" cat-file -e "$REVISION:$upstream" 2>/dev/null \
      || fail "local checkout $LOCAL_CHECKOUT does not contain $upstream at $REVISION"
    git -C "$LOCAL_CHECKOUT" show "$REVISION:$upstream" > "$tmp"
  else
    local url="https://raw.githubusercontent.com/$UPSTREAM_REPO/$REVISION/$upstream"
    curl --fail --silent --show-error --location --retry 3 --output "$tmp" "$url" \
      || { rm -f "$tmp"; fail "download failed: $url"; }
  fi
  mv -f "$tmp" "$dest"
}

echo "bootstrap: pubky-core-ffi @ $REVISION"
if [[ -n "$LOCAL_CHECKOUT" ]]; then
  echo "bootstrap: source = local checkout $LOCAL_CHECKOUT"
else
  echo "bootstrap: source = https://github.com/$UPSTREAM_REPO"
fi

mismatch=0
for entry in "${ARTIFACTS[@]}"; do
  upstream="${entry%%|*}"
  vendored="${entry##*|}"
  dest="$VENDOR_DIR/$vendored"
  expected="$(expected_sha256 "$upstream")"

  if [[ $WRITE_LOCK -eq 0 && -z "$expected" ]]; then
    fail "Dependencies.lock has no checksum for $upstream (run with --write-lock after a pin bump)"
  fi

  if [[ -f "$dest" && -n "$expected" && "$(sha256_of "$dest")" == "$expected" ]]; then
    echo "  ok       $vendored"
    continue
  fi

  echo "  fetch    $vendored"
  fetch_artifact "$upstream" "$dest"

  actual="$(sha256_of "$dest")"
  if [[ $WRITE_LOCK -eq 1 ]]; then
    continue
  fi
  if [[ "$actual" != "$expected" ]]; then
    echo "  MISMATCH $vendored" >&2
    echo "           expected $expected" >&2
    echo "           actual   $actual" >&2
    mismatch=1
  fi
done

if [[ $WRITE_LOCK -eq 1 ]]; then
  {
    echo "# pubky-core-ffi iOS bindings pin. Every artifact fetched by scripts/bootstrap.sh"
    echo "# must match these SHA-256 digests. Regenerate with: scripts/bootstrap.sh --write-lock"
    echo "revision $REVISION"
    for entry in "${ARTIFACTS[@]}"; do
      upstream="${entry%%|*}"
      vendored="${entry##*|}"
      echo "$(sha256_of "$VENDOR_DIR/$vendored")  $upstream"
    done
  } > "$LOCK_FILE"
  echo "bootstrap: wrote $LOCK_FILE"
fi

if [[ $mismatch -ne 0 ]]; then
  fail "checksum verification failed; refusing to use unverified SDK artifacts"
fi

echo "bootstrap: vendored SDK ready at $VENDOR_DIR"

# Second package: pubky-app-specs through UniFFI, built locally from rust/pubky-app-specs-ffi.
if [[ "${SKIP_SPECS_KIT:-0}" == "1" ]]; then
  echo "bootstrap: skipping PubkyAppSpecsKit (SKIP_SPECS_KIT=1)"
elif ! command -v cargo >/dev/null 2>&1; then
  echo "bootstrap: cargo not found; install Rust (https://rustup.rs) to build PubkyAppSpecsKit" >&2
  exit 1
else
  "$REPO_ROOT/rust/pubky-app-specs-ffi/build_ios.sh"
fi
