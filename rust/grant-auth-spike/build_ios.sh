#!/usr/bin/env bash
#
# Builds GrantAuthSpike.xcframework (dynamic frameworks, arm64 device + arm64 simulator) plus the
# Swift bindings, and vendors them into Packages/GrantAuthSpikeKit/Vendor/ (git-ignored).
#
# Requirements: rustup with `aarch64-apple-ios` and `aarch64-apple-ios-sim` targets, Xcode CLT.
# Usage: rust/pubky-app-specs-ffi/build_ios.sh
# UNTESTED on Linux. Produces artifacts only inside this spike crate.
set -euo pipefail
cd "$(dirname "$0")"

REPO_ROOT="$(cd ../.. && pwd)"
NAME=GrantAuthSpike
LIB=libgrant_auth_spike.dylib
OUT=target/ios
VENDOR="$PWD/target/ios-vendor"

rustup target add aarch64-apple-ios aarch64-apple-ios-sim >/dev/null

rm -rf "$OUT" && mkdir -p "$OUT/generated"

export IPHONEOS_DEPLOYMENT_TARGET=17.0
cargo build --release --target aarch64-apple-ios
cargo build --release --target aarch64-apple-ios-sim

# Swift bindings in library mode (reads the exported metadata from the compiled dylib).
cargo run --release --bin uniffi-bindgen -- generate \
  --library "target/aarch64-apple-ios/release/$LIB" --language swift --out-dir "$OUT/generated"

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
  <key>CFBundleIdentifier</key><string>app.pubky.mobile.grantspike</string>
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

make_framework aarch64-apple-ios ios-arm64
make_framework aarch64-apple-ios-sim ios-arm64-simulator

xcodebuild -create-xcframework \
  -framework "$OUT/ios-arm64/$NAME.framework" \
  -framework "$OUT/ios-arm64-simulator/$NAME.framework" \
  -output "$OUT/$NAME.xcframework" >/dev/null

rm -rf "$VENDOR"
mkdir -p "$VENDOR/Sources/GrantAuthSpikeKit"
cp -R "$OUT/$NAME.xcframework" "$VENDOR/"
cp "$OUT/generated/${NAME}Bindings.swift" "$VENDOR/Sources/GrantAuthSpikeKit/"
echo "build_ios: vendored $NAME.xcframework into $VENDOR"
