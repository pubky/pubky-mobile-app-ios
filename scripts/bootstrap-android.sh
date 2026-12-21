#!/usr/bin/env bash
# Installs the pinned toolchain for the Android app (android/) on a Linux x86_64 machine, in the user's home directory:
# a JDK, the Android command-line tools, and the SDK platform, build tools and NDK the version catalog names (the NDK
# cross-compiles the shared Rust crate: scripts/build-android-rust.sh). No sudo, no
# system packages, no change to shell profiles. Safe to run again: whatever is already installed at the pinned version
# is kept, and anything half-installed is replaced.
#
#   scripts/bootstrap-android.sh                    # install; asks you to accept the Android SDK licences
#   scripts/bootstrap-android.sh --accept-licenses  # install and accept them unattended (CI)
#   eval "$(scripts/bootstrap-android.sh --print-env)"   # set JAVA_HOME, ANDROID_HOME and ANDROID_NDK_HOME here
#
# Locations (override with the environment):
#   PUBKY_JDK_DIR      default ~/.local/jdks       the JDK goes in a directory named after its release
#   PUBKY_ANDROID_SDK  default ~/Android/Sdk       ANDROID_HOME is deliberately not read: CI runners set it to a
#                                                 preinstalled SDK this script must not modify
#
# It also writes sdk.dir into android/local.properties (git-ignored), so Gradle finds the SDK without ANDROID_HOME.
# Apple Silicon: see android/README.md; this script refuses to run on anything but Linux x86_64.
# It never needs Xcode, and the iOS build (scripts/bootstrap.sh) never needs anything this script installs.
set -euo pipefail

# --- Pins --------------------------------------------------------------------------------------------------------
# Eclipse Temurin JDK 21 (LTS). Checksum from the Adoptium API (api.adoptium.net) and the release's .sha256.txt.
JDK_RELEASE="jdk-21.0.13.1+2"
JDK_URL="https://github.com/adoptium/temurin21-binaries/releases/download/jdk-21.0.13.1%2B2/OpenJDK21U-jdk_x64_linux_hotspot_21.0.13.1_2.tar.gz"
JDK_SHA256="bb8a93f9ae6e7a693b2b721e85dbeff26ae1a77447985a8d7afcdd9c7cf6222e"
# Android SDK command-line tools 22.0, the newest release whose sdkmanager is the classic Java tool. In 23.0 and 24.0
# sdkmanager is a shim for the new Android CLI, which on first run downloads an unversioned binary
# (dl.google.com/android/cli/latest/...) that no checksum here could cover, and collects usage data unless every call
# passes --no-metrics. Google publishes the SHA-1 in https://dl.google.com/android/repository/repository2-3.xml
# (package cmdline-tools;22.0); the SHA-256 was computed from the file whose SHA-1 matched it. Both are checked.
CMDLINE_TOOLS_VERSION="22.0"
CMDLINE_TOOLS_URL="https://dl.google.com/android/repository/commandlinetools-linux-15859902_latest.zip"
CMDLINE_TOOLS_SHA1="040d3996a65543d22ec4bf73e4c37aa37a8d4af4"
CMDLINE_TOOLS_SHA256="4e4c464f145a7512b57d088ac6c278c03c9eea610886b35a5e0804e74eedf583"
# The SDK packages come from the version catalog; sdkmanager checks each download against the SHA-1 in Google's
# repository manifest.
# -----------------------------------------------------------------------------------------------------------------

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
catalog="$repo_root/android/gradle/libs.versions.toml"
jdk_root="${PUBKY_JDK_DIR:-$HOME/.local/jdks}"
sdk_root="${PUBKY_ANDROID_SDK:-$HOME/Android/Sdk}"
java_home="$jdk_root/$JDK_RELEASE"
sdkmanager="$sdk_root/cmdline-tools/$CMDLINE_TOOLS_VERSION/bin/sdkmanager"

accept_licenses=false
print_env=false
for arg in "$@"; do
  case "$arg" in
    --accept-licenses) accept_licenses=true ;;
    --print-env) print_env=true ;;
    -h|--help) sed -n '2,18p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "error: unknown argument: $arg (see --help)" >&2; exit 2 ;;
  esac
done

log() { echo "bootstrap-android: $*" >&2; }
die() { echo "bootstrap-android: error: $*" >&2; exit 1; }

if [[ "$print_env" == true ]]; then
  [[ -x "$java_home/bin/java" ]] || die "no JDK at $java_home; run scripts/bootstrap-android.sh first"
  [[ -d "$sdk_root/platforms" ]] || die "no Android SDK at $sdk_root; run scripts/bootstrap-android.sh first"
  printf 'export JAVA_HOME=%q\n' "$java_home"
  printf 'export ANDROID_HOME=%q\n' "$sdk_root"
  # The pinned NDK, for scripts/build-android-rust.sh. Absent only before the first run that installs it.
  ndk_dir="$sdk_root/ndk/$(awk -F '"' '/^\[/ { v = ($0 == "[versions]") } v && $1 ~ /^ndk[[:space:]]*=/ { print $2; exit }' "$catalog")"
  if [[ -d "$ndk_dir" ]]; then printf 'export ANDROID_NDK_HOME=%q\n' "$ndk_dir"; fi
  printf 'unset ANDROID_SDK_ROOT\n'
  # shellcheck disable=SC2016 # $PATH is expanded by the shell that evaluates this output.
  printf 'export PATH=%q:"$PATH"\n' "$java_home/bin"
  exit 0
fi

[[ "$(uname -s)" == Linux && "$(uname -m)" == x86_64 ]] \
  || die "this script supports Linux x86_64 only (found $(uname -s) $(uname -m)); see android/README.md for Apple Silicon"
for tool in curl unzip tar sha1sum sha256sum awk; do
  command -v "$tool" > /dev/null || die "$tool is required"
done
[[ -f "$catalog" ]] || die "version catalog not found: $catalog"

# Reads a key from the catalog's [versions] table.
catalog_version() {
  local value
  value="$(awk -F '"' -v key="$1" '
    /^\[/ { in_versions = ($0 == "[versions]") }
    in_versions && $1 ~ "^" key "[[:space:]]*=[[:space:]]*$" { print $2; exit }
  ' "$catalog")"
  [[ -n "$value" ]] || die "$1 is missing from $catalog"
  echo "$value"
}

compile_sdk="$(catalog_version compileSdk).$(catalog_version compileSdkMinor)"
build_tools="$(catalog_version buildTools)"
ndk="$(catalog_version ndk)"
sdk_packages=("platforms;android-$compile_sdk" "build-tools;$build_tools" "ndk;$ndk")

work="$(mktemp -d)"
# An extraction in progress, inside the install root so the final move is atomic; removed with $work if the script
# stops part-way.
staging=""
trap 'rm -rf "$work" ${staging:+"$staging"}' EXIT

# download URL FILE SHA256 [SHA1]: fetches URL to FILE and fails unless every given checksum matches.
download() {
  local url="$1" file="$2" sha256="$3" sha1="${4:-}"
  log "downloading $url"
  curl -fsSL --retry 3 --retry-all-errors -o "$file" "$url"
  echo "$sha256  $file" | sha256sum -c --quiet - || die "SHA-256 mismatch for $url"
  if [[ -n "$sha1" ]]; then
    echo "$sha1  $file" | sha1sum -c --quiet - || die "SHA-1 mismatch for $url"
  fi
}

# --- JDK ---------------------------------------------------------------------------------------------------------
if [[ -x "$java_home/bin/java" ]] && grep -q "^JAVA_RUNTIME_VERSION=\"${JDK_RELEASE#jdk-}" "$java_home/release" 2> /dev/null; then
  log "JDK $JDK_RELEASE already installed at $java_home"
else
  mkdir -p "$jdk_root"
  download "$JDK_URL" "$work/jdk.tar.gz" "$JDK_SHA256"
  staging="$(mktemp -d "$jdk_root/.staging.XXXXXX")"
  tar -xzf "$work/jdk.tar.gz" -C "$staging"
  [[ -x "$staging/$JDK_RELEASE/bin/java" ]] || die "the JDK archive does not contain $JDK_RELEASE/bin/java"
  rm -rf "$java_home"
  mv "$staging/$JDK_RELEASE" "$java_home"
  rm -rf "$staging"
  staging=""
  log "installed JDK $JDK_RELEASE at $java_home"
fi
export JAVA_HOME="$java_home"
# sed reads to the end of its input; `head -1` would close the pipe early and, under pipefail, could fail the script.
"$JAVA_HOME/bin/java" -version 2>&1 | sed -n '1p' >&2

# --- Command-line tools ------------------------------------------------------------------------------------------
clt_dir="$sdk_root/cmdline-tools/$CMDLINE_TOOLS_VERSION"
if [[ -x "$sdkmanager" ]] && grep -qx "Pkg.Revision=$CMDLINE_TOOLS_VERSION" "$clt_dir/source.properties" 2> /dev/null; then
  log "command-line tools $CMDLINE_TOOLS_VERSION already installed at $clt_dir"
else
  mkdir -p "$sdk_root/cmdline-tools"
  download "$CMDLINE_TOOLS_URL" "$work/cmdline-tools.zip" "$CMDLINE_TOOLS_SHA256" "$CMDLINE_TOOLS_SHA1"
  staging="$(mktemp -d "$sdk_root/cmdline-tools/.staging.XXXXXX")"
  unzip -q "$work/cmdline-tools.zip" -d "$staging"
  grep -qx "Pkg.Revision=$CMDLINE_TOOLS_VERSION" "$staging/cmdline-tools/source.properties" \
    || die "the command-line tools archive is not revision $CMDLINE_TOOLS_VERSION"
  rm -rf "$clt_dir"
  mv "$staging/cmdline-tools" "$clt_dir"
  rm -rf "$staging"
  staging=""
  log "installed command-line tools $CMDLINE_TOOLS_VERSION at $clt_dir"
fi

# --- Licences and SDK packages -----------------------------------------------------------------------------------
if [[ "$accept_licenses" == true ]]; then
  # `yes` ends with SIGPIPE when sdkmanager stops reading; that is expected, not a failure.
  { yes || true; } | "$sdkmanager" --sdk_root="$sdk_root" --licenses > /dev/null
elif [[ -t 0 ]]; then
  "$sdkmanager" --sdk_root="$sdk_root" --licenses
else
  die "the Android SDK licences must be accepted: run this script in a terminal, or pass --accept-licenses"
fi

log "installing ${sdk_packages[*]}"
# No terminal input and all output in the log: a licence declined above makes sdkmanager ask again here, and with its
# output in a file that question would wait unseen. With no input it fails instead and the log says why.
"$sdkmanager" --sdk_root="$sdk_root" --install "${sdk_packages[@]}" < /dev/null > "$work/sdkmanager.log" 2>&1 \
  || { cat "$work/sdkmanager.log" >&2; die "sdkmanager failed (a licence that was not accepted stops the install)"; }
for package in "${sdk_packages[@]}"; do
  [[ -d "$sdk_root/${package//;//}" ]] || die "$package is not installed under $sdk_root"
done

# --- local.properties --------------------------------------------------------------------------------------------
local_properties="$repo_root/android/local.properties"
{
  # Keep any other local settings; replace only sdk.dir.
  if [[ -f "$local_properties" ]]; then grep -v '^sdk\.dir=' "$local_properties" || true; fi
  echo "sdk.dir=$sdk_root"
} > "$work/local.properties"
cp "$work/local.properties" "$local_properties"

log "done. Next (the Rust step needs rustup and python3):"
log "  eval \"\$(scripts/bootstrap-android.sh --print-env)\""
log "  scripts/build-android-rust.sh"
log "  cd android && ./gradlew assembleDebug"
