#!/usr/bin/env bash
#
# Copies a built pubky-app-specs UniFFI framework into the git-ignored Packages/PubkyAppSpecsKit/Vendor/.
#
# Interim: until the pubky-app-specs repository publishes `bindings/ios` (at which point this becomes
# an entry in Dependencies.lock handled by bootstrap.sh), the framework is produced by the
# pubky-app-specs-ffi-spike crate: `cd <spike> && ./build_ios.sh`.
#
# Usage: scripts/vendor-specs-kit.sh <path-to-spike-crate>   (default: ../pubky-app-specs-ffi-spike)
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SPIKE="${1:-$REPO_ROOT/../pubky-app-specs-ffi-spike}"
SRC="$SPIKE/bindings/ios"
DEST="$REPO_ROOT/Packages/PubkyAppSpecsKit/Vendor"

[[ -d "$SRC/PubkyAppSpecs.xcframework" ]] || { echo "vendor-specs-kit: $SRC/PubkyAppSpecs.xcframework not found; run $SPIKE/build_ios.sh first" >&2; exit 1; }
[[ -f "$SRC/PubkyAppSpecsBindings.swift" ]] || { echo "vendor-specs-kit: $SRC/PubkyAppSpecsBindings.swift not found" >&2; exit 1; }

rm -rf "$DEST"
mkdir -p "$DEST/Sources/PubkyAppSpecsKit"
cp -R "$SRC/PubkyAppSpecs.xcframework" "$DEST/"
cp "$SRC/PubkyAppSpecsBindings.swift" "$DEST/Sources/PubkyAppSpecsKit/"
echo "vendor-specs-kit: vendored into $DEST"
