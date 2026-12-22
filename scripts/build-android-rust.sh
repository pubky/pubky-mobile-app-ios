#!/usr/bin/env bash
# Builds the shared Rust crate (rust/pubky-app-specs-ffi) for the Android app and stages what the rust-adapter module
# consumes into android/rust-adapter/generated/ (git-ignored):
#
#   jniLibs/<abi>/libpubky_app_specs_ffi.so   stripped, one per ABI (arm64-v8a, x86_64)
#   kotlin/app/pubky/rustadapter/ffi/*.kt     the UniFFI Kotlin bindings, every declaration made `internal`
#   maven/                                     rustls-platform-verifier's Kotlin component, from the locked crate
#   test-hooks/jniLibs/<abi>/libpubky_app_specs_ffi_testing.so
#   test-hooks/kotlin/app/pubky/rustadapter/ffi/testhooks/*.kt
#                                              the test library: the same crate with its off-by-default
#                                              `android-test-hooks` feature (src/test_hooks.rs), and its own bindings;
#                                              only rust-adapter's instrumented test APK packages the bindings, and
#                                              only it and the app's debug one the library
#
# then runs the static checks on the libraries (scripts/android_rust.py check-libs: ABI, ELF class and machine, 16 KiB
# LOAD alignment, stripped, needed libraries, no test entry points; check-test-libs: the same for the test library,
# which must export them).
#
#   scripts/build-android-rust.sh                 # both ABIs
#   scripts/build-android-rust.sh --abi x86_64    # one ABI (repeatable); bindings come from the first one built
#
# The Gradle build checks that both ABIs are staged, so a one-ABI run is for working on the crate, not for the app.
#
# Needs: rustup (the crate's rust-toolchain.toml picks the compiler), python3, and the NDK the version catalog pins
# (scripts/bootstrap-android.sh installs it; ANDROID_NDK_HOME, or ANDROID_HOME/ndk/<pin>, locates it). Never needs
# Xcode, and leaves the Apple build (build_ios.sh, the crate's [profile.release]) unchanged: every setting below is
# scoped to an Android target triple or to this script's own cargo invocations.
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
crate="$repo_root/rust/pubky-app-specs-ffi"
catalog="$repo_root/android/gradle/libs.versions.toml"
out="$repo_root/android/rust-adapter/generated"
lib="libpubky_app_specs_ffi.so"
# The test library: its own name, target directory (so the two builds never overwrite each other's outputs) and
# bindings package, never packaged into anything but instrumentation APKs (rust-adapter's, the app's debug one).
test_lib="libpubky_app_specs_ffi_testing.so"
test_target_dir="target/android-test-hooks"
test_package="app.pubky.rustadapter.ffi.testhooks"

log() { echo "build-android-rust: $*" >&2; }
die() { echo "build-android-rust: error: $*" >&2; exit 1; }

abis=()
while [[ $# -gt 0 ]]; do
  case "$1" in
    --abi) [[ $# -ge 2 ]] || die "--abi needs a value"; abis+=("$2"); shift 2 ;;
    -h|--help) sed -n '2,21p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) die "unknown argument: $1 (see --help)" ;;
  esac
done
[[ ${#abis[@]} -gt 0 ]] || abis=(arm64-v8a x86_64)

triple_for() {
  case "$1" in
    arm64-v8a) echo aarch64-linux-android ;;
    x86_64) echo x86_64-linux-android ;;
    *) die "unsupported ABI '$1' (arm64-v8a or x86_64)" ;;
  esac
}
for abi in "${abis[@]}"; do triple_for "$abi" > /dev/null; done
[[ $(printf '%s\n' "${abis[@]}" | sort -u | wc -l) -eq ${#abis[@]} ]] || die "an ABI is given more than once"

for tool in cargo rustup python3; do
  command -v "$tool" > /dev/null || die "$tool is required"
done

catalog_version() {
  local value
  value="$(awk -F '"' -v key="$1" '
    /^\[/ { in_versions = ($0 == "[versions]") }
    in_versions && $1 ~ "^" key "[[:space:]]*=[[:space:]]*$" { print $2; exit }
  ' "$catalog")"
  [[ -n "$value" ]] || die "$1 is missing from $catalog"
  echo "$value"
}

ndk_pin="$(catalog_version ndk)"
# The lowest API level the app runs on is the one the libraries link against.
min_sdk="$(catalog_version minSdk)"

ndk="${ANDROID_NDK_HOME:-}"
if [[ -z "$ndk" && -n "${ANDROID_HOME:-}" ]]; then ndk="$ANDROID_HOME/ndk/$ndk_pin"; fi
[[ -n "$ndk" && -d "$ndk" ]] \
  || die "no NDK found; run scripts/bootstrap-android.sh, then eval \"\$(scripts/bootstrap-android.sh --print-env)\""
grep -qx "Pkg.Revision = $ndk_pin" "$ndk/source.properties" 2> /dev/null \
  || die "the NDK at $ndk is not revision $ndk_pin (gradle/libs.versions.toml)"

case "$(uname -s)-$(uname -m)" in
  Linux-x86_64) host_tag=linux-x86_64 ;;
  Darwin-*) host_tag=darwin-x86_64 ;; # The NDK ships universal macOS binaries under this name.
  *) die "no NDK prebuilt toolchain for $(uname -s) $(uname -m)" ;;
esac
toolchain="$ndk/toolchains/llvm/prebuilt/$host_tag/bin"
[[ -x "$toolchain/clang" ]] || die "no clang in $toolchain"

cd "$crate"
# The toolchain file names the compiler; rustup installs the targets for it.
for abi in "${abis[@]}"; do rustup target add "$(triple_for "$abi")" > /dev/null; done

# Only this script's cargo runs see these. Keep the symbol table in the library the bindings are generated from (UniFFI
# reads its metadata from it); the copies that get packaged are stripped below.
export CARGO_PROFILE_RELEASE_STRIP=none
export CARGO_TERM_COLOR="${CARGO_TERM_COLOR:-auto}"

built=()
for abi in "${abis[@]}"; do
  triple="$(triple_for "$abi")"
  upper="$(echo "$triple" | tr 'a-z-' 'A-Z_')"
  lower="${triple//-/_}"
  clang="$toolchain/$triple$min_sdk-clang"
  [[ -x "$clang" ]] || die "no $triple$min_sdk-clang in $toolchain"
  # Target-scoped: the host build of uniffi-bindgen and any build script compiled for the host are untouched.
  # 16 KiB pages: every LOAD segment aligned to 16384 (Android 15+ devices may use 16 KiB pages; NDK r28+ already
  # defaults to it, this keeps it explicit for the Rust link).
  rustflags="-C link-arg=-Wl,-z,max-page-size=16384"
  export "CARGO_TARGET_${upper}_LINKER=$clang"
  export "CARGO_TARGET_${upper}_RUSTFLAGS=$rustflags"
  export "CC_${lower}=$clang"
  export "CXX_${lower}=$clang++"
  export "AR_${lower}=$toolchain/llvm-ar"
  export "RANLIB_${lower}=$toolchain/llvm-ranlib"
  log "building $triple (API $min_sdk) for $abi"
  cargo build --locked --release --lib --target "$triple"
  # The test library: the same profile (panic = "abort" included), plus the feature and its own SONAME.
  log "building the test library for $abi"
  env CARGO_TARGET_DIR="$test_target_dir" "CARGO_TARGET_${upper}_RUSTFLAGS=$rustflags -C link-arg=-Wl,-soname,$test_lib" \
    cargo build --locked --release --lib --target "$triple" --features android-test-hooks
  built+=("$abi")
done

rm -rf "$out.tmp"
mkdir -p "$out.tmp/jniLibs" "$out.tmp/kotlin" "$out.tmp/bindgen" "$out.tmp/test-hooks/jniLibs" "$out.tmp/test-hooks/kotlin"

# Host bindgen from the same lockfile, so its UniFFI is the one the libraries were built with. Dev profile: it runs
# once, for under a second. Bindings are generated from every ABI and must be identical.
first=""
for abi in "${built[@]}"; do
  triple="$(triple_for "$abi")"
  cargo run --locked --quiet --bin uniffi-bindgen -- generate \
    --library "target/$triple/release/$lib" --language kotlin --out-dir "$out.tmp/bindgen/$abi"
  if [[ -z "$first" ]]; then
    first="$abi"
  elif ! diff -r "$out.tmp/bindgen/$first" "$out.tmp/bindgen/$abi" > /dev/null; then
    die "the Kotlin bindings generated from $first and $abi differ"
  fi
done
python3 -I "$repo_root/scripts/android_rust.py" internalize "$out.tmp/bindgen/$first" "$out.tmp/kotlin"

# The test library's bindings, the same way, then moved to their own package and library name so they sit beside the
# production bindings in the test APK. UniFFI 0.25.3 takes no --config in library mode, so internalize does the move.
for abi in "${built[@]}"; do
  triple="$(triple_for "$abi")"
  cargo run --locked --quiet --bin uniffi-bindgen -- generate \
    --library "$test_target_dir/$triple/release/$lib" --language kotlin --out-dir "$out.tmp/bindgen/test-hooks-$abi"
  if ! diff -r "$out.tmp/bindgen/test-hooks-$first" "$out.tmp/bindgen/test-hooks-$abi" > /dev/null; then
    die "the test library's Kotlin bindings generated from $first and $abi differ"
  fi
done
python3 -I "$repo_root/scripts/android_rust.py" internalize --package "$test_package" --library "pubky_app_specs_ffi_testing" \
  "$out.tmp/bindgen/test-hooks-$first" "$out.tmp/test-hooks/kotlin"

# Packaged copies: stripped of the symbol table and debug info; the dynamic symbols JNA resolves stay.
for abi in "${built[@]}"; do
  triple="$(triple_for "$abi")"
  mkdir -p "$out.tmp/jniLibs/$abi" "$out.tmp/test-hooks/jniLibs/$abi"
  "$toolchain/llvm-strip" --strip-all -o "$out.tmp/jniLibs/$abi/$lib" "target/$triple/release/$lib"
  "$toolchain/llvm-strip" --strip-all -o "$out.tmp/test-hooks/jniLibs/$abi/$test_lib" \
    "$test_target_dir/$triple/release/$lib"
done

# rustls-platform-verifier's Kotlin component ships inside its -android crate as a local Maven repository. Take it from
# the crate the lockfile resolves for Android, never from a guessed path.
verifier_dir="$(cargo metadata --locked --format-version 1 --filter-platform "$(triple_for "${built[0]}")" \
  | python3 -I -c '
import json, os, sys
packages = [p for p in json.load(sys.stdin)["packages"] if p["name"] == "rustls-platform-verifier-android"]
if len(packages) != 1:
    sys.exit("expected exactly one rustls-platform-verifier-android in the lockfile, found %d" % len(packages))
print(os.path.dirname(packages[0]["manifest_path"]))
')"
[[ -d "$verifier_dir/maven" ]] || die "no maven/ directory in $verifier_dir"
cp -R "$verifier_dir/maven" "$out.tmp/maven"
rm -rf "$out.tmp/bindgen"

python3 -I "$repo_root/scripts/android_rust.py" check-libs "$out.tmp/jniLibs" "${built[@]}"
python3 -I "$repo_root/scripts/android_rust.py" check-test-libs "$out.tmp/test-hooks/jniLibs" "${built[@]}"

rm -rf "$out"
mv "$out.tmp" "$out"
log "staged ${built[*]} into $out"
