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
#   scripts/ci-android-emulator.sh features SHRUNK_APK      # the app's features after release's R8: FEATURE_TESTS
#                                               # against the shrunk build, of which exactly those have to run
#                                               # and pass, then its testnet run, also when a test failed
#                                               # (android/README.md, "The features under R8"). Needs what testnet needs
#   scripts/ci-android-emulator.sh journeys SHRUNK_APK      # the first half of that alone, on any emulator
#   scripts/ci-android-emulator.sh launch APP_APK PACKAGE   # cold start the app, check that it shows its signed-out
#                                               # screen and stays alive, take a screenshot
#   scripts/ci-android-emulator.sh testnet-build            # build the disposable testnet (the crate's tests)
#   scripts/ci-android-emulator.sh testnet APP_APK TEST_APK # the debug app's account code against that testnet
#                                               # (app.pubky.testnet, android/README.md): clears the debug app's data
#                                               # and cuts the emulator off every network but this host's loopback
#   scripts/ci-android-emulator.sh testnet SHRUNK_APK       # the same for the shrunk build, which holds its tests
#   scripts/ci-android-emulator.sh upgrade-build DIR        # builds what upgrade installs, the shrunk build three times, into DIR
#   scripts/ci-android-emulator.sh upgrade DIR              # an update and a recovery build over the data of the version before,
#                                               # against the testnet (android/README.md, "An update and a recovery build")
#   scripts/ci-android-emulator.sh step-passed CLASS METHOD OUTPUT  # whether `am instrument -r` ran just that, and it passed
#   scripts/ci-android-emulator.sh stop         # save logcat, stop the emulator
#   scripts/ci-android-emulator.sh shows TAG WINDOW         # whether WINDOW, of `uiautomator dump`, has an element with that test tag
#   scripts/ci-android-emulator.sh crashed PACKAGE LOGCAT   # print PACKAGE's crash records in LOGCAT; true if any
#
# Locations (environment):
#   PUBKY_EMULATOR_SDK  default ~/android-emulator-sdk   its own SDK root (emulator, platform-tools, system image)
#   PUBKY_EMULATOR_OUT  default ./emulator-output        logs, instrumentation output and screenshots
#   PUBKY_POSTGRES_BIN  default the newest /usr/lib/postgresql/*/bin   for testnet's own PostgreSQL cluster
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
# The guest's memory in MB, half the runner's 16 GB. With 4096, Android's low-memory killer sometimes stopped up to
# dozens of processes in the first minutes after boot, now and then the app under test ("Process crashed" before any
# test ran).
RAM_MB=8192

sdk="${PUBKY_EMULATOR_SDK:-$HOME/android-emulator-sdk}"
out="${PUBKY_EMULATOR_OUT:-$PWD/emulator-output}"
adb="$sdk/platform-tools/adb"
build_sdk="${ANDROID_HOME:-}"  # the one Gradle builds with, for upgrade-build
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
hw.ramSize=$RAM_MB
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
  local api abi page memory
  api="$("$adb" shell getprop ro.build.version.sdk | tr -d '\r')"
  abi="$("$adb" shell getprop ro.product.cpu.abi | tr -d '\r')"
  page="$("$adb" shell getconf PAGE_SIZE | tr -d '\r')"
  memory="$("$adb" shell cat /proc/meminfo | tr -d '\r' | awk '/^MemTotal:/ { print $2 }')"
  log "booted in ${waited}s: API $api, ABI $abi, page size $page, memory $memory kB, image $IMAGE_DIR r8, \
emulator $EMULATOR_REVISION"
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

# The sign-in screen's test tag (TestTags.SCREEN_SIGN_IN), which AccountRoot hands to the system as a resource ID: so the
# real app's first screen is recognised from outside the app, without a test APK or a keep rule for one.
SIGNED_OUT_SCREEN="screen.signIn"
LAUNCH_TIMEOUT_SECONDS=60

cmd_shows() {
  [[ $# -eq 2 ]] || die "shows needs TAG WINDOW"
  grep -F "resource-id=\"$1\"" "$2" > /dev/null
}

# Dumps what is on the screen to WINDOW. A dump that fails leaves none behind, on the device or here.
window_shows() {
  local window="$2" on_device=/data/local/tmp/pubky-window.xml
  rm -f "$window"
  timeout 30 "$adb" shell "rm -f $on_device; uiautomator dump $on_device > /dev/null 2>&1; cat $on_device" > "$window" 2> /dev/null || return 1
  cmd_shows "$1" "$window"
}

cmd_launch() {
  [[ $# -eq 2 ]] || die "launch needs APP_APK PACKAGE"
  local apk="$1" package="$2" pid shown=""
  "$adb" install -r -t "$apk" > /dev/null
  "$adb" shell am force-stop "$package"
  "$adb" logcat -c
  "$adb" shell am start -W -n "$package/app.pubky.MainActivity" | tr -d '\r' | tee "$out/launch-$package.txt"
  sleep 5
  if within "$LAUNCH_TIMEOUT_SECONDS" window_shows "$SIGNED_OUT_SCREEN" "$out/launch-$package-window.xml"; then shown=yes; fi
  pid="$("$adb" shell pidof "$package" | tr -d '\r')" || true  # empty when it died; reported below, after the logs
  "$adb" exec-out screencap -p > "$out/launch-$package.png"
  "$adb" logcat -d > "$out/launch-$package-logcat.txt"  # the whole log, kept for the artifact
  [[ -n "$pid" ]] || die "$package is not running after its launch (see $out/launch-$package-logcat.txt)"
  if cmd_crashed "$package" "$out/launch-$package-logcat.txt" >&2; then
    die "$package crashed at launch (see $out/launch-$package-logcat.txt)"
  fi
  [[ -n "$shown" ]] || die "$package does not show $SIGNED_OUT_SCREEN (see $out/launch-$package.png and -window.xml)"
  log "$package is running (pid $pid) and shows $SIGNED_OUT_SCREEN; screenshot $out/launch-$package.png"
}

# --- The features under R8 -----------------------------------------------------------------------------------------

SHRUNK_APP="app.pubky.mobile.shrunk"
# CLASS or CLASS#METHOD of src/androidTest and src/androidTestDebug, without the leading "app.pubky.": what behind the
# sign-in screen reads or writes something, calls the crate or a library, or keeps something. Not every test, which would
# take half an hour: large text, layouts and most repeated failures are left to the debug run.
FEATURE_TESTS=(
  # The account: its screens, the wallets, the links back, the encrypted records with Keystore keys, migration's screen.
  account.AccountJourneyTest
  account.RealAccountTest
  account.AccountFeedJourneyTest
  auth.WalletHandoffTest
  auth.AuthCallbackDeliveryTest
  session.EncryptedStoresKeystoreTest
  migration.MigrationScreenTest#confirmStartsTheUpdateOrSignsOut
  migration.MigrationScreenTest#runningShowsTheStepTheCountAndWhetherItGoesOnFromBefore
  migration.MigrationScreenTest#everyBlockedReasonSaysWhatToDoAndCanBeRetriedOrLeft
  migration.MigrationScreenTest#theSummarySaysWhatWasLeftOutAndOnlyGoesOn
  # Signing up, with libphonenumber's rules, and the onboarding.
  signup.SignupJourneyTest#aNewUserSignsUpWithRingAfterOneWrongCode
  signup.SignupJourneyTest#aKilledProcessKeepsOnlyTheInviteCode
  onboarding.OnboardingJourneyTest#aNewAccountCreatesItsProfileFollowsPeopleAndIsWelcomedAtHome
  # Writing, with drafts, attachments, articles and covers.
  compose.ComposerJourneyTest
  compose.AttachmentsJourneyTest
  compose.ArticleJourneyTest#anArticleWithACoverIsPublishedShownAtOnceAndEdited
  compose.ArticleJourneyTest#aDraftComesBackAsAnArticleWithoutItsCover
  collections.CoverPickerTest
  collections.NewCollectionJourneyTest#theFirstCollectionIsMadeWithACoverAfterARefusalAndItsPageOpens
  # The files themselves: pictures without their metadata, videos cleaned, staging and hashing.
  attachments.PicturePreparerTest
  attachments.StagedUploadTest
  attachments.StagingTest#aPictureOfTheMediaStoreIsStaged
  attachments.VideoCleanerOnDeviceTest
  profile.DeviceAvatarToolsTest
  profile.EditProfileJourneyTest#aPickedAvatarIsCroppedUploadedWithoutItsPlaceAndShownOnTheViewersPosts
  # Media3.
  media.PlaybackJourneyTest#aVideoPlaysInItsCardToItsEndAndNothingIsRequestedBefore
  media.PlaybackJourneyTest#anAudioFilePlaysAndPausesAndStartingAnotherPausesIt
  media.PlaybackJourneyTest#aFileThatIsBrokenOrRefusedSaysSoAndIsTriedAgainOnlyByPlay
  media.PlaybackJourneyTest#aFileOfKnownLengthGoesOnFromWhereItBrokeOffToItsEnd
  # Preferences, recent searches, read marks, saved feeds.
  settings.SettingsJourneyTest#everyNotificationIsOneSwitchThatSaysItsStateAndIsStored
  settings.SettingsJourneyTest#aSwitchThatDidNotReachTheHomeserverStaysAndIsSentAtTheNextSync
  settings.SettingsJourneyTest#mutedUsersAreNamedOpenTheirProfileAndCanBeUnmuted
  search.SearchJourneyTest#aTextFindsPostsOneOpensAndBackReturnsToThePlaceAndTheSearchIsRememberedUntilCleared
  search.SearchJourneyTest#aHolderRebuiltAfterProcessDeathReturnsToTheTextAndThePlace
  notifications.NotificationsJourneyTest#theBadgeGoesWhenTheListIsShownWhileWhatWasNewKeepsItsDot
  notifications.NotificationsJourneyTest#aFilterShowsOneTypeAndPagesOnUntilItFindsSome
  notifications.NotificationsJourneyTest#aRowOpensItsPostOrProfileAndADeletedPostNothing
  notifications.NotificationsJourneyTest#theTabAndTheFilterSurviveARotationAndTheEndOfTheProcess
  feeds.SavedFeedsJourneyTest#aSavedFeedListsItsPostsAndLeavesTheDrawersFilterForItsOwnTab
  feeds.SavedFeedWritesJourneyTest#aFeedIsCreatedAfterAFailureThenRenamedAndDeleted
  # The support desk's forms, and the account's deletion.
  support.FeedbackJourneyTest
  support.ReportJourneyTest#aReportIsRefusedOnceThenSentAndCopyrightLeadsToTheWebsForm
  deletion.DeleteAccountJourneyTest#cancelledFirstAndThenDeletedWithARetryOnANarrowPhoneAtTwiceTheTextSize
)

# The tests FEATURE_TESTS stands for, CLASS#METHOD a line. A class's are read from its source, not from the APK: R8 may have
# taken a test out of a class that kept its name, and the runner says nothing about a test it does not find.
selected_tests() {
  local name class source sources
  sources="$(cd "$(dirname "${BASH_SOURCE[0]}")/../android/app/src" && pwd)"
  for name in "${FEATURE_TESTS[@]}"; do
    class="app.pubky.${name%%#*}"
    source="$(find "$sources"/androidTest*/kotlin -path "*/${class//.//}.kt")"
    [[ -f "$source" ]] || die "not one source file for $class: ${source:-none}"
    if [[ "$name" == *#* ]]; then echo "$class#${name#*#}"; continue; fi
    awk -v class="$class" '
      /^[[:space:]]*@Test/ { test = 1 }
      test && match($0, /fun [A-Za-z0-9_]+\(/) { print class "#" substr($0, RSTART + 4, RLENGTH - 5); test = 0 }' "$source"
  done
}

# How each test in OUTPUT, of `am instrument -r`, ended: CLASS#METHOD a line, and after it the code of one that did not pass
# (-1 and -2 failed, -3 ignored, -4 gave up on an assumption). A status without a test's name is a measurement a test sends.
ended_tests() {
  awk '
    /^INSTRUMENTATION_STATUS: class=/ { class = substr($0, length("INSTRUMENTATION_STATUS: class=") + 1) }
    /^INSTRUMENTATION_STATUS: test=/ { test = substr($0, length("INSTRUMENTATION_STATUS: test=") + 1) }
    /^INSTRUMENTATION_STATUS_CODE: / {
      if (test != "" && $2 != 1) print class "#" test ($2 == 0 ? "" : " ended with " $2)
      class = test = ""
    }' "$1"
}

cmd_journeys() {
  [[ $# -eq 1 ]] || die "journeys needs SHRUNK_APK"
  local selected ended names output="$out/instrument-$SHRUNK_APP.txt"
  mkdir -p "$out"
  selected="$(selected_tests | LC_ALL=C sort)"
  names="$(printf ',app.pubky.%s' "${FEATURE_TESTS[@]}")"
  "$adb" install -r -t "$1" > /dev/null
  log "running $(wc -l <<< "$selected") tests in $SHRUNK_APP"
  "$adb" shell am instrument -w -r -e class "${names#,}" "$SHRUNK_APP/$RUNNER" | tr -d '\r' | tee "$output"
  ended="$(ended_tests "$output" | LC_ALL=C sort)"
  # "<" was selected and did not pass, ">" is what ended otherwise.
  diff <(echo "$selected") <(echo "$ended") >&2 || die "not exactly the selected tests ran and passed (see $output)"
  if grep -q "Process crashed\|INSTRUMENTATION_FAILED\|INSTRUMENTATION_ABORTED\|FAILURES!!!" "$output" \
      || ! grep -qx "INSTRUMENTATION_CODE: -1" "$output"; then
    die "the run did not end well (see $output)"
  fi
  log "passed: exactly the $(wc -l <<< "$selected") selected tests"
}

cmd_features() {
  [[ $# -eq 1 ]] || die "features needs SHRUNK_APK"
  local failed=""
  # Each as a run of this script, so that one's failure neither hides the other's nor turns `set -e` off inside it.
  "$BASH" "${BASH_SOURCE[0]}" journeys "$1" || failed+=" the journeys;"
  "$BASH" "${BASH_SOURCE[0]}" testnet "$1" || failed+=" the account against the testnet;"
  [[ -z "$failed" ]] || die "failed under R8:$failed see above and $out"
}

# --- The account against a testnet ---------------------------------------------------------------------------------

DEBUG_APP="app.pubky.mobile.debug"
TESTNET_CLASS="app.pubky.testnet.TestnetAccountTest"
TESTNET_RUNNER="app.pubky.testnet.TestnetRunner"
# The one step of another class, and with another application, the release build's.
APPLICATION_STEP="theAccountOutlivesItsActivity"
APPLICATION_CLASS="app.pubky.testnet.PubkyApplicationTest"
APPLICATION_RUNNER="app.pubky.testnet.ReleaseApplicationRunner"
TESTNET_SERVICE="auth::testnet::networking::device::serve"
# The test methods, one process each. A name after "+" goes on from what the step before it left on the device; the
# others start a chain, on a device with no data of the app's.
TESTNET_STEPS=(
  signIn +restoreAfterKill +offlineThenRetry +concurrentRefresh +revokedWhileSignedIn
  signIn +revokedWhileDead
  pendingBeforeKill +approvedAfterKill
  signerRefuses
  signIn +publishAndReply +lostAnswerThenRetry +editKeepsTheRest +deleteLeavesNothing
    +shownBeforeNexusHasIt +shownOnceAfterAKill +composerRetriesALostAnswer +offlineIsTakenBack
    +deletedPostsLeaveTheCounts +deletedPostsLeaveTombstones +signOutWhileWriting +revokedWhileWriting
  signIn +followAndUnfollow +tagAndUntag +postWithFiles +lostAnswersWithFiles +refusedPostTakesItsFilesBack +oldFilesOfADeletedPost
  onboardingTakesTheProfileThatIsThere +onboardingEndsInHome +homeAfterTheOnboarding
  signIn +signOut
  deleteAccount
  migratesOldData
  "$APPLICATION_STEP"
)

cmd_testnet_build() {
  [[ $# -eq 0 ]] || die "testnet-build takes no argument"
  local crate channel
  crate="$(cd "$(dirname "${BASH_SOURCE[0]}")/../rust/pubky-app-specs-ffi" && pwd)"
  mkdir -p "$out"
  channel="$(awk -F '"' '/^channel =/ { print $2; exit }' "$crate/rust-toolchain.toml")"
  rustup toolchain install "$channel" --profile minimal --no-self-update >&2
  # The profile of CI's rust-linux-tests job, whose cache this build reuses.
  (cd "$crate" && CARGO_INCREMENTAL=0 CARGO_PROFILE_DEV_DEBUG=line-tables-only \
    cargo test --locked --lib --no-run --message-format=json-render-diagnostics) \
    | python3 -c '
import json, sys
found = [a["executable"] for a in map(json.loads, sys.stdin) if a.get("executable") and a["profile"]["test"]]
sys.exit(f"expected one test binary, found {found}") if len(found) != 1 else print(found[0])' > "$out/testnet-binary.txt"
  log "built $(cat "$out/testnet-binary.txt")"
}

# Whether OUTPUT, of `am instrument -r`, says that exactly METHOD of CLASS ran, to its end, and passed. A test that was
# ignored (-3) or gave up on an assumption (-4), another test, a second one or a crash is no pass.
cmd_step_passed() {
  [[ $# -eq 3 ]] || die "step-passed needs CLASS METHOD OUTPUT"
  tr -d '\r' < "$3" | awk -v class="$1" -v method="$2" '
    /^INSTRUMENTATION_STATUS: class=/ { c = substr($0, length("INSTRUMENTATION_STATUS: class=") + 1) }
    /^INSTRUMENTATION_STATUS: test=/ { t = substr($0, length("INSTRUMENTATION_STATUS: test=") + 1) }
    /^INSTRUMENTATION_STATUS_CODE: / {
      if ($2 == 1) next  # the start of a test
      ended++
      if ($2 == 0 && c == class && t == method) passed++
    }
    /^INSTRUMENTATION_CODE: -1$/ { finished = 1 }
    /Process crashed|INSTRUMENTATION_FAILED|INSTRUMENTATION_ABORTED/ { crashed = 1 }
    END { exit !(ended == 1 && passed == 1 && finished && !crashed) }'
}

# The serial of this script's own emulator, which must be the only device there is: `testnet` deletes an app's data and
# cuts the device off.
testnet_device() {
  local devices name
  devices="$(timeout 20 "$adb" devices | tr -d '\r' | awk 'NR > 1 && NF { print $1 }')"
  [[ "$devices" =~ ^emulator-[0-9]+$ ]] || die "testnet needs one device, an emulator; found: ${devices:-none}"
  name="$(timeout 20 "$adb" -s "$devices" emu avd name | tr -d '\r' | awk 'NR == 1')"
  [[ "$name" == "$AVD_NAME" ]] || die "testnet only runs on the emulator $AVD_NAME, not on '$name'"
  echo "$devices"
}

device() { timeout -k 5 120 "$adb" -s "$serial" "$@"; }
# For what is asked again and again, and for the cleanup.
quick_device() { timeout -k 2 10 "$adb" -s "$serial" "$@"; }

# Up to SECONDS for a command to succeed, and what its last call takes. A call that can hang needs a limit of its own.
within() {
  local deadline=$((SECONDS + $1))
  shift
  until "$@"; do
    (( SECONDS < deadline )) || return 1
    sleep 0.5
  done
}

# Not grep -q, here and below: it ends at the first match, and pipefail makes the broken pipe before it a failure.
no_default_network() { quick_device shell dumpsys connectivity | tr -d '\r' | grep -x 'Active default network: none' > /dev/null; }
# The device has to say so: no answer is not "gone".
app_is_gone() { [[ "$(quick_device shell "pidof $app || echo gone" | tr -d '\r')" == gone ]]; }
service_ended() { ! kill -0 "$service" 2> /dev/null; }

testnet_cleanup() {
  local status=$?
  set +e
  # The host first, so that no device keeps it from being stopped.
  if [[ -n "${service:-}" ]]; then
    exec {service_stdin}>&-  # the service ends when its stdin does
    within 20 service_ended || kill -9 "$service"
  fi
  [[ -n "${postgres:-}" ]] && "$postgres/pg_ctl" -D "$work/pg" -m immediate -w -t 20 stop > /dev/null
  [[ -n "${work:-}" ]] && rm -rf "$work"
  if [[ -n "${serial:-}" ]]; then
    quick_device shell am force-stop "$app"
    quick_device reverse --remove-all
    quick_device shell svc wifi enable
    quick_device shell svc data enable
    quick_device shell cmd connectivity airplane-mode disable
  fi > /dev/null 2>&1
  exit "$status"
}

free_port() { python3 -c 'import socket; s = socket.socket(); s.bind(("127.0.0.1", 0)); print(s.getsockname()[1])'; }

# The testnet's host side: a disposable PostgreSQL cluster on loopback, and the service. Sets control, gate, pkarr_relay
# and inbox.
start_testnet() {
  local binary port name value
  control="" gate="" pkarr_relay="" inbox=""
  binary="$(cat "$out/testnet-binary.txt" 2> /dev/null)" && [[ -x "$binary" ]] || die "run '$0 testnet-build' first"
  # shellcheck disable=SC2012  # version directories
  local bin="${PUBKY_POSTGRES_BIN:-$(ls -d /usr/lib/postgresql/*/bin 2> /dev/null | sort -V | tail -1)}"
  [[ -x "$bin/initdb" ]] || die "no PostgreSQL programs in '$bin'"
  "$bin/initdb" -D "$work/pg" -U postgres -A trust > /dev/null
  port="$(free_port)"
  postgres="$bin"  # from here there is a cluster to stop
  "$bin/pg_ctl" -D "$work/pg" -l "$logs-postgres.log" -w -t 60 \
    -o "-c listen_addresses=127.0.0.1 -p $port -k $work -c fsync=off" start > /dev/null
  "$bin/createuser" -h 127.0.0.1 -p "$port" -U postgres --createdb runner

  mkfifo "$work/stdin"
  TEST_PUBKY_CONNECTION_STRING="postgres://runner@127.0.0.1:$port/postgres" PUBKY_DEVICE_TESTNET_OUT="$work/testnet" \
    "$binary" --ignored --exact "$TESTNET_SERVICE" --nocapture < "$work/stdin" > "$logs.log" 2>&1 &
  service=$!
  exec {service_stdin}> "$work/stdin"  # held open for as long as this script runs
  service_is_up() { [[ -f "$work/testnet" ]] || service_ended; }
  within 60 service_is_up && [[ -f "$work/testnet" ]] || { tail -30 "$logs.log" >&2; die "the testnet did not start"; }
  while IFS='=' read -r name value; do
    case "$name" in control | gate | pkarr_relay | inbox) printf -v "$name" %s "$value" ;; esac
  done < "$work/testnet"
}

cmd_testnet() {
  [[ $# -eq 1 || $# -eq 2 ]] || die "testnet needs APP_APK TEST_APK, or SHRUNK_APK"
  local apk
  # Not local: testnet_cleanup reads them when the script exits.
  if [[ $# -eq 2 ]]; then
    app="$DEBUG_APP" tests="$DEBUG_APP.test" logs="$out/testnet"
  else
    app="$SHRUNK_APP" tests="$SHRUNK_APP" logs="$out/shrunk-testnet"
  fi
  open_testnet
  for apk in "$@"; do device install -r -t "$apk" > /dev/null; done
  require_runners
  run_steps "${TESTNET_STEPS[@]}"
}

# The testnet, and the emulator with no way to anything else. For $app, whose steps run_steps then runs.
open_testnet() {
  local port
  serial="$(testnet_device)"
  mkdir -p "$out"
  work="$(mktemp -d)"
  trap testnet_cleanup EXIT
  start_testnet
  # The same port numbers on the device: the homeserver's record names 127.0.0.1 and the gate's.
  for port in "$control" "$gate" "$(url_port "$pkarr_relay")" "$(url_port "$inbox")"; do
    device reverse "tcp:$port" "tcp:$port" > /dev/null
  done
  device shell cmd connectivity airplane-mode enable
  device shell svc wifi disable
  device shell svc data disable
  within 30 no_default_network || die "the emulator still has a network"
}

require_runners() {
  local runner
  for runner in "$TESTNET_RUNNER" "$APPLICATION_RUNNER"; do
    device shell pm list instrumentation | tr -d '\r' \
      | grep -x "instrumentation:$tests/$runner (target=$app)" > /dev/null || die "no instrumentation $runner targets $app"
  done
}

# TESTNET_STEPS or UPGRADE_STEPS, which says what a step is.
run_steps() {
  local step method output ended count=0 failed=0 broken="" class runner
  for step in "$@"; do
    case "$step" in
      new:* | over:* | refused:*) "install_${step%%:*}" "${step#*:}"; continue ;;
    esac
    method="${step#+}"
    class="$TESTNET_CLASS" runner="$TESTNET_RUNNER"
    if [[ "$method" == "$APPLICATION_STEP" ]]; then class="$APPLICATION_CLASS" runner="$APPLICATION_RUNNER"; fi
    device shell am force-stop "$app"
    within 10 app_is_gone || die "$app is still running"
    if [[ "$step" == +* ]]; then
      if [[ -n "$broken" ]]; then
        echo "NOT RUN  $method (after $broken)" | tee -a "$logs-steps.txt"
        continue
      fi
    else
      broken=""
      device shell pm clear "$app" | grep Success > /dev/null || die "could not clear $app"
    fi
    count=$((count + 1))  # not inside $(…), whose changes are lost
    output="$logs-$(printf '%02d' "$count")-$method.txt"
    ended=0
    device shell am instrument -w -r -e class "$class#$method" \
      -e testnetControl "$control" -e testnetPkarrRelay "$pkarr_relay" -e testnetInbox "$inbox" \
      "$tests/$runner" > "$output" 2>&1 || ended=$?
    # Both: a run that was cut off or lost its device after a passing result did not end well.
    if (( ended == 0 )) && cmd_step_passed "$class" "$method" "$output"; then
      echo "PASS     $method" | tee -a "$logs-steps.txt"
    else
      echo "FAIL     $method (adb ended with $ended)" | tee -a "$logs-steps.txt"
      sed -n '/stack=/,/^INSTRUMENTATION_STATUS: /p' "$output" | head -15 || true  # head may close the pipe early
      grep -m1 "Process crashed" "$output" || true
      broken="$method"
      failed=1
    fi
  done
  (( failed == 0 )) || die "not every step passed (see $logs-*.txt)"
  log "every step passed"
}

# --- An update and a recovery build --------------------------------------------------------------------------------

# Versions A, B and C of the shrunk build, from the directory upgrade-build filled: B has a higher version number than A and other names
# from R8, C is A again with a number above B's. "new:" installs one on a device that has none, "over:" one over the version there,
# with its data, and "refused:" is one the system must not take, being older. The rest are test methods, as in TESTNET_STEPS.
# The first two chains update while the wallet has the sign-in, the last one with every store filled.
UPGRADE_STEPS=(
  new:a pendingBeforeKill over:b +approvedAfterKill
  pendingBeforeKill over:c +approvedAfterKill
  new:a signIn +fillsEveryStore
  over:b refused:a +findsWhatTheVersionBeforeLeft
  over:c +findsWhatTheVersionBeforeLeft
)

cmd_upgrade_build() {
  [[ $# -eq 1 ]] || die "upgrade-build needs a directory"
  [[ -n "$build_sdk" ]] || die "upgrade-build needs ANDROID_HOME, as any Gradle build does"
  local dir outputs
  mkdir -p "$1"
  dir="$(cd "$1" && pwd)"
  cd "$(dirname "${BASH_SOURCE[0]}")/../android"
  outputs=app/build/outputs
  build_version() {
    local name="$1"
    shift
    env -u ANDROID_SDK_ROOT ANDROID_HOME="$build_sdk" ./gradlew --stacktrace :app:assembleShrunk "$@"
    cp "$outputs/apk/shrunk/app-shrunk.apk" "$dir/$name.apk"
    cp "$outputs/mapping/shrunk/mapping.txt" "$dir/$name-mapping.txt"
  }
  build_version b -Ppubky.shrunkVersionCode=2 -Ppubky.shrunkNames=other
  build_version c -Ppubky.shrunkVersionCode=3
  build_version a  # last: the build's own output is then what it is without this
}

# What the device has installed of $app.
version_code() {
  device shell dumpsys package "$app" | tr -d '\r' | awk '
    match($0, /versionCode=[0-9]+/) && code == "" { code = substr($0, RSTART + 12, RLENGTH - 12) }
    END { print code }'
}

install_new() {
  device uninstall "$app" > /dev/null 2>&1 || true  # there may be none
  device install -t "$upgrade_dir/$1.apk" > /dev/null || die "version $1 was not installed"
  require_runners
  echo "NEW      $1, version $(version_code)" | tee -a "$logs-steps.txt"
}

install_over() {
  local before after
  before="$(version_code)"
  device install -r -t "$upgrade_dir/$1.apk" > /dev/null || die "version $1 was not installed over version $before"
  after="$(version_code)"
  [[ -n "$before" && -n "$after" ]] && (( after > before )) || die "$1 is version '$after', which is not above '$before'"
  echo "OVER     $1, version $after over version $before" | tee -a "$logs-steps.txt"
}

install_refused() {
  local before answer
  before="$(version_code)"
  if answer="$(device install -r -t "$upgrade_dir/$1.apk" 2>&1)"; then die "the system took the older $1 over version $before"; fi
  [[ "$answer" == *INSTALL_FAILED_VERSION_DOWNGRADE* ]] || die "$1 was refused, but not for its version: $answer"
  [[ "$(version_code)" == "$before" ]] || die "version $before is not there any more"
  echo "REFUSED  $1 over version $before, as an older one" | tee -a "$logs-steps.txt"
}

cmd_upgrade() {
  [[ $# -eq 1 ]] || die "upgrade needs the directory upgrade-build filled"
  python3 -I "$(dirname "${BASH_SOURCE[0]}")/android_rust.py" check-upgrade "$1" || die "the builds in $1 are not what the run needs"
  # Not local, as in cmd_testnet.
  upgrade_dir="$1" app="$SHRUNK_APP" tests="$SHRUNK_APP" logs="$out/upgrade"
  open_testnet
  run_steps "${UPGRADE_STEPS[@]}"
}

url_port() { sed -E 's|^http://127\.0\.0\.1:([0-9]+).*$|\1|' <<< "$1"; }

# --------------------------------------------------------------------------------------------------------------------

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

[[ $# -ge 1 ]] || { sed -n '2,38p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; exit 2; }
command="$1"
shift
case "$command" in
  install) cmd_install "$@" ;;
  start) cmd_start "$@" ;;
  instrument) cmd_instrument "$@" ;;
  instrument-self) cmd_instrument_self "$@" ;;
  features) cmd_features "$@" ;;
  journeys) cmd_journeys "$@" ;;
  launch) cmd_launch "$@" ;;
  stop) cmd_stop "$@" ;;
  shows) cmd_shows "$@" ;;
  crashed) cmd_crashed "$@" ;;
  testnet-build) cmd_testnet_build "$@" ;;
  testnet) cmd_testnet "$@" ;;
  upgrade-build) cmd_upgrade_build "$@" ;;
  upgrade) cmd_upgrade "$@" ;;
  step-passed) cmd_step_passed "$@" ;;
  -h|--help) sed -n '2,38p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//' ;;
  *) die "unknown command: $command (see --help)" ;;
esac
