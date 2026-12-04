#!/usr/bin/env bash
#
# Builds PubkyAppSpecs.xcframework (dynamic frameworks, arm64 device + arm64 simulator by default,
# or arm64 simulator only with --simulator-only for CI) plus the Swift bindings, and vendors them
# into Packages/PubkyAppSpecsKit/Vendor/ (git-ignored).
#
# Requirements: rustup with the required Apple targets, Xcode CLT.
# Usage: rust/pubky-app-specs-ffi/build_ios.sh [--simulator-only]
set -euo pipefail

SIMULATOR_ONLY=0
while [[ $# -gt 0 ]]; do
  case "$1" in
    --simulator-only) SIMULATOR_ONLY=1; shift ;;
    -h|--help) sed -n '2,8p' "$0"; exit 0 ;;
    *) echo "build_ios: unknown argument '$1'" >&2; exit 2 ;;
  esac
done

cd "$(dirname "$0")"

REPO_ROOT="$(cd ../.. && pwd)"
NAME=PubkyAppSpecs
LIB=libpubky_app_specs_ffi.dylib
OUT=target/ios
VENDOR="$REPO_ROOT/Packages/PubkyAppSpecsKit/Vendor"

if [[ "$SIMULATOR_ONLY" -eq 1 ]]; then
  rustup target add aarch64-apple-ios-sim >/dev/null
else
  rustup target add aarch64-apple-ios aarch64-apple-ios-sim >/dev/null
fi

rm -rf "$OUT" && mkdir -p "$OUT/generated"

export IPHONEOS_DEPLOYMENT_TARGET=17.0
if [[ "$SIMULATOR_ONLY" -eq 1 ]]; then
  # CI only links the simulator slice; disabling full LTO and single-unit codegen cuts cold builds
  # dramatically while keeping the stripped release dylib layout unchanged.
  export CARGO_PROFILE_RELEASE_LTO="${CARGO_PROFILE_RELEASE_LTO:-off}"
  export CARGO_PROFILE_RELEASE_CODEGEN_UNITS="${CARGO_PROFILE_RELEASE_CODEGEN_UNITS:-16}"
  cargo build --release --target aarch64-apple-ios-sim
  BINDGEN_LIB="target/aarch64-apple-ios-sim/release/$LIB"
else
  cargo build --release --target aarch64-apple-ios
  cargo build --release --target aarch64-apple-ios-sim
  BINDGEN_LIB="target/aarch64-apple-ios/release/$LIB"
fi

# Swift bindings in library mode (reads the exported metadata from the compiled dylib).
# Build the host bindgen CLI in dev profile: it runs once for <1 s, so release LTO only wastes minutes.
cargo run --bin uniffi-bindgen -- generate \
  --library "$BINDGEN_LIB" --language swift --out-dir "$OUT/generated"

make_framework() { # $1 = target triple, $2 = slice dir name
  local fw="$OUT/$2/$NAME.framework"
  mkdir -p "$fw/Headers" "$fw/Modules"
  cp "target/$1/release/$LIB" "$fw/$NAME"
  install_name_tool -id "@rpath/$NAME.framework/$NAME" "$fw/$NAME"
  cp "$OUT/generated/$NAME.h" "$fw/Headers/"
  # Framework-style module map; the module is named after the framework so Clang finds it.
  cat > "$fw/Modules/module.modulemap" <<EOF
framework module $NAME {
  umbrella header "$NAME.h"
  export *
  module * { export * }
}
EOF
  local platform=iPhoneOS
  [[ "$2" == *simulator* ]] && platform=iPhoneSimulator
  cat > "$fw/Info.plist" <<EOF
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
  <key>CFBundleDevelopmentRegion</key><string>en</string>
  <key>CFBundleExecutable</key><string>$NAME</string>
  <key>CFBundleIdentifier</key><string>app.pubky.mobile.specs</string>
  <key>CFBundleInfoDictionaryVersion</key><string>6.0</string>
  <key>CFBundleName</key><string>$NAME</string>
  <key>CFBundlePackageType</key><string>FMWK</string>
  <key>CFBundleShortVersionString</key><string>0.1.0</string>
  <key>CFBundleVersion</key><string>1</string>
  <key>CFBundleSupportedPlatforms</key><array><string>$platform</string></array>
  <key>MinimumOSVersion</key><string>17.0</string>
</dict></plist>
EOF
}

XCFRAMEWORK_ARGS=()
if [[ "$SIMULATOR_ONLY" -eq 0 ]]; then
  make_framework aarch64-apple-ios ios-arm64
  XCFRAMEWORK_ARGS+=(-framework "$OUT/ios-arm64/$NAME.framework")
fi
make_framework aarch64-apple-ios-sim ios-arm64-simulator
XCFRAMEWORK_ARGS+=(-framework "$OUT/ios-arm64-simulator/$NAME.framework")

xcodebuild -create-xcframework \
  "${XCFRAMEWORK_ARGS[@]}" \
  -output "$OUT/$NAME.xcframework" >/dev/null

rm -rf "$VENDOR"
mkdir -p "$VENDOR/Sources/PubkyAppSpecsKit"
cp -R "$OUT/$NAME.xcframework" "$VENDOR/"
cp "$OUT/generated/${NAME}Bindings.swift" "$VENDOR/Sources/PubkyAppSpecsKit/"
echo "build_ios: vendored $NAME.xcframework into $VENDOR"
