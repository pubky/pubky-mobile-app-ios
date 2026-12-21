#!/usr/bin/env bash
# Runs the Android app's instrumented tests on a headless x86_64 emulator, for CI's android-emulator job (GitHub's Linux
# runners, which have KVM). Needs Linux x86_64 with a usable /dev/kvm, and refuses to start without one: an emulator
# without hardware acceleration is too slow to be a test, and some hosts (this repository's Linux server) must never run
# one.
#
#   scripts/ci-android-emulator.sh install      # the pinned emulator, platform-tools and system image, checksummed
#   scripts/ci-android-emulator.sh start        # create the AVD, boot it headless, wait for it, print what it is
#   scripts/ci-android-emulator.sh instrument APP_APK TEST_APK PACKAGE [CLASS]
#                                               # install both, run PACKAGE's tests (only CLASS if given); fail unless
#                                               # the runner reports them all passed
#   scripts/ci-android-emulator.sh instrument-self TEST_APK PACKAGE
#                                               # the same for a library's test APK, which holds the library and
#                                               # instruments itself: PACKAGE is the test APK's own
#   scripts/ci-android-emulator.sh launch APP_APK PACKAGE   # cold start the app, check it is alive, take a screenshot
#   scripts/ci-android-emulator.sh stop         # save logcat, stop the emulator
#   scripts/ci-android-emulator.sh crashed PACKAGE LOGCAT   # print PACKAGE's crash records in LOGCAT; true if any
#
# Locations (environment):
#   PUBKY_EMULATOR_SDK  default ~/android-emulator-sdk   its own SDK root (emulator, platform-tools, system image)
#   PUBKY_EMULATOR_OUT  default ./emulator-output        logs, instrumentation output and screenshots
set -euo pipefail

# --- Pins --------------------------------------------------------------------------------------------------------
# From Google's repository manifests (dl.google.com/android/repository/repository2-3.xml and
# sys-img/google_apis/sys-img2-3.xml), read 21 December 2026: the SHA-1 is Google's, the SHA-256 was computed from the
# file whose SHA-1 matched. Emulator 37.3.10 is the newest on the stable channel (37.4.4 is canary); the image needs
# emulator 36.5.11 or later. The image is API 37.2 (the app's compileSdk and targetSdk) with Google APIs and 16 KiB
# pages, so loading the app's native libraries there also checks their 16 KiB alignment.
EMULATOR_URL="https://dl.google.com/android/repository/emulator-linux_x64-16970787.zip"
EMULATOR_SHA1="5f7314368fc6c05c937f6991bb4106214dc389e7"
EMULATOR_SHA256="a4405349d8a9c52136ab7861e5331dc40e85574bd91cb8889a298a2ff4c52e26"
EMULATOR_REVISION="37.3.10"
PLATFORM_TOOLS_URL="https://dl.google.com/android/repository/platform-tools_r37.0.3-linux.zip"
PLATFORM_TOOLS_SHA1="e1579b288a7ae4e9bc28dedec6a154d78b3c04ed"
PLATFORM_TOOLS_SHA256="214548146cadb2ca3508143d8a1d4be4c59de5bb837253e3ede89ed74cf450d1"
IMAGE_URL="https://dl.google.com/android/repository/sys-img/google_apis/x86_64-ps16k-37.2_r08.zip"
IMAGE_SHA1="1eabe6f94b96c0cf85dbad439b8eecf0ed780ec0"
IMAGE_SHA256="8bf8fcad1ef51190e7abe80292dc00221559fac556efd4aaa04c6acb2ce25f79"
IMAGE_DIR="system-images/android-37.2/google_apis_ps16k/x86_64"
IMAGE_API="37"
IMAGE_PAGE_SIZE="16384"
# -----------------------------------------------------------------------------------------------------------------

AVD_NAME="pubky-ci"
RUNNER="androidx.test.runner.AndroidJUnitRunner"
BOOT_TIMEOUT_SECONDS=600

sdk="${PUBKY_EMULATOR_SDK:-$HOME/android-emulator-sdk}"
out="${PUBKY_EMULATOR_OUT:-$PWD/emulator-output}"
adb="$sdk/platform-tools/adb"
export ANDROID_HOME="$sdk" ANDROID_SDK_ROOT="$sdk" ANDROID_AVD_HOME="$sdk/avd"

log() { echo "ci-android-emulator: $*" >&2; }
die() { echo "ci-android-emulator: error: $*" >&2; exit 1; }

require_kvm() {
  [[ "$(uname -s)" == Linux && "$(uname -m)" == x86_64 ]] || die "Linux x86_64 only (found $(uname -s) $(uname -m))"
  [[ -r /dev/kvm && -w /dev/kvm ]] || die "no usable /dev/kvm: this host cannot run the emulator (see android/README.md)"
}

# fetch URL DEST_DIR SHA1 SHA256: downloads, checks both checksums, unzips into DEST_DIR.
fetch() {
  local url="$1" dest="$2" sha1="$3" sha256="$4" zip
  zip="$sdk/.downloads/$(basename "$url")"
  mkdir -p "$sdk/.downloads" "$dest"
  if ! echo "$sha256  $zip" | sha256sum -c --quiet - 2> /dev/null; then
    log "downloading $url"
    curl -fsSL --retry 3 --retry-all-errors -o "$zip" "$url"
  fi
  echo "$sha256  $zip" | sha256sum -c --quiet - || die "SHA-256 mismatch for $url"
  echo "$sha1  $zip" | sha1sum -c --quiet - || die "SHA-1 mismatch for $url"
  unzip -q -o "$zip" -d "$dest"
}

cmd_install() {
  require_kvm
  rm -rf "${sdk:?}/emulator" "${sdk:?}/platform-tools" "${sdk:?}/$IMAGE_DIR"
  fetch "$EMULATOR_URL" "$sdk" "$EMULATOR_SHA1" "$EMULATOR_SHA256"
  grep -qx "Pkg.Revision=$EMULATOR_REVISION" "$sdk/emulator/source.properties" \
    || die "the emulator archive is not revision $EMULATOR_REVISION"
  fetch "$PLATFORM_TOOLS_URL" "$sdk" "$PLATFORM_TOOLS_SHA1" "$PLATFORM_TOOLS_SHA256"
  fetch "$IMAGE_URL" "$(dirname "$sdk/$IMAGE_DIR")" "$IMAGE_SHA1" "$IMAGE_SHA256"
  [[ -f "$sdk/$IMAGE_DIR/system.img" ]] || die "the system image archive has no x86_64/system.img"
  log "installed emulator $EMULATOR_REVISION, platform-tools and $IMAGE_DIR into $sdk"
}

cmd_start() {
  require_kvm
  [[ -x "$sdk/emulator/emulator" ]] || die "run '$0 install' first"
  mkdir -p "$out" "$ANDROID_AVD_HOME/$AVD_NAME.avd"
  # The AVD by hand: avdmanager only accepts images installed by sdkmanager.
  cat > "$ANDROID_AVD_HOME/$AVD_NAME.ini" << EOF
avd.ini.encoding=UTF-8
path=$ANDROID_AVD_HOME/$AVD_NAME.avd
target=android-$IMAGE_API
EOF
  cat > "$ANDROID_AVD_HOME/$AVD_NAME.avd/config.ini" << EOF
avd.ini.encoding=UTF-8
abi.type=x86_64
hw.cpu.arch=x86_64
hw.cpu.ncore=2
hw.ramSize=4096
disk.dataPartition.size=6G
hw.lcd.width=1080
hw.lcd.height=2400
hw.lcd.density=420
hw.keyboard=yes
hw.gpu.enabled=yes
hw.gpu.mode=swiftshader_indirect
image.sysdir.1=$IMAGE_DIR/
tag.id=google_apis_ps16k
tag.display=Google APIs, 16 KB Page Size
PlayStore.enabled=false
EOF
  log "booting $AVD_NAME"
  nohup "$sdk/emulator/emulator" -avd "$AVD_NAME" -no-window -no-audio -no-boot-anim -no-snapshot \
    -gpu swiftshader_indirect -camera-back none -camera-front none -accel on \
    > "$out/emulator.log" 2>&1 &
  echo $! > "$out/emulator.pid"
  "$adb" start-server > /dev/null
  local waited=0
  until [[ "$("$adb" shell getprop sys.boot_completed 2> /dev/null | tr -d '\r')" == 1 ]]; do
    kill -0 "$(cat "$out/emulator.pid")" 2> /dev/null || { tail -50 "$out/emulator.log" >&2; die "the emulator exited"; }
    (( waited >= BOOT_TIMEOUT_SECONDS )) && { tail -50 "$out/emulator.log" >&2; die "no boot in ${BOOT_TIMEOUT_SECONDS}s"; }
    sleep 5
    waited=$((waited + 5))
  done
  # Fewer moving parts for the tests: no animations, screen on and unlocked.
  for setting in window_animation_scale transition_animation_scale animator_duration_scale; do
    "$adb" shell settings put global "$setting" 0
  done
  "$adb" shell input keyevent 82 || true
  local api abi page
  api="$("$adb" shell getprop ro.build.version.sdk | tr -d '\r')"
  abi="$("$adb" shell getprop ro.product.cpu.abi | tr -d '\r')"
  page="$("$adb" shell getconf PAGE_SIZE | tr -d '\r')"
  log "booted in ${waited}s: API $api, ABI $abi, page size $page, image $IMAGE_DIR r8, emulator $EMULATOR_REVISION"
  [[ "$abi" == x86_64 ]] || die "the emulator's ABI is $abi, not x86_64"
  [[ "$page" == "$IMAGE_PAGE_SIZE" ]] || die "the emulator's page size is $page, not $IMAGE_PAGE_SIZE"
  printf 'api=%s\nabi=%s\npage_size=%s\nimage=%s r8\nemulator=%s\n' "$api" "$abi" "$page" "$IMAGE_DIR" \
    "$EMULATOR_REVISION" > "$out/device.txt"
}

cmd_instrument() {
  [[ $# -ge 3 ]] || die "instrument needs APP_APK TEST_APK PACKAGE [CLASS]"
  local app_apk="$1" test_apk="$2" target="$3" class="${4:-}"
  "$adb" install -r -t "$app_apk" > /dev/null
  "$adb" install -r -t "$test_apk" > /dev/null
  # AGP's test application ID is the app's plus ".test"; the device must list it as an instrumentation of PACKAGE.
  run_instrumentation "$target.test" "$target" "$class" "instrument-${target}${class:+-${class##*.}}"
}

cmd_instrument_self() {
  [[ $# -eq 2 ]] || die "instrument-self needs TEST_APK PACKAGE"
  local test_apk="$1" package="$2"
  "$adb" install -r -t "$test_apk" > /dev/null
  run_instrumentation "$package" "$package" "" "instrument-$package-$(basename "$test_apk" .apk)"
}

# Runs TESTS's instrumentation, which the device must list as targeting TARGET, and only CLASS when it is not empty;
# the output goes to $out/NAME.txt.
run_instrumentation() {
  local tests="$1" target="$2" class="$3" name="$4" result
  "$adb" shell pm list instrumentation | tr -d '\r' | grep -qx "instrumentation:$tests/$RUNNER (target=$target)" \
    || die "no instrumentation $tests/$RUNNER targets $target"
  log "running ${class:-every test} in $tests against $target"
  local args=(shell am instrument -w)
  if [[ -n "$class" ]]; then args+=(-e class "$class"); fi
  args+=("$tests/$RUNNER")
  "$adb" "${args[@]}" | tr -d '\r' | tee "$out/$name.txt"
  result="$(cat "$out/$name.txt")"
  # `am instrument` exits 0 whatever the tests did: the runner's own summary decides.
  if grep -q "FAILURES!!!\|INSTRUMENTATION_FAILED\|Process crashed\|INSTRUMENTATION_ABORTED" <<< "$result" \
      || ! grep -Eq '^OK \([1-9][0-9]* tests?\)$' <<< "$result"; then
    die "instrumented tests did not all pass (see $out/$name.txt)"
  fi
  log "passed: $(grep -E '^OK \(' <<< "$result")"
}

# Crash records that belong to one package, so a crash elsewhere on the emulator (the system, Google Play services, the
# package's own instrumentation process) is not blamed on the app. A Java crash names the process as
# "Process: PACKAGE, PID: n"; a native crash's tombstone names it as ">>> PACKAGE <<<" (the libc "Fatal signal" line
# truncates the name, so it is not used).
cmd_crashed() {
  [[ $# -eq 2 ]] || die "crashed needs PACKAGE LOGCAT"
  local package="$1" logcat="$2"
  [[ -f "$logcat" ]] || { echo "ci-android-emulator: error: no such file: $logcat" >&2; exit 2; }
  grep -F -e "Process: $package, PID:" -e ">>> $package <<<" "$logcat"
}

cmd_launch() {
  [[ $# -eq 2 ]] || die "launch needs APP_APK PACKAGE"
  local apk="$1" package="$2" pid
  "$adb" install -r -t "$apk" > /dev/null
  "$adb" shell am force-stop "$package"
  "$adb" logcat -c
  "$adb" shell am start -W -n "$package/app.pubky.MainActivity" | tr -d '\r' | tee "$out/launch-$package.txt"
  sleep 5
  pid="$("$adb" shell pidof "$package" | tr -d '\r')" || true  # empty when it died; reported below, after the logs
  "$adb" exec-out screencap -p > "$out/launch-$package.png"
  "$adb" logcat -d > "$out/launch-$package-logcat.txt"  # the whole log, kept for the artifact
  [[ -n "$pid" ]] || die "$package is not running 5 s after launch (see $out/launch-$package-logcat.txt)"
  if cmd_crashed "$package" "$out/launch-$package-logcat.txt" >&2; then
    die "$package crashed at launch (see $out/launch-$package-logcat.txt)"
  fi
  log "$package is running (pid $pid); screenshot $out/launch-$package.png"
}

cmd_stop() {
  mkdir -p "$out"
  "$adb" logcat -d > "$out/logcat.txt" 2> /dev/null || true
  "$adb" emu kill > /dev/null 2>&1 || true
  if [[ -f "$out/emulator.pid" ]]; then
    local pid waited=0
    pid="$(cat "$out/emulator.pid")"
    while kill -0 "$pid" 2> /dev/null && (( waited < 30 )); do sleep 1; waited=$((waited + 1)); done
    kill "$pid" 2> /dev/null || true
  fi
}

[[ $# -ge 1 ]] || { sed -n '2,21p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; exit 2; }
command="$1"
shift
case "$command" in
  install) cmd_install "$@" ;;
  start) cmd_start "$@" ;;
  instrument) cmd_instrument "$@" ;;
  instrument-self) cmd_instrument_self "$@" ;;
  launch) cmd_launch "$@" ;;
  stop) cmd_stop "$@" ;;
  crashed) cmd_crashed "$@" ;;
  -h|--help) sed -n '2,21p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//' ;;
  *) die "unknown command: $command (see --help)" ;;
esac
