#!/usr/bin/env python3
"""Tests for scripts/workspace.py. Offline: every repository here is a local one made in a temporary directory."""

from __future__ import annotations

import contextlib
import io
import re
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import workspace  # noqa: E402

REPO_ROOT = Path(__file__).resolve().parent.parent
WEB_URL = "https://github.com/example/web-app.git"


def run_git(directory: Path, *arguments: str) -> str:
    result = subprocess.run(
        ["git", "-C", str(directory), "-c", "user.name=Test", "-c", "user.email=test@example.invalid", *arguments],
        capture_output=True,
        text=True,
        check=True,
    )
    return result.stdout.strip()


class WorkspaceTestCase(unittest.TestCase):
    def setUp(self) -> None:
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.base = Path(temporary.name).resolve()
        # A stand-in for the web repository with two commits; the first is the parity baseline.
        self.web = self.base / "elsewhere" / "web-checkout"
        self.web.mkdir(parents=True)
        run_git(self.web, "init", "--quiet", "--initial-branch=dev")
        run_git(self.web, "remote", "add", "origin", WEB_URL)
        (self.web / "rule.ts").write_text("export const limit = 2000\n", encoding="utf-8")
        run_git(self.web, "add", "rule.ts")
        run_git(self.web, "commit", "--quiet", "-m", "baseline")
        self.baseline = run_git(self.web, "rev-parse", "HEAD")
        (self.web / "rule.ts").write_text("export const limit = 3000\n", encoding="utf-8")
        run_git(self.web, "commit", "--quiet", "-am", "later")
        # A stand-in for this repository.
        self.root = self.base / "native"
        (self.root / "docs").mkdir(parents=True)
        run_git(self.root, "init", "--quiet", "--initial-branch=main")
        self.write_manifest(self.baseline)
        (self.root / "docs" / "feature-parity.md").write_text(f"Baseline: web at {self.baseline}\n", encoding="utf-8")
        run_git(self.root, "add", ".")
        run_git(self.root, "commit", "--quiet", "-m", "start")

    def write_manifest(self, baseline: str) -> None:
        (self.root / "workspace.toml").write_text(
            "# comment\n"
            "[repositories.web]\n"
            f'url = "{WEB_URL}"\n'
            'default_branch = "dev"\n'
            'role = "The web app."\n'
            f'parity_baseline = "{baseline}"\n',
            encoding="utf-8",
        )

    def run_command(self, *arguments: str) -> tuple[int, str, str]:
        out, err = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
            status = workspace.main(["--root", str(self.root), *arguments])
        return status, out.getvalue(), err.getvalue()

    def web_repository(self) -> workspace.Repository:
        return workspace.load_manifest(self.root)["web"]


class ManifestTests(WorkspaceTestCase):
    def test_this_repositorys_manifest_names_web_and_matches_the_parity_document(self) -> None:
        web = workspace.load_manifest(REPO_ROOT)["web"]
        self.assertRegex(web.parity_baseline or "", r"^[0-9a-f]{40}$")
        self.assertTrue(
            workspace.baseline_in_parity_doc(REPO_ROOT, web),
            "workspace.toml and docs/feature-parity.md name different web baselines; change them together",
        )

    def test_a_line_that_is_not_a_table_or_a_quoted_string_is_rejected_with_its_line_number(self) -> None:
        with self.assertRaisesRegex(workspace.WorkspaceError, r"workspace\.toml:2"):
            workspace.parse_tables("[repositories.web]\ndepth = 1\n", "workspace.toml")

    def test_a_repository_without_a_url_is_rejected(self) -> None:
        (self.root / "workspace.toml").write_text('[repositories.web]\ndefault_branch = "dev"\nrole = "x"\n', encoding="utf-8")
        status, _, err = self.run_command("doctor")
        self.assertEqual(status, 2)
        self.assertIn("missing url", err)

    def test_the_clone_directory_name_comes_from_the_url(self) -> None:
        self.assertEqual(self.web_repository().directory_name, "web-app")

    def test_https_and_ssh_forms_of_one_remote_are_the_same_remote(self) -> None:
        self.assertTrue(workspace.same_remote("git@github.com:example/web-app.git", WEB_URL))
        self.assertFalse(workspace.same_remote("https://github.com/example/other.git", WEB_URL))


class LocateTests(WorkspaceTestCase):
    def test_without_a_local_file_the_sibling_directory_is_expected(self) -> None:
        path, how = workspace.locate(self.root, self.web_repository())
        self.assertEqual((path, how), (self.base / "web-app", "sibling directory"))

    def test_link_records_the_checkout_and_locate_then_finds_it(self) -> None:
        status, _, _ = self.run_command("link", "web", str(self.web))
        self.assertEqual(status, 0)
        path, how = workspace.locate(self.root, self.web_repository())
        self.assertEqual((path, how), (self.web, "local file"))

    def test_link_refuses_a_directory_that_is_not_that_repository(self) -> None:
        status, _, err = self.run_command("link", "web", str(self.root))
        self.assertEqual(status, 2)
        self.assertIn("is not a checkout of", err)

    def test_a_linked_worktree_uses_the_main_checkouts_local_file(self) -> None:
        self.run_command("link", "web", str(self.web))
        linked = self.base / "native-worktree"
        run_git(self.root, "worktree", "add", "--quiet", "--detach", str(linked))
        path, how = workspace.locate(linked, workspace.load_manifest(linked)["web"])
        self.assertEqual((path, how), (self.web, "local file"))

    def test_remembering_a_second_repository_keeps_the_first(self) -> None:
        workspace.remember(self.root, "web", self.web)
        workspace.remember(self.root, "other", self.base)
        self.assertEqual(workspace.local_paths(self.root), {"web": self.web, "other": self.base})


class CommandTests(WorkspaceTestCase):
    def test_show_prints_the_file_at_the_baseline_not_at_the_checkouts_head(self) -> None:
        self.run_command("link", "web", str(self.web))
        status, out, _ = self.run_command("show", "web", "rule.ts")
        self.assertEqual((status, out), (0, "export const limit = 2000\n"))
        self.assertEqual((self.web / "rule.ts").read_text(encoding="utf-8"), "export const limit = 3000\n")

    def test_show_without_a_checkout_says_how_to_get_one(self) -> None:
        status, _, err = self.run_command("show", "web", "rule.ts")
        self.assertEqual(status, 2)
        self.assertIn("scripts/workspace.py clone web", err)

    def test_doctor_passes_when_the_checkout_has_the_baseline_and_the_parity_document_cites_it(self) -> None:
        self.run_command("link", "web", str(self.web))
        status, out, _ = self.run_command("doctor")
        self.assertEqual(status, 0, out)
        self.assertIn(f"parity baseline: {self.baseline[:12]}", out)
        self.assertIn("This machine:", out)

    def test_doctor_fails_when_the_checkout_is_missing(self) -> None:
        status, out, _ = self.run_command("doctor")
        self.assertEqual(status, 1)
        self.assertIn("checkout: not found", out)

    def test_doctor_fails_when_the_parity_document_cites_another_baseline(self) -> None:
        self.run_command("link", "web", str(self.web))
        self.write_manifest("0" * 40)
        status, out, _ = self.run_command("doctor")
        self.assertEqual(status, 1)
        self.assertIn("does not cite the baseline", out)

    def test_clone_fetches_a_missing_repository_and_records_it(self) -> None:
        # Clone from the local stand-in: point the manifest's URL at it.
        text = (self.root / "workspace.toml").read_text(encoding="utf-8").replace(WEB_URL, str(self.web))
        (self.root / "workspace.toml").write_text(text, encoding="utf-8")
        destination = self.base / "cloned"
        status, out, err = self.run_command("clone", "web", "--path", str(destination))
        self.assertEqual(status, 0, err)
        self.assertTrue((destination / "rule.ts").is_file())
        self.assertEqual(workspace.local_paths(self.root)["web"], destination)

    def test_editor_lists_this_repository_and_each_checkout_found(self) -> None:
        self.run_command("link", "web", str(self.web))
        status, _, _ = self.run_command("editor")
        self.assertEqual(status, 0)
        written = (self.root / "pubky-native.code-workspace").read_text(encoding="utf-8")
        self.assertEqual(re.findall(r'"path": "([^"]+)"', written), [".", str(self.web)])


if __name__ == "__main__":
    unittest.main()
