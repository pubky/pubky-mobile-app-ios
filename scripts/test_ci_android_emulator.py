#!/usr/bin/env python3
"""Tests for the parts of scripts/ci-android-emulator.sh that need no emulator. Offline; needs bash."""

from __future__ import annotations

import io
import re
import subprocess
import tempfile
import unittest
import zipfile
from pathlib import Path

SCRIPT = Path(__file__).resolve().parent / "ci-android-emulator.sh"
PACKAGE = "app.pubky.mobile.minified"

JAVA_CRASH = """\
12-21 18:03:12.962  3415  3415 E AndroidRuntime: FATAL EXCEPTION: main
12-21 18:03:12.962  3415  3415 E AndroidRuntime: Process: {package}, PID: 3415
12-21 18:03:12.962  3415  3415 E AndroidRuntime: java.lang.IllegalStateException: boom
"""
NATIVE_CRASH = """\
12-21 18:03:12.900  3415  3415 F libc    : Fatal signal 6 (SIGABRT), code -1 (SI_QUEUE) in tid 3415 (main), pid 3415 (y.mobile.minified)
12-21 18:03:13.001  3500  3500 F DEBUG   : pid: 3415, tid: 3415, name: main  >>> {package} <<<
"""
QUIET = "12-21 18:03:12.000   622   622 I ActivityManager: Start proc 3415:app.pubky.mobile.minified/u0a190\n"


class CrashedTests(unittest.TestCase):
    def crashed(self, logcat: str) -> subprocess.CompletedProcess[str]:
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "logcat.txt"
            path.write_text(logcat)
            return subprocess.run(["bash", str(SCRIPT), "crashed", PACKAGE, str(path)], capture_output=True, text=True)

    def test_a_crash_of_the_package_counts(self) -> None:
        for logcat in (JAVA_CRASH.format(package=PACKAGE), NATIVE_CRASH.format(package=PACKAGE)):
            with self.subTest(logcat=logcat):
                result = self.crashed(QUIET + logcat)
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertIn(PACKAGE, result.stdout)

    def test_another_process_crashing_does_not_count(self) -> None:
        # The system, another app, and the package's own instrumentation process (a longer name).
        for other in ("com.google.android.gms", "system_server", f"{PACKAGE}.test"):
            for crash in (JAVA_CRASH, NATIVE_CRASH):
                with self.subTest(other=other, crash=crash[:40]):
                    result = self.crashed(QUIET + crash.format(package=other))
                    self.assertEqual(result.returncode, 1, result.stdout)
                    self.assertEqual(result.stdout, "")

    def test_a_quiet_log_does_not_count(self) -> None:
        self.assertEqual(self.crashed(QUIET).returncode, 1)

    def test_a_missing_log_is_an_error(self) -> None:
        result = subprocess.run(
            ["bash", str(SCRIPT), "crashed", PACKAGE, "/nonexistent/logcat.txt"], capture_output=True, text=True
        )
        self.assertEqual(result.returncode, 2)


# Stands in for adb: logs each call, lists $FAKE_INSTRUMENTATION for `pm list instrumentation` and prints
# $FAKE_RESULT for `am instrument`.
FAKE_ADB = """#!/usr/bin/env bash
echo "$*" >> "$FAKE_LOG"
case "$*" in
  "shell pm list instrumentation") printf '%s\\r\\n' "$FAKE_INSTRUMENTATION" ;;
  "shell am instrument"*) printf '%s\\r\\n' "$FAKE_RESULT" ;;
esac
"""
RUNNER = "androidx.test.runner.AndroidJUnitRunner"
SHRUNK_APP = "app.pubky.mobile.shrunk"
ADAPTER_TESTS = "app.pubky.rustadapter.test"


class InstrumentTests(unittest.TestCase):
    def run_script(
        self, args: list[str], instrumentation: str, result: str, has_out: bool = True
    ) -> tuple[subprocess.CompletedProcess[str], list[str]]:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            adb = root / "sdk" / "platform-tools" / "adb"
            adb.parent.mkdir(parents=True)
            adb.write_text(FAKE_ADB)
            adb.chmod(0o755)
            log = root / "adb.log"
            env = {
                "PATH": "/usr/bin:/bin",
                "PUBKY_EMULATOR_SDK": str(root / "sdk"),
                "PUBKY_EMULATOR_OUT": str(root / "out"),
                "FAKE_LOG": str(log),
                "FAKE_INSTRUMENTATION": instrumentation,
                "FAKE_RESULT": result,
            }
            if has_out:
                (root / "out").mkdir()
            completed = subprocess.run(["bash", str(SCRIPT), *args], capture_output=True, text=True, env=env)
            return completed, log.read_text().splitlines() if log.exists() else []

    def test_a_library_test_apk_instruments_itself(self) -> None:
        completed, calls = self.run_script(
            ["instrument-self", "adapter-test.apk", ADAPTER_TESTS],
            f"instrumentation:{ADAPTER_TESTS}/{RUNNER} (target={ADAPTER_TESTS})",
            "OK (5 tests)",
        )
        self.assertEqual(completed.returncode, 0, completed.stderr)
        self.assertEqual(
            calls,
            [
                "install -r -t adapter-test.apk",
                "shell pm list instrumentation",
                f"shell am instrument -w {ADAPTER_TESTS}/{RUNNER}",
            ],
        )

    def test_instrument_self_refuses_an_apk_that_instruments_another_package(self) -> None:
        completed, _ = self.run_script(
            ["instrument-self", "app-test.apk", f"{PACKAGE}.test"],
            f"instrumentation:{PACKAGE}.test/{RUNNER} (target={PACKAGE})",
            "OK (5 tests)",
        )
        self.assertEqual(completed.returncode, 1)
        self.assertIn("no instrumentation", completed.stderr)

    def test_instrument_self_fails_unless_the_runner_reports_a_pass(self) -> None:
        for result in ("FAILURES!!!\nTests run: 5,  Failures: 1", "INSTRUMENTATION_FAILED: crashed", "OK (0 tests)"):
            with self.subTest(result=result):
                completed, _ = self.run_script(
                    ["instrument-self", "adapter-test.apk", ADAPTER_TESTS],
                    f"instrumentation:{ADAPTER_TESTS}/{RUNNER} (target={ADAPTER_TESTS})",
                    result,
                )
                self.assertEqual(completed.returncode, 1)

    def test_an_app_and_its_test_apk_still_pair_by_the_test_suffix(self) -> None:
        completed, calls = self.run_script(
            ["instrument", "app.apk", "app-test.apk", PACKAGE, "app.pubky.RustCrateSmokeTest"],
            f"instrumentation:{PACKAGE}.test/{RUNNER} (target={PACKAGE})",
            "OK (3 tests)",
        )
        self.assertEqual(completed.returncode, 0, completed.stderr)
        self.assertEqual(
            calls[-1], f"shell am instrument -w -e class app.pubky.RustCrateSmokeTest {PACKAGE}.test/{RUNNER}"
        )


APP_SOURCES = SCRIPT.parent.parent / "android/app/src"
TEST_TAGS = SCRIPT.parent.parent / "android/app/src/main/kotlin/app/pubky/ui/TestTags.kt"
FEATURES_RUN = "shell am instrument -w -r -e class "


def feature_tests() -> list[tuple[str, str]]:
    """The class and method of every test the script's FEATURE_TESTS selects, by the test sources."""
    names = re.search(r"^FEATURE_TESTS=\((.*?)^\)", SCRIPT.read_text(), re.S | re.M).group(1)
    tests = []
    for name in re.findall(r"^  (\w\S*)$", names, re.M):
        test_class, _, method = f"app.pubky.{name}".partition("#")
        (source,) = APP_SOURCES.glob(f"androidTest*/kotlin/{test_class.replace('.', '/')}.kt")
        methods = re.findall(r"^    @Test\n    fun (\w+)\(", source.read_text(), re.M)
        assert len(methods) == source.read_text().count("@Test\n"), f"a test of {test_class} is not read"
        assert not method or method in methods, f"no test {name}"
        tests += [(test_class, method)] if method else [(test_class, each) for each in methods]
    return tests


def raw_run(tests: list[tuple[str, str]], codes: dict[int, int] = {}, end: str = "INSTRUMENTATION_CODE: -1") -> str:
    """What `am instrument -r` prints for `tests`, each ending with 0 or the code `codes` has at its place."""
    printed = ""
    for place, (test_class, method) in enumerate(tests):
        status = f"INSTRUMENTATION_STATUS: class={test_class}\nINSTRUMENTATION_STATUS: test={method}\n"
        printed += f"{status}INSTRUMENTATION_STATUS_CODE: 1\n"
        # As some tests do, which is no result: a measurement, with a code that would be a pass.
        printed += "INSTRUMENTATION_STATUS: measured=1\nINSTRUMENTATION_STATUS_CODE: 0\n"
        printed += f"{status}INSTRUMENTATION_STATUS_CODE: {codes.get(place, 0)}\n"
    return f"{printed}INSTRUMENTATION_RESULT: stream=\n\nOK ({len(tests)} tests)\n\n\n{end}"


class JourneysTests(unittest.TestCase):
    def journeys(self, result: str, has_out: bool = True) -> tuple[subprocess.CompletedProcess[str], list[str]]:
        return InstrumentTests().run_script(["journeys", "app-shrunk.apk"], "", result, has_out)

    def test_the_selected_tests_run_in_the_shrunk_build(self) -> None:
        tests = feature_tests()
        self.assertEqual(len(tests), len(set(tests)))
        completed, calls = self.journeys(raw_run(tests))
        self.assertEqual(completed.returncode, 0, completed.stderr)
        self.assertEqual(calls[0], "install -r -t app-shrunk.apk")
        self.assertTrue(calls[1].startswith(FEATURES_RUN) and calls[1].endswith(f" {SHRUNK_APP}/{RUNNER}"), calls[1])

    def test_by_hand_it_makes_its_own_directory(self) -> None:
        completed, _ = self.journeys(raw_run(feature_tests()), has_out=False)
        self.assertEqual(completed.returncode, 0, completed.stderr)

    def test_only_exactly_the_selected_tests_passing_is_a_pass(self) -> None:
        tests = feature_tests()
        for what, result in {
            "one test alone, and OK": raw_run(tests[:1]),
            "one test missing, and OK": raw_run(tests[:-1]),
            "one test twice in place of another": raw_run([*tests[:-1], tests[0]]),
            "a test nobody selected": raw_run([*tests, ("app.pubky.Other", "test")]),
            "failed": raw_run(tests, {0: -2}),
            "ignored": raw_run(tests, {0: -3}),
            "gave up on an assumption": raw_run(tests, {len(tests) - 1: -4}),
            "crashed after them": raw_run(tests, end="INSTRUMENTATION_RESULT: shortMsg=Process crashed.\nINSTRUMENTATION_CODE: 0"),
            "never ended": raw_run(tests, end=""),
            "a failure that is no test's": raw_run(tests).replace(
                f"OK ({len(tests)} tests)", f"FAILURES!!!\nTests run: {len(tests)},  Failures: 1"
            ),
            "nothing ran": raw_run([]),
            "no output": "",
        }.items():
            with self.subTest(what):
                completed, _ = self.journeys(result)
                self.assertEqual(completed.returncode, 1)
                self.assertRegex(completed.stderr, "not exactly the selected tests ran and passed|the run did not end well")


# Stands in for adb at a launch: the app runs, and $FAKE_WINDOW is on the screen.
FAKE_LAUNCH_ADB = """#!/usr/bin/env bash
case "$*" in
  "shell pidof"*) echo "$FAKE_PID" ;;
  *"uiautomator dump"*) printf '%s' "$FAKE_WINDOW" ;;
esac
"""


class LaunchTests(unittest.TestCase):
    def launch(self, window: str, pid: str = "3415") -> subprocess.CompletedProcess[str]:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            adb = root / "sdk" / "platform-tools" / "adb"
            adb.parent.mkdir(parents=True)
            adb.write_text(FAKE_LAUNCH_ADB)
            adb.chmod(0o755)
            (root / "out").mkdir()
            # The same script with less patience.
            script = root / "script.sh"
            text = SCRIPT.read_text().replace("LAUNCH_TIMEOUT_SECONDS=60", "LAUNCH_TIMEOUT_SECONDS=1")
            script.write_text(text.replace("  sleep 5\n", ""))
            env = {
                "PATH": "/usr/bin:/bin",
                "PUBKY_EMULATOR_SDK": str(root / "sdk"),
                "PUBKY_EMULATOR_OUT": str(root / "out"),
                "FAKE_WINDOW": window,
                "FAKE_PID": pid,
            }
            return subprocess.run(["bash", str(script), "launch", "app.apk", PACKAGE], capture_output=True, text=True, env=env)

    def test_only_the_signed_out_screen_of_a_running_app_is_a_pass(self) -> None:
        tag = re.search(r'const val SCREEN_SIGN_IN = "(.+)"', TEST_TAGS.read_text())[1]
        signed_out = f'<hierarchy><node index="0" resource-id="{tag}" class="android.view.View" /></hierarchy>'
        completed = self.launch(signed_out)
        self.assertEqual(completed.returncode, 0, completed.stderr)
        for what, window, pid in (
            ("another screen", signed_out.replace(tag, "screen.home"), "3415"),
            ("a longer tag", signed_out.replace(tag, f"{tag}.other"), "3415"),
            ("no dump", "", "3415"),
            ("no process", signed_out, ""),
        ):
            with self.subTest(what):
                self.assertEqual(self.launch(window, pid).returncode, 1)


TESTNET_CLASS = "app.pubky.testnet.TestnetAccountTest"
TESTNET_RUNNER = "app.pubky.testnet.TestnetRunner"
APPLICATION_CLASS = "app.pubky.testnet.PubkyApplicationTest"
APPLICATION_RUNNER = "app.pubky.testnet.ReleaseApplicationRunner"
DEBUG_APP = "app.pubky.mobile.debug"


def raw_output(method: str, code: int, tail: str = "INSTRUMENTATION_CODE: -1\n", test_class: str = TESTNET_CLASS) -> str:
    """What `am instrument -r` prints for one test that ended with `code`."""
    status = f"INSTRUMENTATION_STATUS: class={test_class}\nINSTRUMENTATION_STATUS: test={method}\n"
    return f"{status}INSTRUMENTATION_STATUS_CODE: 1\n{status}INSTRUMENTATION_STATUS_CODE: {code}\n{tail}"


class StepPassedTests(unittest.TestCase):
    def passed(self, output: str) -> bool:
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "output.txt"
            path.write_text(output.replace("\n", "\r\n"))
            result = subprocess.run(["bash", str(SCRIPT), "step-passed", TESTNET_CLASS, "signIn", str(path)])
            return result.returncode == 0

    def test_only_the_asked_method_ending_well_is_a_pass(self) -> None:
        self.assertTrue(self.passed(raw_output("signIn", 0)))
        for what, output in {
            "failed": raw_output("signIn", -2),
            "ignored": raw_output("signIn", -3),
            "gave up on an assumption": raw_output("signIn", -4),
            "another method": raw_output("signOut", 0),
            "another class": raw_output("signIn", 0, test_class="app.pubky.Other"),
            "a second test": raw_output("signIn", 0, tail="") + raw_output("signOut", 0),
            "nothing ran": "INSTRUMENTATION_RESULT: stream=\n\nOK (0 tests)\n\n\nINSTRUMENTATION_CODE: -1\n",
            "never ended": raw_output("signIn", 0).split("INSTRUMENTATION_STATUS_CODE: 0")[0],
            "crashed after it": raw_output("signIn", 0, "INSTRUMENTATION_RESULT: shortMsg=Process crashed.\nINSTRUMENTATION_CODE: 0\n"),
            "no output": "",
        }.items():
            with self.subTest(what):
                self.assertFalse(self.passed(output))


# Stands in for adb in a testnet run: logs each call, and answers the method named in $FAKE_FAILS with a failure.
FAKE_TESTNET_ADB = f"""#!/usr/bin/env bash
echo "$*" >> "$FAKE_LOG"
case "$*" in
  devices) printf 'List of devices attached\\n%b' "$FAKE_DEVICES" ;;
  *"emu avd name") printf '%s\\r\\nOK\\r\\n' "$FAKE_AVD" ;;
  *"pm list instrumentation")
    for runner in {RUNNER} {TESTNET_RUNNER} {APPLICATION_RUNNER}; do
      printf "instrumentation:%s/$runner (target=%s)\\r\\n" {DEBUG_APP}.test {DEBUG_APP} {SHRUNK_APP} {SHRUNK_APP}
    done ;;
  *"dumpsys connectivity") printf 'Active default network: %s\\r\\n' "$FAKE_NETWORK" ;;
  *" install "*)
    name="$(basename "${{*: -1}}" .apk)"
    version="$(unzip -p "${{*: -1}}" version 2> /dev/null)"  # in the APKs of UpgradeTests
    [[ "$name" != "$FAKE_NOT_INSTALLED" ]] || {{ echo "Failure [INSTALL_FAILED_INSUFFICIENT_STORAGE]" >&2; exit 1; }}
    if [[ -n "$version" ]]; then
      if (( version < $(cat "$FAKE_LOG.version" 2> /dev/null || echo 0) )) && [[ -z "$FAKE_DOWNGRADES" ]]; then
        echo "adb: failed to install $name.apk: Failure [INSTALL_FAILED_VERSION_DOWNGRADE: Downgrade detected]" >&2; exit 1
      fi
      echo "$version" > "$FAKE_LOG.version"
    fi ;;
  *" uninstall "*) rm -f "$FAKE_LOG.version" ;;
  *"dumpsys package"*) printf '    versionCode=%s minSdk=28 targetSdk=37\\r\\n    versionName=0.1.0\\r\\n' "$(cat "$FAKE_LOG.version")" ;;
  *"pm clear"*) echo Success ;;
  *"pidof"*) echo gone ;;
  *"reverse --remove-all") [[ -z "$FAKE_HANGS" ]] || exec sleep 300 ;;
  "shell am instrument"*) printf '%s\\r\\n' "$FAKE_RESULT" ;;
  *"am instrument"*)
    call="$*"; name="${{call#* class }}"; name="${{name%% *}}"; class="${{name%#*}}"; method="${{name#*#}}"
    code=0; [[ "$method" == "$FAKE_FAILS" ]] && code=-2
    status="INSTRUMENTATION_STATUS: class=$class\\nINSTRUMENTATION_STATUS: test=$method\\n"
    printf "${{status}}INSTRUMENTATION_STATUS_CODE: 1\\n${{status}}INSTRUMENTATION_STATUS_CODE: $code\\nINSTRUMENTATION_CODE: -1\\n"
    [[ "$method" != "$FAKE_EXITS" ]] || exit 42 ;;
esac
"""
# The testnet's service: says where it is, and ends with its stdin.
FAKE_SERVICE = """#!/usr/bin/env bash
printf 'control=1001\\ngate=1002\\npkarr_relay=http://127.0.0.1:1003\\ninbox=http://127.0.0.1:1004/inbox\\n' > "$PUBKY_DEVICE_TESTNET_OUT"
cat > /dev/null
echo ended >> "$FAKE_LOG"
"""


class TestnetTests(unittest.TestCase):
    def run_testnet(
        self,
        devices: str = "emulator-5554\\tdevice\\n",
        avd: str = "pubky-ci",
        fails: str = "",
        network: str = "none",
        exits: str = "",
        hangs: str = "",
        args: tuple[str, ...] = ("testnet", "app.apk", "test.apk"),
        result: str = "OK (100 tests)",
        files: dict[str, bytes] = {},
        not_installed: str = "",
        downgrades: str = "",
    ) -> tuple[subprocess.CompletedProcess[str], list[str]]:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            programs = {"sdk/platform-tools/adb": FAKE_TESTNET_ADB, "service": FAKE_SERVICE}
            programs |= {f"postgres/{name}": "#!/bin/sh\n" for name in ("initdb", "pg_ctl", "createuser")}
            for name, text in programs.items():
                path = root / name
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text(text)
                path.chmod(0o755)
            (root / "out").mkdir()
            (root / "out" / "testnet-binary.txt").write_text(f"{root}/service\n")
            for name, content in files.items():
                (root / name).write_bytes(content)
            log = root / "calls.log"
            env = {
                "PATH": "/usr/bin:/bin",
                "TMPDIR": directory,
                "PUBKY_EMULATOR_SDK": str(root / "sdk"),
                "PUBKY_EMULATOR_OUT": str(root / "out"),
                "PUBKY_POSTGRES_BIN": str(root / "postgres"),
                "FAKE_LOG": str(log),
                "FAKE_DEVICES": devices,
                "FAKE_AVD": avd,
                "FAKE_FAILS": fails,
                "FAKE_NETWORK": network,
                "FAKE_EXITS": exits,
                "FAKE_HANGS": hangs,
                "FAKE_RESULT": result,
                "FAKE_NOT_INSTALLED": not_installed,
                "FAKE_DOWNGRADES": downgrades,
            }
            completed = subprocess.run(
                ["bash", str(SCRIPT), *args], capture_output=True, text=True, env=env, timeout=60, cwd=root
            )
            self.outputs = sorted(path.name for path in (root / "out").glob("*testnet-[0-9]*"))
            return completed, log.read_text().splitlines() if log.exists() else []

    @staticmethod
    def steps(completed: subprocess.CompletedProcess[str]) -> list[str]:
        return [" ".join(line.split()[:3 if line.startswith("NOT") else 2]) for line in completed.stdout.splitlines()
                if line.startswith(("PASS", "FAIL", "NOT RUN"))]

    def test_any_device_but_the_scripts_own_emulator_is_left_alone(self) -> None:
        for what, devices, avd in (
            ("a phone", "R5CT1234\\tdevice\\n", ""),
            ("another emulator", "emulator-5554\\tdevice\\n", "Pixel_9"),
            ("a phone beside it", "emulator-5554\\tdevice\\nR5CT1234\\tdevice\\n", "pubky-ci"),
            ("no device", "", ""),
        ):
            with self.subTest(what):
                completed, calls = self.run_testnet(devices=devices, avd=avd)
                self.assertEqual(completed.returncode, 1)
                self.assertEqual([call for call in calls if call != "devices" and not call.endswith("emu avd name")], [])

    def test_each_chain_starts_on_a_cleared_app_and_every_call_names_the_emulator(self) -> None:
        completed, calls = self.run_testnet()
        self.assertEqual(completed.returncode, 0, completed.stderr)
        steps = self.steps(completed)
        self.assertEqual(len(steps), 38)
        self.assertTrue(all(step.startswith("PASS ") for step in steps), steps)
        self.assertEqual([call for call in calls if not call.startswith("-s emulator-5554 ")], ["devices", "ended"])
        order = ["clear" if "pm clear" in call else call.split("Test#")[1].split()[0]
                 for call in calls if "pm clear" in call or "am instrument" in call]
        self.assertEqual(order, [
            "clear", "signIn", "restoreAfterKill", "offlineThenRetry", "concurrentRefresh", "revokedWhileSignedIn",
            "clear", "signIn", "revokedWhileDead",
            "clear", "pendingBeforeKill", "approvedAfterKill",
            "clear", "signerRefuses",
            "clear", "signIn", "publishAndReply", "lostAnswerThenRetry", "editKeepsTheRest", "deleteLeavesNothing",
            "shownBeforeNexusHasIt", "shownOnceAfterAKill", "composerRetriesALostAnswer", "offlineIsTakenBack",
            "deletedPostsLeaveTheCounts", "deletedPostsLeaveTombstones", "signOutWhileWriting", "revokedWhileWriting",
            "clear", "signIn", "followAndUnfollow", "tagAndUntag", "postWithFiles", "lostAnswersWithFiles",
            "refusedPostTakesItsFilesBack", "oldFilesOfADeletedPost",
            "clear", "onboardingTakesTheProfileThatIsThere", "onboardingEndsInHome", "homeAfterTheOnboarding",
            "clear", "signIn", "signOut",
            "clear", "deleteAccount",
            "clear", "migratesOldData",
            "clear", "theAccountOutlivesItsActivity",
        ])
        runs = {(call.split(" class ")[1].split("#")[0], call.split()[-1]) for call in calls if "am instrument" in call}
        self.assertEqual(runs, {(TESTNET_CLASS, f"{DEBUG_APP}.test/{TESTNET_RUNNER}"),
                                (APPLICATION_CLASS, f"{DEBUG_APP}.test/{APPLICATION_RUNNER}")})
        ran = [step for step in order if step != "clear"]
        self.assertEqual(self.outputs, [f"testnet-{n:02d}-{step}.txt" for n, step in enumerate(ran, start=1)])
        for port in (1001, 1002, 1003, 1004):
            self.assertIn(f"-s emulator-5554 reverse tcp:{port} tcp:{port}", calls)

    def test_a_failed_step_stops_its_own_chain_only(self) -> None:
        completed, _ = self.run_testnet(fails="offlineThenRetry")
        self.assertEqual(completed.returncode, 1)
        self.assertEqual(self.steps(completed), [
            "PASS signIn", "PASS restoreAfterKill", "FAIL offlineThenRetry",
            "NOT RUN concurrentRefresh", "NOT RUN revokedWhileSignedIn",
            "PASS signIn", "PASS revokedWhileDead", "PASS pendingBeforeKill", "PASS approvedAfterKill",
            "PASS signerRefuses", "PASS signIn", "PASS publishAndReply", "PASS lostAnswerThenRetry",
            "PASS editKeepsTheRest", "PASS deleteLeavesNothing", "PASS shownBeforeNexusHasIt",
            "PASS shownOnceAfterAKill", "PASS composerRetriesALostAnswer", "PASS offlineIsTakenBack",
            "PASS deletedPostsLeaveTheCounts", "PASS deletedPostsLeaveTombstones", "PASS signOutWhileWriting",
            "PASS revokedWhileWriting", "PASS signIn", "PASS followAndUnfollow", "PASS tagAndUntag",
            "PASS postWithFiles", "PASS lostAnswersWithFiles", "PASS refusedPostTakesItsFilesBack",
            "PASS oldFilesOfADeletedPost", "PASS onboardingTakesTheProfileThatIsThere", "PASS onboardingEndsInHome",
            "PASS homeAfterTheOnboarding",
            "PASS signIn", "PASS signOut", "PASS deleteAccount", "PASS migratesOldData", "PASS theAccountOutlivesItsActivity",
        ])

    def test_a_passing_result_from_an_adb_that_failed_is_no_pass(self) -> None:
        completed, _ = self.run_testnet(exits="signOut")
        self.assertEqual(completed.returncode, 1)
        self.assertEqual(self.steps(completed)[-5:-2], ["PASS signIn", "FAIL signOut", "PASS deleteAccount"])

    def test_a_device_that_hangs_does_not_keep_the_host_side_running(self) -> None:
        completed, calls = self.run_testnet(hangs="yes")
        self.assertEqual(completed.returncode, 0, completed.stderr)
        self.assertLess(calls.index("ended"), calls.index("-s emulator-5554 reverse --remove-all"))
        # What comes after the call that hung.
        self.assertIn("-s emulator-5554 shell cmd connectivity airplane-mode disable", calls)

    def test_the_features_are_the_journeys_and_the_testnet_run_of_the_shrunk_build(self) -> None:
        completed, calls = self.run_testnet(args=("features", "app-shrunk.apk"), result=raw_run(feature_tests()))
        self.assertEqual(completed.returncode, 0, completed.stderr)
        self.assertEqual(len([call for call in calls if call.startswith(FEATURES_RUN)]), 1)
        self.assertEqual(len(self.steps(completed)), 38)
        self.assertTrue(all(name.startswith("shrunk-testnet-") for name in self.outputs), self.outputs)
        self.assertFalse([call for call in calls if DEBUG_APP in call])

    def test_a_failed_half_of_the_features_fails_them_and_the_account_is_tried_all_the_same(self) -> None:
        # The first: a run that lost all its tests but one, and says OK.
        for result, fails in ((raw_run(feature_tests()[:1]), ""), (raw_run(feature_tests()), "migratesOldData")):
            with self.subTest(fails=fails):
                completed, _ = self.run_testnet(args=("features", "app-shrunk.apk"), result=result, fails=fails)
                self.assertEqual(completed.returncode, 1)
                self.assertEqual(len(self.steps(completed)), 38)


# What an upgrade run does, written out: read from the script, a check missing there would be missing here too.
SIGNED_IN_CHECK = "findsWhatTheVersionBeforeLeft"
UPGRADE_CALLS = [
    # While the wallet has the sign-in.
    *("uninstall", "install -t ./a.apk", "clear", "pendingBeforeKill", "install -r -t ./b.apk", "approvedAfterKill"),
    *("clear", "pendingBeforeKill", "install -r -t ./c.apk", "approvedAfterKill"),
    # With every store filled.
    *("uninstall", "install -t ./a.apk", "clear", "signIn", "fillsEveryStore"),
    *("install -r -t ./b.apk", "install -r -t ./a.apk", SIGNED_IN_CHECK),
    *("install -r -t ./c.apk", SIGNED_IN_CHECK),
]


def upgrade_builds(versions: str = "123", names: str = "xyx") -> dict[str, bytes]:
    """Versions a, b and c as `upgrade-build` leaves them: their numbers, and what R8 called the one class of the app in each."""
    files = {}
    for apk, version, name in zip("abc", versions, names):
        content = io.BytesIO()
        with zipfile.ZipFile(content, "w") as archive:
            archive.writestr("classes.dex", f'~~R8{{"pg-map-id":"id-{apk}"}}')
            archive.writestr("version", version)
        files[f"{apk}.apk"] = content.getvalue()
        files[f"{apk}-mapping.txt"] = f"# pg_map_id: id-{apk}\napp.pubky.Draft -> {name}:\n".encode()
    return files


class UpgradeTests(unittest.TestCase):
    def upgrade(self, **settings: object) -> tuple[subprocess.CompletedProcess[str], list[str]]:
        settings.setdefault("files", upgrade_builds())
        return TestnetTests().run_testnet(args=("upgrade", "."), **settings)

    @staticmethod
    def installed(calls: list[str]) -> list[str]:
        return [call.rsplit("/", 1)[1] for call in calls if " install " in call]

    def test_each_version_is_installed_over_the_one_before_whose_data_it_keeps(self) -> None:
        completed, calls = self.upgrade()
        self.assertEqual(completed.returncode, 0, completed.stderr)
        found = []
        for call in calls:
            if match := re.search(r" (install .*)", call):
                found.append(match[1])
            elif " uninstall " in call:
                found.append("uninstall")
            elif "pm clear" in call:
                found.append("clear")
            elif "am instrument" in call:
                found.append(call.split("Test#")[1].split()[0])
        self.assertEqual(found, UPGRADE_CALLS)
        self.assertEqual({call.split()[-1] for call in calls if "am instrument" in call}, {f"{SHRUNK_APP}/{TESTNET_RUNNER}"})
        self.assertIn("REFUSED  a over version 2, as an older one", completed.stdout)
        self.assertIn("OVER     c, version 3 over version 2", completed.stdout)

    def test_a_version_that_does_not_find_what_was_left_fails_it(self) -> None:
        for check in ("approvedAfterKill", SIGNED_IN_CHECK):
            with self.subTest(check):
                completed, _ = self.upgrade(fails=check)
                self.assertEqual(completed.returncode, 1)
                self.assertIn(f"FAIL     {check}", completed.stdout)

    def test_a_version_that_is_not_installed_or_should_not_have_been_ends_it(self) -> None:
        for what, settings, error in (
            ("the first", {"not_installed": "a"}, "version a was not installed"),
            ("the update", {"not_installed": "b"}, "version b was not installed over version 1"),
            ("the recovery build", {"not_installed": "c"}, "version c was not installed over version 2"),
            ("a downgrade", {"downgrades": "yes"}, "the system took the older a over version 2"),
            ("an update of the same number", {"files": upgrade_builds(versions="113")}, "b is version '1', which is not above '1'"),
        ):
            with self.subTest(what):
                completed, calls = self.upgrade(**settings)
                self.assertEqual(completed.returncode, 1)
                self.assertIn(error, completed.stderr)
                self.assertIn("ended", calls)

    def test_builds_that_could_not_show_a_name_that_changed_are_not_even_installed(self) -> None:
        for what, files in {
            "b has a's names": upgrade_builds(names="xxx"),
            "c is not a": upgrade_builds(names="xyz"),
            "one is missing": {name: content for name, content in upgrade_builds().items() if name != "c.apk"},
        }.items():
            with self.subTest(what):
                completed, calls = self.upgrade(files=files)
                self.assertEqual((completed.returncode, calls), (1, []))
                self.assertIn("are not what the run needs", completed.stderr)


if __name__ == "__main__":
    unittest.main()
