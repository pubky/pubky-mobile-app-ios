#!/usr/bin/env python3
"""Tests for the parts of scripts/ci-android-emulator.sh that need no emulator. Offline; needs bash."""

from __future__ import annotations

import subprocess
import tempfile
import unittest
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
ADAPTER_TESTS = "app.pubky.rustadapter.test"


class InstrumentTests(unittest.TestCase):
    def run_script(
        self, args: list[str], instrumentation: str, result: str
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


if __name__ == "__main__":
    unittest.main()
