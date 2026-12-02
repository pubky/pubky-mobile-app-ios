#!/usr/bin/env python3
"""Unit tests and real-history backtests for scripts/ci-plan.py."""

from __future__ import annotations

import importlib.util
import subprocess
import sys
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
PLAN_PATH = REPO_ROOT / "scripts" / "ci-plan.py"

spec = importlib.util.spec_from_file_location("ci_plan", PLAN_PATH)
assert spec and spec.loader
ci_plan = importlib.util.module_from_spec(spec)
sys.modules["ci_plan"] = ci_plan
spec.loader.exec_module(ci_plan)


class CIPlanUnitTests(unittest.TestCase):
    def setUp(self) -> None:
        self.all_ui = ci_plan.discover_ui_test_classes(REPO_ROOT)
        self.assertGreaterEqual(len(self.all_ui), 30, "expected full PubkyAppUITests inventory on disk")

    def test_docs_only_skips_macos_jobs(self) -> None:
        entries = ci_plan.parse_name_status("M\tREADME.md\nM\tdocs/fixtures.md\nA\tdocs/new-guide.md\n")
        plan = ci_plan.plan_from_entries(entries, self.all_ui)
        self.assertFalse(plan.run_build_and_unit)
        self.assertFalse(plan.run_project_drift)
        self.assertEqual(plan.ui_test_mode, "skip")
        self.assertEqual(plan.ui_shards, [])

    def test_nightly_workflow_only_skips_pr_macos_jobs(self) -> None:
        entries = ci_plan.parse_name_status("M\t.github/workflows/nightly-live-tests.yml\n")
        plan = ci_plan.plan_from_entries(entries, self.all_ui)
        self.assertFalse(plan.run_build_and_unit)
        self.assertFalse(plan.run_project_drift)

    def test_modified_existing_swift_skips_project_drift_and_selects_feature_ui_tests(self) -> None:
        entries = ci_plan.parse_name_status("M\tPubkyApp/Support/FeedbackModel.swift\n")
        plan = ci_plan.plan_from_entries(entries, self.all_ui)
        self.assertTrue(plan.run_build_and_unit)
        self.assertFalse(plan.run_project_drift)
        self.assertEqual(plan.ui_test_mode, "selected")
        self.assertEqual(plan.ui_test_classes, ["FeedbackUITests", "ReportPostUITests"])
        # Small selection collapses to 1 shard (no over-sharding).
        self.assertEqual(len(plan.ui_shards), 1)

    def test_added_swift_file_triggers_project_drift(self) -> None:
        entries = ci_plan.parse_name_status("A\tPubkyApp/Support/NewSupportHelper.swift\n")
        plan = ci_plan.plan_from_entries(entries, self.all_ui)
        self.assertTrue(plan.run_build_and_unit)
        self.assertTrue(plan.run_project_drift)
        self.assertEqual(plan.ui_test_mode, "selected")

    def test_deleted_or_renamed_app_file_falls_back_to_full_ui_suite_and_triggers_drift(self) -> None:
        entries = ci_plan.parse_name_status("D\tPubkyApp/Support/OldFile.swift\n")
        plan = ci_plan.plan_from_entries(entries, self.all_ui)
        self.assertTrue(plan.run_build_and_unit)
        self.assertTrue(plan.run_project_drift)
        self.assertEqual(plan.ui_test_mode, "full")

        renamed = ci_plan.parse_name_status("R100\tPubkyApp/Support/A.swift\tPubkyApp/Support/B.swift\n")
        plan_r = ci_plan.plan_from_entries(renamed, self.all_ui)
        self.assertTrue(plan_r.run_project_drift)
        self.assertEqual(plan_r.ui_test_mode, "full")

    def test_unit_test_only_edit_runs_build_and_unit_skips_drift_and_ui(self) -> None:
        entries = ci_plan.parse_name_status("M\tPubkyAppTests/RouterTests.swift\n")
        plan = ci_plan.plan_from_entries(entries, self.all_ui)
        self.assertTrue(plan.run_build_and_unit)
        self.assertFalse(plan.run_project_drift)
        self.assertEqual(plan.ui_test_mode, "skip")

    def test_shared_layer_or_rust_falls_back_to_full_ui_suite(self) -> None:
        for path in [
            "PubkyApp/Model/AppSessionModel.swift",
            "PubkyApp/Nexus/NexusClient.swift",
            "PubkyApp/Views/Components/PostCardView.swift",
            "PubkyApp/Debug/Fakes.swift",
            "PubkyApp/Observability/CrashReporting.swift",
            "rust/pubky-app-specs-ffi/src/lib.rs",
            "project.yml",
            ".github/workflows/ci.yml",
        ]:
            with self.subTest(path=path):
                entries = ci_plan.parse_name_status(f"M\t{path}\n")
                plan = ci_plan.plan_from_entries(entries, self.all_ui)
                self.assertTrue(plan.run_build_and_unit)
                self.assertEqual(plan.ui_test_mode, "full")

    def test_direct_ui_test_edit_selects_only_that_class(self) -> None:
        entries = ci_plan.parse_name_status("M\tPubkyAppUITests/BookmarksUITests.swift\n")
        plan = ci_plan.plan_from_entries(entries, self.all_ui)
        self.assertTrue(plan.run_build_and_unit)
        self.assertFalse(plan.run_project_drift)
        self.assertEqual(plan.ui_test_mode, "selected")
        self.assertEqual(plan.ui_test_classes, ["BookmarksUITests"])

    def test_shared_ui_test_helper_widens_to_full_ui_suite(self) -> None:
        entries = ci_plan.parse_name_status("M\tPubkyAppUITests/FeedScrolling.swift\n")
        plan = ci_plan.plan_from_entries(entries, self.all_ui)
        self.assertEqual(plan.ui_test_mode, "full")

    def test_uncertain_empty_or_force_full_always_runs_everything(self) -> None:
        for kwargs in [
            {"entries": [], "fallback_reason": None},
            {"entries": None, "fallback_reason": "uncertain-git-diff:missing base"},
            {"entries": ci_plan.parse_name_status("M\tREADME.md\n"), "force_full": True},
            {"entries": ci_plan.parse_name_status("M\tREADME.md\n"), "event": "workflow_dispatch"},
        ]:
            plan = ci_plan.plan_from_entries(all_ui_classes=self.all_ui, **kwargs)
            self.assertTrue(plan.run_build_and_unit)
            self.assertTrue(plan.run_project_drift)
            self.assertEqual(plan.ui_test_mode, "full")

    def test_missing_owner_on_disk_rejects_narrowing_and_falls_back_to_full(self) -> None:
        entries = ci_plan.parse_name_status("M\tPubkyApp/Support/FeedbackModel.swift\n")
        incomplete_inventory = [c for c in self.all_ui if c != "FeedbackUITests"]
        plan = ci_plan.plan_from_entries(entries, incomplete_inventory)
        self.assertEqual(plan.ui_test_mode, "full")
        self.assertTrue(any("missing-ui-test-owner" in r for r in plan.reasons))

    def test_balanced_ui_sharding_covers_every_class_exactly_once(self) -> None:
        for max_shards in (2, 3, 4):
            with self.subTest(max_shards=max_shards):
                shards = ci_plan.pack_ui_shards(self.all_ui, max_shards=max_shards)
                self.assertEqual(len(shards), max_shards)
                covered = [cls for shard in shards for cls in shard["classes"]]
                self.assertEqual(sorted(covered), sorted(self.all_ui))
                estimates = [shard["estimated_seconds"] for shard in shards]
                self.assertLess(max(estimates) - min(estimates), 100.0, f"unbalanced shards: {estimates}")

        # Narrow selection below min_shard_seconds (900 s) collapses to 1 shard (no extra simulator boot).
        narrow = ci_plan.pack_ui_shards(["CollectionWritesUITests", "CardSemanticsUITests"], max_shards=3)
        self.assertEqual(len(narrow), 1)

    def test_all_feature_owner_tables_reference_real_ui_test_classes(self) -> None:
        ui_set = set(self.all_ui)
        for prefix, owners in ci_plan.FEATURE_PREFIX_UI_OWNERS:
            for cls in owners:
                self.assertIn(cls, ui_set, f"{prefix} references non-existent UI test class {cls}")
        for path, owners in ci_plan.FEATURE_FILE_UI_OWNERS.items():
            for cls in owners:
                self.assertIn(cls, ui_set, f"{path} references non-existent UI test class {cls}")

    def test_backtest_recent_regression_commits(self) -> None:
        """Backtest against real historical commits in origin/main to verify zero missed regressions."""
        # Known commits from git history:
        # - dd90121: fix(bottom bar) + added BottomBarTouchUITests.swift -> build, drift, full UI
        # - ba84e5c: fix(collections) -> build, no drift, selected collections UI tests
        # - 13bb5bf: docs-only -> skips macOS
        # - c7bb614: unit-test-only fix -> runs build-and-unit, skips drift & UI
        # - b94e474: added files + project.yml -> runs build-and-unit + project-drift + full UI
        cases = [
            ("dd90121", True, True, "full"),
            ("ba84e5c", True, False, "selected"),
            ("13bb5bf", False, False, "skip"),
            ("c7bb614", True, False, "skip"),
            ("b94e474", True, True, "full"),
        ]
        for sha, exp_build, exp_drift, exp_ui in cases:
            check = subprocess.run(
                ["git", "-C", str(REPO_ROOT), "cat-file", "-e", f"{sha}^{{commit}}"],
                capture_output=True,
                check=False,
            )
            if check.returncode != 0:
                continue
            entries = ci_plan.git_diff_entries(REPO_ROOT, f"{sha}^1", sha)
            plan = ci_plan.plan_from_entries(entries, self.all_ui)
            with self.subTest(commit=sha):
                self.assertEqual(plan.run_build_and_unit, exp_build, plan.reasons)
                self.assertEqual(plan.run_project_drift, exp_drift, plan.reasons)
                self.assertEqual(plan.ui_test_mode, exp_ui, plan.reasons)


if __name__ == "__main__":
    unittest.main()
