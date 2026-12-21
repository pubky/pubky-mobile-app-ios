#!/usr/bin/env python3
"""Unit tests and real-history backtests for scripts/ci-plan.py."""

from __future__ import annotations

import importlib.util
import os
import subprocess
import sys
import tempfile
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
        # Use a controlled fixture inventory so unit tests of planner rules stay decoupled
        # from live repo changes that the planner is designed to recover from (e.g. a
        # contributor renaming a UI test class or introducing a typealias base).
        self.all_ui = sorted(ci_plan.MEASURED_UI_CLASS_SECONDS)
        self.ui_inventory = ci_plan.UITestInventory(
            all_classes=list(self.all_ui),
            file_to_classes={f"PubkyAppUITests/{cls}.swift": [cls] for cls in self.all_ui},
            complete=True,
        )
        self.assertGreaterEqual(len(self.all_ui), 30, "expected controlled UI test inventory fixture")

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
        plan = ci_plan.plan_from_entries(entries, self.ui_inventory)
        self.assertTrue(plan.run_build_and_unit)
        self.assertFalse(plan.run_project_drift)
        self.assertEqual(plan.ui_test_mode, "selected")
        self.assertEqual(plan.ui_test_classes, ["FairAccessUITests", "FeedbackUITests", "ReportPostUITests"])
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
        plan_r = ci_plan.plan_from_entries(renamed, self.ui_inventory)
        self.assertTrue(plan_r.run_project_drift)
        self.assertEqual(plan_r.ui_test_mode, "full")

    def test_rename_out_of_app_or_ui_tests_into_docs_or_unit_tests_runs_full_ui(self) -> None:
        cases = [
            "R100\tPubkyApp/Support/Old.swift\tdocs/Old.md\n",
            "R100\tPubkyAppUITests/BookmarksUITests.swift\tPubkyAppTests/BookmarksHelper.swift\n",
            "R100\tdocs/Old.md\tPubkyApp/Support/New.swift\n",
        ]
        for raw in cases:
            with self.subTest(raw=raw.strip()):
                entries = ci_plan.parse_name_status(raw)
                plan = ci_plan.plan_from_entries(entries, self.ui_inventory)
                self.assertTrue(plan.run_build_and_unit, plan.reasons)
                self.assertTrue(plan.run_project_drift, plan.reasons)
                self.assertEqual(plan.ui_test_mode, "full", plan.reasons)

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
            "PubkyApp/Profile/HTTPClient.swift",
            "PubkyApp/Profile/UserProfile.swift",
            "PubkyApp/Media/FileDeletionService.swift",
            "PubkyApp/Compose/LocalPostsModel.swift",
            "PubkyApp/Settings/LocalPreferences.swift",
            "PubkyApp/Auth/AuthAttempt.swift",
            "PubkyApp/Collections/LocalCollectionsModel.swift",
            "PubkyApp/Collections/CollectionRules.swift",
            "PubkyApp/Info.plist",
            "rust/pubky-app-specs-ffi/src/lib.rs",
            "project.yml",
            ".github/workflows/ci.yml",
        ]:
            with self.subTest(path=path):
                entries = ci_plan.parse_name_status(f"M\t{path}\n")
                plan = ci_plan.plan_from_entries(entries, self.ui_inventory)
                self.assertTrue(plan.run_build_and_unit)
                self.assertEqual(plan.ui_test_mode, "full")

    def test_info_plist_edit_triggers_project_drift_on_pr_and_push(self) -> None:
        entries = ci_plan.parse_name_status("M\tPubkyApp/Info.plist\n")
        for event in ("pull_request", "push"):
            with self.subTest(event=event):
                plan = ci_plan.plan_from_entries(entries, self.ui_inventory, event=event)
                self.assertTrue(plan.run_build_and_unit, plan.reasons)
                self.assertTrue(plan.run_project_drift, plan.reasons)
                self.assertEqual(plan.ui_test_mode, "full", plan.reasons)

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
            plan = ci_plan.plan_from_entries(ui_inventory=self.ui_inventory, **kwargs)
            self.assertTrue(plan.run_build_and_unit)
            self.assertTrue(plan.run_project_drift)
            self.assertEqual(plan.ui_test_mode, "full")

    def test_push_event_runs_full_ui_backstop_for_code_but_skips_docs(self) -> None:
        code_entries = ci_plan.parse_name_status("M\tPubkyApp/Support/FeedbackModel.swift\n")
        code_plan = ci_plan.plan_from_entries(code_entries, self.ui_inventory, event="push")
        self.assertTrue(code_plan.run_build_and_unit)
        self.assertFalse(code_plan.run_project_drift)
        self.assertEqual(code_plan.ui_test_mode, "full")
        self.assertIn("event:push-full-ui-backstop", code_plan.reasons)
        self.assertEqual(len(code_plan.ui_shards), 3)

        docs_entries = ci_plan.parse_name_status("M\tREADME.md\n")
        docs_plan = ci_plan.plan_from_entries(docs_entries, self.ui_inventory, event="push")
        self.assertFalse(docs_plan.run_build_and_unit)
        self.assertFalse(docs_plan.run_project_drift)
        self.assertEqual(docs_plan.ui_test_mode, "skip")

    def test_expanded_feature_owner_map_covers_cross_cutting_journeys(self) -> None:
        expected_owners = {
            "PubkyApp/Legal/LegalPage.swift": {"FairAccessUITests", "SettingsLegalUITests"},
            "PubkyApp/Support/FeedbackModel.swift": {"FeedbackUITests", "ReportPostUITests", "FairAccessUITests"},
            "PubkyApp/Onboarding/OnboardingView.swift": {
                "OnboardingUITests",
                "SignInJourneyUITests",
                "FairAccessUITests",
            },
            "PubkyApp/LinkPreview/LinkPreviewService.swift": {
                "LinkPreviewUITests",
                "CardSemanticsUITests",
                "ComposeJourneyUITests",
                "ReplyParentUITests",
            },
            "PubkyApp/Collections/NewCollectionSheet.swift": {
                "CollectionWritesUITests",
                "CardSemanticsUITests",
                "BookmarksUITests",
                "SignInJourneyUITests",
            },
            "PubkyApp/Views/SettingsView.swift": {
                "SignInJourneyUITests",
                "FeedbackUITests",
                "SettingsLegalUITests",
                "EditProfileUITests",
                "DynamicTypeUITests",
                "FairAccessUITests",
            },
            "PubkyApp/Views/StatusViews.swift": {"ProfileStatusUITests", "SignInJourneyUITests"},
            "PubkyApp/Views/CollectionsView.swift": {"BookmarksUITests", "SignInJourneyUITests", "CollectionWritesUITests"},
            "PubkyApp/Views/FilterDrawerView.swift": {
                "SignInJourneyUITests",
                "DrawerAccessibilityUITests",
                "OnboardingUITests",
            },
            "PubkyApp/Views/DiscoveryDrawerView.swift": {"SignInJourneyUITests", "FeedbackUITests", "DrawerAccessibilityUITests"},
            "PubkyApp/Views/WaitingForRingView.swift": {"FairAccessUITests", "SignInJourneyUITests"},
        }
        for path, required_classes in expected_owners.items():
            with self.subTest(path=path):
                plan = ci_plan.plan_from_entries(ci_plan.parse_name_status(f"M\t{path}\n"), self.ui_inventory)
                self.assertEqual(plan.ui_test_mode, "selected")
                self.assertTrue(required_classes.issubset(set(plan.ui_test_classes)), (path, plan.ui_test_classes))

    def test_ui_discovery_finds_multiple_classes_per_file_and_fails_safe_on_uncertainty(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            ui_dir = root / "PubkyAppUITests"
            ui_dir.mkdir()
            (ui_dir / "BaseUITestCase.swift").write_text(
                "import XCTest\nclass BaseUITestCase: XCTestCase {}\n",
                encoding="utf-8",
            )
            (ui_dir / "SettingsLegalUITests.swift").write_text(
                "import XCTest\n"
                "@MainActor\n"
                "final class SettingsLegalUITests: XCTestCase {}\n"
                "final class ExtraLegalUITests: BaseUITestCase {}\n",
                encoding="utf-8",
            )
            inv = ci_plan.discover_ui_test_inventory(root)
            self.assertTrue(inv.complete, inv.uncertainty_reasons)
            self.assertEqual(
                inv.file_to_classes["PubkyAppUITests/SettingsLegalUITests.swift"],
                ["ExtraLegalUITests", "SettingsLegalUITests"],
            )

            # Direct edit of a multi-class UI test file runs every XCTestCase in that file.
            plan_multi = ci_plan.plan_from_entries(
                ci_plan.parse_name_status("M\tPubkyAppUITests/SettingsLegalUITests.swift\n"),
                inv,
            )
            self.assertEqual(plan_multi.ui_test_mode, "selected")
            self.assertEqual(plan_multi.ui_test_classes, ["ExtraLegalUITests", "SettingsLegalUITests"])

            # Editing a shared base class widens to the full suite.
            plan_base = ci_plan.plan_from_entries(
                ci_plan.parse_name_status("M\tPubkyAppUITests/BaseUITestCase.swift\n"),
                inv,
            )
            self.assertEqual(plan_base.ui_test_mode, "full")

            # Unresolved external test base class fails safe to whole-target PubkyAppUITests.
            (ui_dir / "MysteryUITests.swift").write_text(
                "import XCTest\nfinal class MysteryUITests: ExternalBase {}\n",
                encoding="utf-8",
            )
            uncertain_inv = ci_plan.discover_ui_test_inventory(root)
            self.assertFalse(uncertain_inv.complete)
            plan_uncertain = ci_plan.plan_from_entries(
                ci_plan.parse_name_status("M\tPubkyAppUITests/SettingsLegalUITests.swift\n"),
                uncertain_inv,
            )
            self.assertEqual(plan_uncertain.ui_test_mode, "full")
            self.assertEqual(len(plan_uncertain.ui_shards), 1)
            self.assertEqual(plan_uncertain.ui_shards[0]["name"], "all")
            self.assertEqual(plan_uncertain.ui_shards[0]["only_testing"], "-only-testing:PubkyAppUITests")

    def test_ui_discovery_falls_back_to_whole_target_on_typealias_backticks_unicode_and_extensions(self) -> None:
        cases = [
            (
                "typealias",
                "TypealiasUITests.swift",
                "import XCTest\ntypealias AppTestCase = XCTestCase\nfinal class TypealiasUITests: AppTestCase {}\n",
            ),
            (
                "backticked-identifier",
                "BacktickUITests.swift",
                "import XCTest\nfinal class `DefaultUITests`: XCTestCase {}\n",
            ),
            (
                "unicode-identifier",
                "CafeUITests.swift",
                "import XCTest\nfinal class CaféUITests: XCTestCase {}\n",
            ),
            (
                "extension-test-method",
                "ExtraTestsExtension.swift",
                "import XCTest\nextension KnownUITests { func testFromExtension() {} }\n",
            ),
        ]
        for label, filename, source in cases:
            with self.subTest(case=label):
                with tempfile.TemporaryDirectory() as tmp:
                    root = Path(tmp)
                    ui_dir = root / "PubkyAppUITests"
                    ui_dir.mkdir()
                    (ui_dir / "KnownUITests.swift").write_text(
                        "import XCTest\nfinal class KnownUITests: XCTestCase { func testOne() {} }\n",
                        encoding="utf-8",
                    )
                    (ui_dir / filename).write_text(source, encoding="utf-8")
                    inv = ci_plan.discover_ui_test_inventory(root)
                    self.assertFalse(inv.complete, f"{label} should mark inventory incomplete")

                    # PR, push to main, and force_full must all use whole-target selection so no class is omitted.
                    for kwargs in [
                        {"event": "pull_request", "force_full": False},
                        {"event": "push", "force_full": False},
                        {"event": "pull_request", "force_full": True},
                    ]:
                        plan = ci_plan.plan_from_entries(
                            ci_plan.parse_name_status("M\tPubkyApp/Support/FeedbackModel.swift\n"),
                            inv,
                            **kwargs,
                        )
                        self.assertEqual(plan.ui_test_mode, "full")
                        self.assertEqual(len(plan.ui_shards), 1)
                        self.assertEqual(plan.ui_shards[0]["name"], "all")
                        self.assertEqual(plan.ui_shards[0]["only_testing"], "-only-testing:PubkyAppUITests")
                        self.assertEqual(plan.ui_shards[0]["timeout_minutes"], 180)

    def test_inline_shared_helper_in_ui_test_file_widens_edits_to_full(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            ui_dir = root / "PubkyAppUITests"
            ui_dir.mkdir()
            (ui_dir / "SettingsLegalUITests.swift").write_text(
                "import XCTest\n"
                "final class SettingsLegalUITests: XCTestCase { func testA() { InAppBrowser.close() } }\n"
                "enum InAppBrowser { static func close() {} }\n",
                encoding="utf-8",
            )
            (ui_dir / "FairAccessUITests.swift").write_text(
                "import XCTest\n"
                "final class FairAccessUITests: XCTestCase { func testB() { InAppBrowser.close() } }\n",
                encoding="utf-8",
            )
            inv = ci_plan.discover_ui_test_inventory(root)
            self.assertTrue(inv.complete, inv.uncertainty_reasons)
            self.assertIn("PubkyAppUITests/SettingsLegalUITests.swift", inv.shared_base_files)
            self.assertNotIn("PubkyAppUITests/FairAccessUITests.swift", inv.shared_base_files)

            plan_helper_owner = ci_plan.plan_from_entries(
                ci_plan.parse_name_status("M\tPubkyAppUITests/SettingsLegalUITests.swift\n"),
                inv,
            )
            self.assertEqual(plan_helper_owner.ui_test_mode, "full")

            plan_consumer = ci_plan.plan_from_entries(
                ci_plan.parse_name_status("M\tPubkyAppUITests/FairAccessUITests.swift\n"),
                inv,
            )
            self.assertEqual(plan_consumer.ui_test_mode, "selected")
            self.assertEqual(plan_consumer.ui_test_classes, ["FairAccessUITests"])

    def test_write_github_output_flattens_multiline_diagnostics(self) -> None:
        plan = ci_plan.plan_from_entries(
            entries=None,
            ui_inventory=self.ui_inventory,
            fallback_reason="uncertain-git-diff:fatal: bad revision\nhint: verify base\r\nthird line",
        )
        with tempfile.TemporaryDirectory() as tmp:
            out_path = Path(tmp) / "github_output.txt"
            ci_plan.write_github_output(plan, out_path)
            lines = out_path.read_text(encoding="utf-8").splitlines()
            self.assertEqual(len(lines), 10)
            for line in lines:
                self.assertIn("=", line)
            reasons_line = next(line for line in lines if line.startswith("reasons="))
            self.assertIn("fatal: bad revision hint: verify base third line", reasons_line)

    def test_live_repo_discovery_recovers_safely_without_blocking_preflight(self) -> None:
        live_inv = ci_plan.discover_ui_test_inventory(REPO_ROOT)
        plan = ci_plan.plan_from_entries(
            ci_plan.parse_name_status("M\tPubkyApp/Model/AppSessionModel.swift\n"),
            live_inv,
        )
        self.assertTrue(plan.run_build_and_unit)
        self.assertEqual(plan.ui_test_mode, "full")
        self.assertGreaterEqual(len(plan.ui_shards), 1)
        if not live_inv.complete:
            self.assertEqual(plan.ui_shards[0]["only_testing"], "-only-testing:PubkyAppUITests")

    def test_include_working_tree_detects_staged_unstaged_and_untracked_changes(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            repo = Path(tmp)
            git_env = {"GIT_CONFIG_NOSYSTEM": "1"}

            def git(*args: str) -> str:
                proc = subprocess.run(
                    ["git", "-C", str(repo), "-c", "user.name=Test", "-c", "user.email=test@example.com", *args],
                    capture_output=True,
                    text=True,
                    check=True,
                    env={**os.environ, **git_env},
                )
                return proc.stdout.strip()

            git("init", "-b", "main")
            (repo / "README.md").write_text("hello\n", encoding="utf-8")
            (repo / "PubkyApp" / "Support").mkdir(parents=True)
            (repo / "PubkyApp" / "Views").mkdir(parents=True)
            (repo / "PubkyApp" / "Support" / "FeedbackModel.swift").write_text("struct FeedbackModel {}\n", encoding="utf-8")
            (repo / "PubkyApp" / "Views" / "SettingsView.swift").write_text("struct SettingsView {}\n", encoding="utf-8")
            git("add", ".")
            git("commit", "-m", "base")
            base_sha = git("rev-parse", "HEAD")

            # Commit a docs-only change.
            (repo / "README.md").write_text("hello world\n", encoding="utf-8")
            git("add", "README.md")
            git("commit", "-m", "docs")

            # Add staged, unstaged, and untracked Swift edits.
            (repo / "PubkyApp" / "Views" / "SettingsView.swift").write_text("struct SettingsView { let x = 1 }\n", encoding="utf-8")
            git("add", "PubkyApp/Views/SettingsView.swift")
            (repo / "PubkyApp" / "Support" / "FeedbackModel.swift").write_text("struct FeedbackModel { let y = 2 }\n", encoding="utf-8")
            (repo / "PubkyApp" / "Support" / "NewHelper.swift").write_text("struct NewHelper {}\n", encoding="utf-8")

            committed_only = ci_plan.git_diff_entries(repo, base_sha, "HEAD", include_working_tree=False)
            self.assertEqual([e.path for e in committed_only], ["README.md"])

            working_tree = ci_plan.git_diff_entries(repo, base_sha, "HEAD", include_working_tree=True)
            paths = {e.path for e in working_tree}
            self.assertEqual(
                paths,
                {
                    "README.md",
                    "PubkyApp/Views/SettingsView.swift",
                    "PubkyApp/Support/FeedbackModel.swift",
                    "PubkyApp/Support/NewHelper.swift",
                },
            )
            plan = ci_plan.plan_from_entries(working_tree, self.ui_inventory)
            self.assertTrue(plan.run_build_and_unit)
            self.assertTrue(plan.run_project_drift)
            self.assertEqual(plan.ui_test_mode, "selected")
            self.assertIn("FeedbackUITests", plan.ui_test_classes)
            self.assertIn("SignInJourneyUITests", plan.ui_test_classes)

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

    def test_feature_owner_tables_are_consistent_with_known_timings(self) -> None:
        known_classes = set(ci_plan.MEASURED_UI_CLASS_SECONDS)
        for prefix, owners in ci_plan.FEATURE_PREFIX_UI_OWNERS:
            for cls in owners:
                self.assertIn(cls, known_classes, f"{prefix} references unknown UI test class {cls}")
        for path, owners in ci_plan.FEATURE_FILE_UI_OWNERS.items():
            for cls in owners:
                self.assertIn(cls, known_classes, f"{path} references unknown UI test class {cls}")

    # Monorepo routing: the Linux Rust job (run_rust_linux) and the Android job (run_android) next to the Apple jobs
    # above.

    def test_docs_only_change_runs_no_platform(self) -> None:
        entries = ci_plan.parse_name_status("M\tREADME.md\nM\tdocs/architecture.md\n")
        for event in ("pull_request", "push"):
            with self.subTest(event=event):
                plan = ci_plan.plan_from_entries(entries, self.ui_inventory, event=event)
                self.assertFalse(plan.run_rust_linux, plan.reasons)
                self.assertFalse(plan.run_android, plan.reasons)

    def test_workspace_manifest_and_script_run_no_platform(self) -> None:
        entries = ci_plan.parse_name_status("M\tworkspace.toml\nM\tscripts/workspace.py\nM\tscripts/test_workspace.py\n")
        for event in ("pull_request", "push"):
            with self.subTest(event=event):
                plan = ci_plan.plan_from_entries(entries, self.ui_inventory, event=event)
                self.assertFalse(plan.run_build_and_unit, plan.reasons)
                self.assertEqual(plan.ui_test_mode, "skip", plan.reasons)
                self.assertFalse(plan.run_rust_linux, plan.reasons)
                self.assertFalse(plan.run_android, plan.reasons)

    def test_rust_change_runs_linux_rust_and_android_and_keeps_full_apple_coverage(self) -> None:
        for path in ["rust/pubky-app-specs-ffi/src/auth.rs", "rust/pubky-app-specs-ffi/Cargo.lock"]:
            with self.subTest(path=path):
                plan = ci_plan.plan_from_entries(ci_plan.parse_name_status(f"M\t{path}\n"), self.ui_inventory)
                self.assertTrue(plan.run_rust_linux, plan.reasons)
                self.assertTrue(plan.run_android, plan.reasons)
                self.assertTrue(plan.run_build_and_unit, plan.reasons)
                self.assertFalse(plan.run_project_drift, plan.reasons)
                self.assertEqual(plan.ui_test_mode, "full", plan.reasons)

    def test_shared_fixture_change_runs_every_platform(self) -> None:
        for raw in ["M\tshared/fixtures/posts.json\n", "A\tshared/fixtures/new-profile.json\n"]:
            with self.subTest(raw=raw.strip()):
                plan = ci_plan.plan_from_entries(ci_plan.parse_name_status(raw), self.ui_inventory)
                self.assertTrue(plan.run_rust_linux, plan.reasons)
                self.assertTrue(plan.run_android, plan.reasons)
                self.assertTrue(plan.run_build_and_unit, plan.reasons)
                self.assertEqual(plan.ui_test_mode, "full", plan.reasons)

    def test_android_only_change_skips_apple_jobs(self) -> None:
        entries = ci_plan.parse_name_status(
            "M\tandroid/app/build.gradle.kts\n"
            "A\tandroid/app/src/main/java/app/pubky/MainActivity.kt\n"
            "D\tandroid/app/src/main/java/app/pubky/Old.kt\n"
            "M\tdocs/fixtures.md\n"
        )
        plan = ci_plan.plan_from_entries(entries, self.ui_inventory)
        self.assertFalse(plan.run_build_and_unit, plan.reasons)
        self.assertFalse(plan.run_project_drift, plan.reasons)
        self.assertEqual(plan.ui_test_mode, "skip", plan.reasons)
        self.assertEqual(plan.ui_shards, [])
        self.assertTrue(plan.run_android, plan.reasons)
        self.assertFalse(plan.run_rust_linux, plan.reasons)

    def test_android_build_scripts_run_only_the_android_job(self) -> None:
        for path in [
            "scripts/bootstrap-android.sh",
            "scripts/build-android-rust.sh",
            "scripts/android_rust.py",
            "scripts/test_android_rust.py",
            "scripts/ci-android-emulator.sh",
            "scripts/test_ci_android_emulator.py",
        ]:
            with self.subTest(path=path):
                plan = ci_plan.plan_from_entries(ci_plan.parse_name_status(f"M\t{path}\n"), self.ui_inventory)
                self.assertFalse(plan.run_build_and_unit, plan.reasons)
                self.assertFalse(plan.run_project_drift, plan.reasons)
                self.assertEqual(plan.ui_test_mode, "skip", plan.reasons)
                self.assertTrue(plan.run_android, plan.reasons)
                self.assertFalse(plan.run_rust_linux, plan.reasons)

    def test_apple_only_change_runs_no_other_platform(self) -> None:
        for raw in [
            "M\tPubkyApp/Support/FeedbackModel.swift\n",
            "A\tPubkyApp/Support/NewSupportHelper.swift\n",
            "D\tPubkyApp/Support/OldFile.swift\n",
            "M\tPubkyAppTests/RouterTests.swift\n",
            "M\tPubkyAppUITests/BookmarksUITests.swift\n",
            "M\tPubkyAppLiveTests/NexusLiveContractTests.swift\n",
            "M\tPubkyApp.xcodeproj/project.pbxproj\n",
            "M\tproject.yml\n",
            "M\tConfig/Shared.xcconfig\n",
            "M\tPackages/PubkyAppSpecsKit/Package.swift\n",
            "M\tscripts/bootstrap.sh\n",
            "M\t.github/actions/setup/action.yml\n",
        ]:
            with self.subTest(raw=raw.strip()):
                plan = ci_plan.plan_from_entries(ci_plan.parse_name_status(raw), self.ui_inventory)
                self.assertTrue(plan.run_build_and_unit, plan.reasons)
                self.assertFalse(plan.run_rust_linux, plan.reasons)
                self.assertFalse(plan.run_android, plan.reasons)

    def test_android_paths_do_not_widen_apple_selection_in_a_mixed_change(self) -> None:
        apple_only = ci_plan.parse_name_status("M\tPubkyApp/Support/FeedbackModel.swift\n")
        mixed = ci_plan.parse_name_status("M\tPubkyApp/Support/FeedbackModel.swift\nM\tandroid/app/build.gradle.kts\n")
        apple_plan = ci_plan.plan_from_entries(apple_only, self.ui_inventory)
        mixed_plan = ci_plan.plan_from_entries(mixed, self.ui_inventory)
        self.assertEqual(mixed_plan.run_build_and_unit, apple_plan.run_build_and_unit)
        self.assertEqual(mixed_plan.run_project_drift, apple_plan.run_project_drift)
        self.assertEqual(mixed_plan.ui_test_mode, "selected", mixed_plan.reasons)
        self.assertEqual(mixed_plan.ui_test_classes, apple_plan.ui_test_classes)
        self.assertTrue(mixed_plan.run_android, mixed_plan.reasons)
        self.assertFalse(mixed_plan.run_rust_linux, mixed_plan.reasons)

    def test_unknown_path_runs_every_platform(self) -> None:
        for path in ["tools/new-script.sh", "Gemfile", "scripts/generate-licence-notices.sh", ".github/workflows/android.yml"]:
            with self.subTest(path=path):
                plan = ci_plan.plan_from_entries(ci_plan.parse_name_status(f"M\t{path}\n"), self.ui_inventory)
                self.assertTrue(plan.run_build_and_unit, plan.reasons)
                self.assertEqual(plan.ui_test_mode, "full", plan.reasons)
                self.assertTrue(plan.run_rust_linux, plan.reasons)
                self.assertTrue(plan.run_android, plan.reasons)

    def test_rename_runs_every_platform(self) -> None:
        # (raw, Apple UI mode): a rename inside Apple paths keeps today's Apple selection; one touching Android,
        # shared or unknown paths also runs the whole Apple suite.
        cases = [
            ("R100\tandroid/app/A.kt\tandroid/app/B.kt\n", "full"),
            ("R100\tandroid/app/fixture.json\tshared/fixtures/fixture.json\n", "full"),
            ("R100\trust/pubky-app-specs-ffi/src/a.rs\trust/pubky-app-specs-ffi/src/b.rs\n", "full"),
            ("R100\tPubkyApp/Support/A.swift\tPubkyApp/Support/B.swift\n", "full"),
            ("R100\tPubkyAppTests/OldTests.swift\tPubkyAppTests/NewTests.swift\n", "skip"),
        ]
        for raw, apple_ui_mode in cases:
            with self.subTest(raw=raw.strip()):
                plan = ci_plan.plan_from_entries(ci_plan.parse_name_status(raw), self.ui_inventory)
                self.assertTrue(plan.run_build_and_unit, plan.reasons)
                self.assertEqual(plan.ui_test_mode, apple_ui_mode, plan.reasons)
                self.assertTrue(plan.run_rust_linux, plan.reasons)
                self.assertTrue(plan.run_android, plan.reasons)

    def test_planner_or_workflow_change_runs_every_platform(self) -> None:
        for path in [".github/workflows/ci.yml", "scripts/ci-plan.py", "scripts/test_ci_plan.py"]:
            with self.subTest(path=path):
                plan = ci_plan.plan_from_entries(ci_plan.parse_name_status(f"M\t{path}\n"), self.ui_inventory)
                self.assertTrue(plan.run_build_and_unit, plan.reasons)
                self.assertEqual(plan.ui_test_mode, "full", plan.reasons)
                self.assertTrue(plan.run_rust_linux, plan.reasons)
                self.assertTrue(plan.run_android, plan.reasons)

    def test_full_runs_enable_every_platform(self) -> None:
        for kwargs in [
            {"entries": [], "fallback_reason": None},
            {"entries": None, "fallback_reason": "uncertain-git-diff:missing base"},
            {"entries": ci_plan.parse_name_status("M\tREADME.md\n"), "force_full": True},
            {"entries": ci_plan.parse_name_status("M\tREADME.md\n"), "event": "workflow_dispatch"},
            {"entries": ci_plan.parse_name_status("M\tREADME.md\n"), "event": "schedule"},
        ]:
            with self.subTest(kwargs={k: v for k, v in kwargs.items() if k != "entries"}):
                plan = ci_plan.plan_from_entries(ui_inventory=self.ui_inventory, **kwargs)
                self.assertTrue(plan.run_rust_linux, plan.reasons)
                self.assertTrue(plan.run_android, plan.reasons)

    def test_unexpected_status_on_an_android_path_runs_every_platform(self) -> None:
        # Only added, modified and deleted files are understood. A type change (T), an unmerged path (U) or
        # anything else is uncertainty, and uncertainty runs everything.
        for raw in ["T\tandroid/link\n", "U\tandroid/conflict.kt\n", "X\tandroid/odd.kt\n"]:
            with self.subTest(raw=raw.strip()):
                plan = ci_plan.plan_from_entries(ci_plan.parse_name_status(raw), self.ui_inventory)
                self.assertTrue(plan.run_build_and_unit, plan.reasons)
                self.assertEqual(plan.ui_test_mode, "full", plan.reasons)
                self.assertTrue(plan.run_rust_linux, plan.reasons)
                self.assertTrue(plan.run_android, plan.reasons)

    def test_push_to_main_backstops_rust_and_android_for_any_code_change(self) -> None:
        for raw in ["M\tPubkyApp/Support/FeedbackModel.swift\n", "M\tandroid/app/build.gradle.kts\n"]:
            with self.subTest(raw=raw.strip()):
                plan = ci_plan.plan_from_entries(ci_plan.parse_name_status(raw), self.ui_inventory, event="push")
                self.assertTrue(plan.run_rust_linux, plan.reasons)
                self.assertTrue(plan.run_android, plan.reasons)
        # An Android-only push still skips the Apple jobs: nothing in it reaches the Apple app.
        android_push = ci_plan.plan_from_entries(
            ci_plan.parse_name_status("M\tandroid/app/build.gradle.kts\n"), self.ui_inventory, event="push"
        )
        self.assertFalse(android_push.run_build_and_unit, android_push.reasons)
        self.assertEqual(android_push.ui_test_mode, "skip", android_push.reasons)

    def test_write_github_output_includes_platform_routes(self) -> None:
        plan = ci_plan.plan_from_entries(
            ci_plan.parse_name_status("M\tandroid/app/build.gradle.kts\n"), self.ui_inventory
        )
        with tempfile.TemporaryDirectory() as tmp:
            out_path = Path(tmp) / "github_output.txt"
            ci_plan.write_github_output(plan, out_path)
            lines = out_path.read_text(encoding="utf-8").splitlines()
        self.assertIn("run_rust_linux=false", lines)
        self.assertIn("run_android=true", lines)
        self.assertEqual(plan.to_dict()["run_android"], True)
        self.assertEqual(plan.to_dict()["run_rust_linux"], False)

    def test_workflow_wires_the_platform_routes(self) -> None:
        workflow = (REPO_ROOT / ".github" / "workflows" / "ci.yml").read_text(encoding="utf-8")
        for output in ("run_rust_linux", "run_android"):
            with self.subTest(output=output):
                self.assertIn(f"{output}: ${{{{ steps.plan.outputs.{output} }}}}", workflow)
        self.assertIn("needs.preflight.outputs.run_rust_linux == 'true'", workflow)
        self.assertIn("needs.preflight.outputs.run_android == 'true'", workflow)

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
