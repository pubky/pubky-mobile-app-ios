#!/usr/bin/env python3
"""Deterministic CI diff planner and affected-UI-test selector for pubky-native.

Given a Git diff (or explicit --status-file for testing), decides:
  1. run_build_and_unit: whether macOS build + PubkyAppTests must run.
     (Unit tests run all ~1,616 tests in ~12 s, so we never subset unit tests.)
  2. run_project_drift: whether XcodeGen project-drift check must run on macOS.
  3. ui_test_mode: "skip" | "selected" | "full" for PubkyAppUITests (173 tests, ~63 min serial),
     along with explicit -only-testing targets and optional timing-balanced shards.
  4. run_rust_linux: whether the shared Rust crate's tests run on Linux.
  5. run_android: whether the Android jobs run (android-build: assemble, lint and JVM unit tests of android/;
     android-emulator: the instrumentation tests on an x86_64 emulator).

The repository is a monorepo. Path classes and the jobs they reach:
  - docs and other non-build files: nothing.
  - Apple (PubkyApp*/, PubkyApp.xcodeproj/, Config/, Packages/, project.yml, Apple-only scripts and actions): the Apple
    jobs, selected by the rules below.
  - android/ and the Android build scripts (ANDROID_ONLY_EXACT_FILES): the Android jobs only. An Android-only change
    skips every Apple job.
  - shared code and fixtures (rust/, shared/): every platform.
  - the planner and the CI workflow themselves, any unknown path, and any rename or copy outside docs: every platform.

Design rule: any uncertainty (missing base commit, empty/unreadable diff, deleted/renamed
source file, shared layer edit, unknown path, incomplete XCTestCase discovery, push to main,
or PUBKY_CI_FORCE_FULL=true) fails safe to running everything ("full"). Every decision records
machine- and human-readable reasons.
"""

from __future__ import annotations

import argparse
import json
import os
import re
import subprocess
import sys
from dataclasses import dataclass, field
from pathlib import Path

ZERO_SHA = "0" * 40

# Only paths guaranteed not to affect Xcode builds, Swift unit tests, or UI behavior.
NON_BUILD_EXACT_FILES = frozenset(
    {
        "README.md",
        "AGENTS.md",
        "CLAUDE.md",
        "THIRD_PARTY_NOTICES.md",
        "LICENSE",
        "LICENSE.md",
        "LICENSE.txt",
        ".gitignore",
        ".gitattributes",
        ".swiftformat",
        ".github/CODEOWNERS",
        ".github/pull_request_template.md",
        ".github/workflows/nightly-live-tests.yml",
        ".github/workflows/lint.yml",
        # The workspace manifest and its script point at other repositories; no app builds from them. The script's
        # tests run in preflight on every change (unittest discover over scripts/).
        "workspace.toml",
        "scripts/workspace.py",
        "scripts/test_workspace.py",
    }
)

NON_BUILD_PREFIXES = (
    "docs/",
    ".github/ISSUE_TEMPLATE/",
)

# Monorepo path classes (see the module docstring). Anything matching none of these and not a non-build path is
# unknown and runs every platform.
ANDROID_PREFIXES = ("android/",)
# bootstrap-android.sh installs the JDK, Android SDK and NDK the Android job builds with; build-android-rust.sh and
# android_rust.py build the shared crate for Android and check the result; ci-android-emulator.sh runs the emulator
# job. No other job reads them (the crate's own changes, under rust/, still reach every platform).
ANDROID_ONLY_EXACT_FILES = frozenset(
    {
        "scripts/bootstrap-android.sh",
        "scripts/build-android-rust.sh",
        "scripts/android_rust.py",
        "scripts/ci-android-emulator.sh",
        "scripts/test_android_rust.py",
        "scripts/test_ci_android_emulator.py",
    }
)
SHARED_PREFIXES = ("rust/", "shared/")
# The planner, its tests and the workflow that runs every platform's jobs.
CI_SELF_FILES = frozenset(
    {
        ".github/workflows/ci.yml",
        "scripts/ci-plan.py",
        "scripts/test_ci_plan.py",
    }
)
# Paths that only reach the Apple app and its jobs. bootstrap.sh builds the iOS XCFramework from rust/ and the setup
# action only prepares macOS runners; neither affects the Linux crate tests or Android.
APPLE_ONLY_PREFIXES = (
    "PubkyApp/",
    "PubkyAppTests/",
    "PubkyAppUITests/",
    "PubkyAppLiveTests/",
    "PubkyApp.xcodeproj/",
    "Config/",
    "Packages/",
    ".github/actions/setup/",
)
APPLE_ONLY_EXACT_FILES = frozenset(
    {
        "project.yml",
        "scripts/bootstrap.sh",
        "scripts/test-changed.sh",
        "scripts/upload-dsyms-to-sentry.sh",
        "scripts/import-lucide-icons.mjs",
    }
)

# Roots watched by XcodeGen (project.yml) where adding, deleting, or renaming any file changes project.pbxproj.
XCODEGEN_SOURCE_ROOTS = (
    "PubkyApp/",
    "PubkyAppTests/",
    "PubkyAppUITests/",
    "PubkyAppLiveTests/",
    "Config/",
    "Packages/",
)

# Files whose modification directly affects XcodeGen output or the drift check itself.
PROJECT_DRIFT_TRIGGER_EXACT = frozenset(
    {
        "project.yml",
        "PubkyApp/Info.plist",
        ".github/workflows/ci.yml",
        "scripts/ci-plan.py",
    }
)

PROJECT_DRIFT_TRIGGER_PREFIXES = (
    "PubkyApp.xcodeproj/",
    "Config/",
)

# Measured per-class UI test durations in seconds from CI Run 46556355618 (xcode-27, iPhone 17 iOS 27.2).
# Used only to balance shards (LPT bin-packing); discovery scans actual XCTestCase subclasses under
# PubkyAppUITests/ on disk so new test classes are never dropped.
MEASURED_UI_CLASS_SECONDS: dict[str, float] = {
    "ArticleComposeUITests": 199.9,
    "BookmarksUITests": 146.3,
    "BottomBarKeyboardUITests": 16.6,
    "BottomBarTouchUITests": 44.6,
    "CardSemanticsUITests": 209.1,
    "CollectionWritesUITests": 156.1,
    "ComposeJourneyUITests": 261.6,
    "ComposeWithFilesUITests": 68.9,
    "ComposeWithPhotoUITests": 37.2,
    "ComposerDraftUITests": 155.2,
    "CustomFeedWritesUITests": 108.4,
    "DeleteAccountUITests": 85.1,
    "DrawerAccessibilityUITests": 27.6,
    "DynamicTypeUITests": 66.1,
    "EditProfileUITests": 112.5,
    "FairAccessUITests": 431.7,
    "FeedbackUITests": 132.0,
    "HomeFeedTabsUITests": 30.0,
    "LinkPreviewUITests": 22.2,
    "MediaViewerUITests": 84.1,
    "ModerationBlurUITests": 130.3,
    "OnboardingUITests": 99.6,
    "OwnProfileLocalPostsUITests": 58.0,
    "PostCardReflowUITests": 52.7,
    "PostDeletionUITests": 246.0,
    "PostEditUITests": 132.2,
    "ProfileReplyBarDynamicTypeUITests": 33.4,
    "ProfileStatusUITests": 138.3,
    "ReplyParentUITests": 37.8,
    "ReportPostUITests": 103.6,
    "SettingsLegalUITests": 39.5,
    "SignInJourneyUITests": 321.1,
}

DEFAULT_NEW_UI_CLASS_SECONDS = 105.0

# Explicit, conservative feature -> UI test class ownership.
# Only genuinely self-contained feature folders belong here. Cross-cutting directories that hold
# app-wide shared code (App/, Model/, Nexus/, Debug/, DesignSystem/, SDK/, Session/, Auth/,
# Settings/, Profile/, Media/, Compose/, Views/Components/, shared Views like MainView/RootView/
# HomeTimelineView/PostDetailView/UserProfileView, Resources/, Packages/, rust/, project.yml,
# Config/, .github/) intentionally fall through to the FULL UI test suite.
FEATURE_PREFIX_UI_OWNERS: tuple[tuple[str, tuple[str, ...]], ...] = (
    (
        "PubkyApp/Legal/",
        ("SettingsLegalUITests", "SignInJourneyUITests", "DeleteAccountUITests", "FairAccessUITests"),
    ),
    (
        "PubkyApp/Support/",
        ("FeedbackUITests", "ReportPostUITests", "FairAccessUITests"),
    ),
    (
        "PubkyApp/Onboarding/",
        ("OnboardingUITests", "SignInJourneyUITests", "FairAccessUITests"),
    ),
    (
        "PubkyApp/Signup/",
        ("FairAccessUITests", "SignInJourneyUITests", "OnboardingUITests"),
    ),
    (
        "PubkyApp/LinkPreview/",
        ("LinkPreviewUITests", "CardSemanticsUITests", "ComposeJourneyUITests", "ReplyParentUITests"),
    ),
)

FEATURE_FILE_UI_OWNERS: dict[str, tuple[str, ...]] = {
    "PubkyApp/Collections/CollectionWriteService.swift": (
        "CollectionWritesUITests",
        "CardSemanticsUITests",
        "BookmarksUITests",
        "SignInJourneyUITests",
    ),
    "PubkyApp/Collections/NewCollectionModel.swift": (
        "CollectionWritesUITests",
        "CardSemanticsUITests",
        "BookmarksUITests",
        "SignInJourneyUITests",
    ),
    "PubkyApp/Collections/NewCollectionSheet.swift": (
        "CollectionWritesUITests",
        "CardSemanticsUITests",
        "BookmarksUITests",
        "SignInJourneyUITests",
    ),
    "PubkyApp/Views/SettingsView.swift": (
        "SettingsLegalUITests",
        "DeleteAccountUITests",
        "ModerationBlurUITests",
        "SignInJourneyUITests",
        "FeedbackUITests",
        "EditProfileUITests",
        "DynamicTypeUITests",
        "FairAccessUITests",
    ),
    "PubkyApp/Views/DeleteAccountSheet.swift": ("DeleteAccountUITests",),
    "PubkyApp/Views/StatusViews.swift": ("ProfileStatusUITests", "SignInJourneyUITests"),
    "PubkyApp/Views/CollectionsView.swift": (
        "CollectionWritesUITests",
        "CardSemanticsUITests",
        "BookmarksUITests",
        "SignInJourneyUITests",
    ),
    "PubkyApp/Views/CustomFeedSheet.swift": (
        "CustomFeedWritesUITests",
        "DrawerAccessibilityUITests",
        "HomeFeedTabsUITests",
        "SignInJourneyUITests",
    ),
    "PubkyApp/Views/FilterDrawerView.swift": (
        "DrawerAccessibilityUITests",
        "HomeFeedTabsUITests",
        "CustomFeedWritesUITests",
        "SignInJourneyUITests",
        "OnboardingUITests",
    ),
    "PubkyApp/Views/DiscoveryDrawerView.swift": (
        "DrawerAccessibilityUITests",
        "HomeFeedTabsUITests",
        "SignInJourneyUITests",
        "FeedbackUITests",
    ),
    "PubkyApp/Views/JoinView.swift": (
        "FairAccessUITests",
        "SignInJourneyUITests",
        "OnboardingUITests",
    ),
    "PubkyApp/Views/SignInView.swift": (
        "SignInJourneyUITests",
        "FairAccessUITests",
        "OnboardingUITests",
    ),
    "PubkyApp/Views/WaitingForRingView.swift": ("SignInJourneyUITests", "FairAccessUITests"),
    "PubkyApp/Social/AccountDeletionService.swift": ("DeleteAccountUITests",),
    "PubkyApp/Social/SocialWriteService+Bookmarks.swift": ("BookmarksUITests", "SignInJourneyUITests"),
    "PubkyApp/Social/SocialWriteService+Collections.swift": (
        "CollectionWritesUITests",
        "CardSemanticsUITests",
        "SignInJourneyUITests",
    ),
    "PubkyApp/Social/SocialWriteService+Feeds.swift": (
        "CustomFeedWritesUITests",
        "HomeFeedTabsUITests",
        "SignInJourneyUITests",
    ),
}

_SWIFT_CLASS_KEYWORD_RE = re.compile(r"\bclass\s+(?!(?:func|var|let|subscript)\b)")
_SWIFT_CLASS_DECL_AT_RE = re.compile(
    r"class\s+([A-Za-z_][A-Za-z0-9_]*)\s*(?:<[^>]+>)?\s*(?::\s*([^{]+))?\{"
)
_SWIFT_TOPLEVEL_SHARED_SYMBOL_RE = re.compile(
    r"^(?:(?:@[A-Za-z_][A-Za-z0-9_]*(?:\([^)]*\))?)\s+)*"
    r"(?:(?:public|internal|open|final|indirect)\s+)*"
    r"(?:enum|struct|protocol|actor|func)\s+([A-Za-z_][A-Za-z0-9_]*)\b",
    re.MULTILINE,
)
_SWIFT_TOPLEVEL_EXTENSION_RE = re.compile(
    r"^(?:(?:@[A-Za-z_][A-Za-z0-9_]*(?:\([^)]*\))?)\s+)*"
    r"(?:(?:public|internal|open)\s+)*"
    r"extension\b",
    re.MULTILINE,
)
_SWIFT_TYPEALIAS_RE = re.compile(r"\btypealias\b")
_SWIFT_TEST_FUNC_RE = re.compile(r"\bfunc\s+test[A-Za-z0-9_]*\s*\(")
_SWIFT_TESTING_RE = re.compile(r"^\s*@(?:Test|Suite)\b", re.MULTILINE)


@dataclass(frozen=True)
class ChangedEntry:
    status: str  # A, M, D, R, C, T, U, ...
    path: str
    old_path: str | None = None

    @property
    def is_structural(self) -> bool:
        return self.status[:1] in {"A", "D", "R", "C"}

    @property
    def is_rename_or_copy(self) -> bool:
        return self.status[:1] in {"R", "C"}

    @property
    def is_plain_change(self) -> bool:
        """Added, modified or deleted in place: the only statuses the platform routing takes at face value."""
        return self.status[:1] in {"A", "M", "D"}

    @property
    def all_paths(self) -> tuple[str, ...]:
        if self.old_path:
            return (self.old_path, self.path)
        return (self.path,)


@dataclass(frozen=True)
class UITestInventory:
    all_classes: list[str]
    file_to_classes: dict[str, list[str]]
    shared_base_files: frozenset[str] = frozenset()
    complete: bool = True
    uncertainty_reasons: list[str] = field(default_factory=list)


@dataclass
class CIPlan:
    run_build_and_unit: bool
    run_project_drift: bool
    ui_test_mode: str  # "skip" | "selected" | "full"
    ui_test_classes: list[str] = field(default_factory=list)
    ui_shards: list[dict[str, object]] = field(default_factory=list)
    reasons: list[str] = field(default_factory=list)
    changed_count: int = 0
    run_rust_linux: bool = False
    run_android: bool = False

    @property
    def ui_only_testing_args(self) -> list[str]:
        if self.ui_test_mode == "full":
            return ["-only-testing:PubkyAppUITests"]
        if self.ui_test_mode == "selected":
            return [f"-only-testing:PubkyAppUITests/{cls}" for cls in self.ui_test_classes]
        return []

    def to_dict(self) -> dict[str, object]:
        return {
            "run_build_and_unit": self.run_build_and_unit,
            "run_project_drift": self.run_project_drift,
            "ui_test_mode": self.ui_test_mode,
            "ui_test_classes": self.ui_test_classes,
            "ui_only_testing_args": self.ui_only_testing_args,
            "ui_shards": self.ui_shards,
            "run_rust_linux": self.run_rust_linux,
            "run_android": self.run_android,
            "reasons": self.reasons,
            "changed_count": self.changed_count,
        }


def _strip_swift_comments_and_strings(source: str) -> str:
    """Strip Swift comments (including nested block comments) and string literals, preserving newlines."""
    out: list[str] = []
    i = 0
    n = len(source)
    while i < n:
        ch = source[i]
        nxt = source[i + 1] if i + 1 < n else ""
        # Line comment
        if ch == "/" and nxt == "/":
            i += 2
            while i < n and source[i] != "\n":
                i += 1
            continue
        # Nested block comment
        if ch == "/" and nxt == "*":
            depth = 1
            i += 2
            while i < n and depth > 0:
                if source[i] == "/" and i + 1 < n and source[i + 1] == "*":
                    depth += 1
                    i += 2
                elif source[i] == "*" and i + 1 < n and source[i + 1] == "/":
                    depth -= 1
                    i += 2
                else:
                    if source[i] == "\n":
                        out.append("\n")
                    i += 1
            out.append(" ")
            continue
        # Multiline string literal
        if source[i : i + 3] == '"""':
            i += 3
            while i < n:
                if source[i] == "\\" and i + 1 < n:
                    if source[i + 1] == "\n":
                        out.append("\n")
                    i += 2
                    continue
                if source[i : i + 3] == '"""':
                    i += 3
                    break
                if source[i] == "\n":
                    out.append("\n")
                i += 1
            out.append(" ")
            continue
        # Single-line string literal
        if ch == '"':
            i += 1
            while i < n:
                if source[i] == "\\" and i + 1 < n:
                    i += 2
                    continue
                if source[i] == '"':
                    i += 1
                    break
                if source[i] == "\n":
                    out.append("\n")
                    i += 1
                    break
                i += 1
            out.append(" ")
            continue
        out.append(ch)
        i += 1
    return "".join(out)


def _is_protocol_class_constraint(source: str, pos: int) -> bool:
    """Return True for deprecated Swift `protocol Foo: class` constraints."""
    j = pos - 1
    while j >= 0 and source[j] in " \t\r\n":
        j -= 1
    return j >= 0 and source[j] == ":"


def discover_ui_test_inventory(repo_root: Path) -> UITestInventory:
    """Scan all Swift sources under PubkyAppUITests/ for actual XCTestCase subclasses.

    Resolves inheritance transitively within PubkyAppUITests/. If Swift Testing attributes,
    typealiases, unparsed class declarations (e.g. backticked or Unicode identifiers),
    unresolved external base classes, or unmapped test methods are found, marks complete=False
    so callers fall back to running the whole PubkyAppUITests target.
    """
    ui_dir = repo_root / "PubkyAppUITests"
    if not ui_dir.is_dir():
        return UITestInventory(all_classes=[], file_to_classes={}, complete=False, uncertainty_reasons=["missing-ui-tests-dir"])

    declared: list[tuple[str, str, list[str]]] = []  # (rel_path, class_name, bases)
    cleaned_by_file: dict[str, str] = {}
    toplevel_symbols_by_file: dict[str, set[str]] = {}
    shared_helper_files: set[str] = set()
    files_with_test_funcs: set[str] = set()
    uncertainty: list[str] = []

    for swift_path in sorted(ui_dir.rglob("*.swift")):
        rel_path = swift_path.relative_to(repo_root).as_posix()
        try:
            raw = swift_path.read_text(encoding="utf-8")
        except OSError as exc:
            uncertainty.append(f"unreadable-ui-test:{rel_path}:{exc}")
            continue
        cleaned = _strip_swift_comments_and_strings(raw)
        cleaned_by_file[rel_path] = cleaned
        if _SWIFT_TESTING_RE.search(cleaned):
            uncertainty.append(f"swift-testing-in-ui-target:{rel_path}")
        if _SWIFT_TYPEALIAS_RE.search(cleaned):
            uncertainty.append(f"typealias-in-ui-tests:{rel_path}")
        if _SWIFT_TEST_FUNC_RE.search(cleaned):
            files_with_test_funcs.add(rel_path)
        if _SWIFT_TOPLEVEL_EXTENSION_RE.search(cleaned):
            shared_helper_files.add(rel_path)
        symbols = {m.group(1) for m in _SWIFT_TOPLEVEL_SHARED_SYMBOL_RE.finditer(cleaned)}
        if symbols:
            toplevel_symbols_by_file[rel_path] = symbols

        for kw_match in _SWIFT_CLASS_KEYWORD_RE.finditer(cleaned):
            if _is_protocol_class_constraint(cleaned, kw_match.start()):
                continue
            decl = _SWIFT_CLASS_DECL_AT_RE.match(cleaned, kw_match.start())
            if decl is None:
                uncertainty.append(f"unparsed-class-declaration:{rel_path}")
                continue
            cls_name = decl.group(1)
            raw_bases_group = decl.group(2) or ""
            raw_bases = raw_bases_group.split("where", 1)[0]
            bases = [b.strip().split("<", 1)[0].strip() for b in raw_bases.split(",") if b.strip()]
            declared.append((rel_path, cls_name, bases))

    xctest_bases = {"XCTestCase", "XCTest.XCTestCase"}
    discovered_set: set[str] = set()
    changed = True
    while changed:
        changed = False
        for _, cls_name, bases in declared:
            if cls_name not in discovered_set and any(base in xctest_bases or base in discovered_set for base in bases):
                discovered_set.add(cls_name)
                changed = True

    # Flag any class with an external base class that couldn't be linked to XCTestCase.
    all_declared_names = {cls_name for _, cls_name, _ in declared}
    for rel_path, cls_name, bases in declared:
        if cls_name not in discovered_set and bases:
            if any(base not in all_declared_names for base in bases):
                uncertainty.append(f"unresolved-test-base:{rel_path}:{cls_name}")

    inherited_ui_bases = {
        base
        for _, cls_name, bases in declared
        if cls_name in discovered_set
        for base in bases
        if base in discovered_set
    }
    shared_base_files: set[str] = set(shared_helper_files)
    # Any UI test file declaring a top-level internal/public helper (e.g. `enum InAppBrowser` in
    # SettingsLegalUITests.swift) referenced by another UI test file must widen to full when edited.
    for owner_path, symbols in toplevel_symbols_by_file.items():
        if owner_path in shared_base_files:
            continue
        patterns = [re.compile(rf"\b{re.escape(sym)}\b") for sym in symbols]
        for other_path, other_src in cleaned_by_file.items():
            if other_path == owner_path:
                continue
            if any(pat.search(other_src) for pat in patterns):
                shared_base_files.add(owner_path)
                break

    file_to_classes: dict[str, list[str]] = {}
    for rel_path, cls_name, _ in declared:
        if cls_name in discovered_set:
            file_to_classes.setdefault(rel_path, []).append(cls_name)
            if cls_name in inherited_ui_bases:
                shared_base_files.add(rel_path)

    for rel_path in file_to_classes:
        file_to_classes[rel_path] = sorted(dict.fromkeys(file_to_classes[rel_path]))

    # Any file defining `func test...()` without a discovered XCTestCase (e.g. an extension)
    # cannot be safely covered by per-class sharding -> fail safe to whole-target.
    for rel_path in sorted(files_with_test_funcs):
        if rel_path not in file_to_classes:
            uncertainty.append(f"unmapped-test-method:{rel_path}")

    all_classes = sorted(discovered_set)
    if not all_classes:
        uncertainty.append("no-ui-test-classes-discovered")

    return UITestInventory(
        all_classes=all_classes,
        file_to_classes=file_to_classes,
        shared_base_files=frozenset(shared_base_files),
        complete=len(uncertainty) == 0,
        uncertainty_reasons=list(dict.fromkeys(uncertainty)),
    )


def discover_ui_test_classes(repo_root: Path) -> list[str]:
    return discover_ui_test_inventory(repo_root).all_classes


def is_non_build_path(path: str) -> bool:
    if path in NON_BUILD_EXACT_FILES:
        return True
    return any(path.startswith(prefix) for prefix in NON_BUILD_PREFIXES)


def path_class(path: str) -> str:
    """Return the monorepo class of a path: non-build, ci-self, shared, android, apple or unknown."""
    if is_non_build_path(path):
        return "non-build"
    if path in CI_SELF_FILES:
        return "ci-self"
    if path.startswith(SHARED_PREFIXES):
        return "shared"
    if path in ANDROID_ONLY_EXACT_FILES or path.startswith(ANDROID_PREFIXES):
        return "android"
    if path in APPLE_ONLY_EXACT_FILES or path.startswith(APPLE_ONLY_PREFIXES):
        return "apple"
    return "unknown"


def is_android_only_for_apple(entry: ChangedEntry, path: str) -> bool:
    """An Android path the Apple jobs can ignore: one added, modified or deleted in place. A rename, a copy or any
    other status (a type change, an unmerged path) touching an Android path is not: those run everything."""
    return path_class(path) == "android" and entry.is_plain_change


def route_other_platforms(entries: list[ChangedEntry], *, event: str) -> tuple[bool, bool, list[str]]:
    """Decide run_rust_linux and run_android for a diff that is not a full run. Returns (rust, android, reasons)."""
    rust_reason: str | None = None
    android_reason: str | None = None
    any_build_path = False
    for entry in entries:
        for path in entry.all_paths:
            cls = path_class(path)
            if cls == "non-build":
                continue
            any_build_path = True
            if entry.is_rename_or_copy:
                rust_reason = rust_reason or f"rust-linux:renamed:{path}"
                android_reason = android_reason or f"android:renamed:{path}"
            elif not entry.is_plain_change:
                rust_reason = rust_reason or f"rust-linux:status-{entry.status[:1]}:{path}"
                android_reason = android_reason or f"android:status-{entry.status[:1]}:{path}"
            elif cls in {"shared", "ci-self", "unknown"}:
                rust_reason = rust_reason or f"rust-linux:{cls}:{path}"
                android_reason = android_reason or f"android:{cls}:{path}"
            elif cls == "android":
                android_reason = android_reason or f"android:{cls}:{path}"
    # A push to main runs the Linux Rust and Android jobs as a backstop unless it is docs-only. The Apple jobs keep
    # their own push rule: the whole UI suite for any Apple-relevant path, and nothing for an Android-only push.
    if event == "push" and any_build_path:
        rust_reason = rust_reason or "rust-linux:event:push-backstop"
        android_reason = android_reason or "android:event:push-backstop"
    reasons = [r for r in (rust_reason, android_reason) if r]
    return rust_reason is not None, android_reason is not None, reasons


def needs_project_drift(entry: ChangedEntry) -> str | None:
    for p in entry.all_paths:
        if p in PROJECT_DRIFT_TRIGGER_EXACT:
            return f"project-drift-file:{p}"
        if any(p.startswith(prefix) for prefix in PROJECT_DRIFT_TRIGGER_PREFIXES):
            return f"project-drift-prefix:{p}"
        if p.startswith("Packages/") and p.endswith("/Package.swift"):
            return f"project-drift-package:{p}"
        if entry.is_structural and any(p.startswith(root) for root in XCODEGEN_SOURCE_ROOTS):
            return f"project-drift-tree-change:{entry.status}:{p}"
    return None


def whole_target_ui_shard(all_classes: list[str]) -> list[dict[str, object]]:
    total_s = sum(MEASURED_UI_CLASS_SECONDS.get(cls, DEFAULT_NEW_UI_CLASS_SECONDS) for cls in all_classes)
    return [
        {
            "id": 1,
            "name": "all",
            "classes": list(all_classes),
            "only_testing": "-only-testing:PubkyAppUITests",
            "estimated_seconds": round(total_s, 1),
            "timeout_minutes": 180,
        }
    ]


def pack_ui_shards(
    classes: list[str],
    max_shards: int,
    min_shard_seconds: float = 900.0,
) -> list[dict[str, object]]:
    """Pack UI test classes into balanced shards via Longest Processing Time first (LPT).

    Avoids over-sharding small selections: each additional xcode-27 shard pays ~9-10 min of cold
    simulator boot, so selections below min_shard_seconds (default 15 min) stay on a single shard.
    """
    if not classes or max_shards <= 0:
        return []
    weighted = sorted(
        ((MEASURED_UI_CLASS_SECONDS.get(cls, DEFAULT_NEW_UI_CLASS_SECONDS), cls) for cls in classes),
        key=lambda item: (-item[0], item[1]),
    )
    total_s = sum(w for w, _ in weighted)
    if total_s <= min_shard_seconds or max_shards == 1 or len(classes) == 1:
        shard_classes = sorted(cls for _, cls in weighted)
        return [
            {
                "id": 1,
                "name": "shard-1",
                "classes": shard_classes,
                "only_testing": " ".join(f"-only-testing:PubkyAppUITests/{c}" for c in shard_classes),
                "estimated_seconds": round(total_s, 1),
                "timeout_minutes": 180 if total_s > 2400 else 75,
            }
        ]

    shard_count = min(max_shards, len(classes), max(1, int(total_s // min_shard_seconds) + 1))
    bins: list[tuple[float, list[str]]] = [(0.0, []) for _ in range(shard_count)]
    for duration, cls in weighted:
        bins.sort(key=lambda b: (b[0], len(b[1])))
        cur_time, cur_list = bins[0]
        cur_list.append(cls)
        bins[0] = (cur_time + duration, cur_list)

    # Stable deterministic order: heaviest shard first.
    bins.sort(key=lambda b: (-b[0], b[1]))
    result: list[dict[str, object]] = []
    for idx, (est_s, shard_classes) in enumerate(bins, start=1):
        ordered = sorted(shard_classes)
        result.append(
            {
                "id": idx,
                "name": f"shard-{idx}",
                "classes": ordered,
                "only_testing": " ".join(f"-only-testing:PubkyAppUITests/{c}" for c in ordered),
                "estimated_seconds": round(est_s, 1),
                "timeout_minutes": 180 if est_s > 2400 else 75,
            }
        )
    return result


def parse_name_status(raw: str) -> list[ChangedEntry]:
    entries: list[ChangedEntry] = []
    for line in raw.splitlines():
        line = line.strip()
        if not line:
            continue
        parts = line.split("\t")
        if len(parts) == 2:
            entries.append(ChangedEntry(status=parts[0], path=parts[1]))
        elif len(parts) >= 3 and parts[0][:1] in {"R", "C"}:
            entries.append(ChangedEntry(status=parts[0], old_path=parts[1], path=parts[2]))
        else:
            raise ValueError(f"Unparseable git diff --name-status line: {line!r}")
    return entries


def git_diff_entries(
    repo_root: Path,
    base: str,
    head: str = "HEAD",
    *,
    include_working_tree: bool = False,
) -> list[ChangedEntry]:
    if not base or base == ZERO_SHA:
        raise RuntimeError(f"Invalid or zero base ref: {base!r}")

    diff_range = [base] if include_working_tree else [f"{base}..{head}"]
    proc = subprocess.run(
        ["git", "-C", str(repo_root), "diff", "--name-status", "-M", *diff_range],
        capture_output=True,
        text=True,
        check=False,
    )
    if proc.returncode != 0:
        raise RuntimeError(f"git diff failed ({proc.returncode}): {proc.stderr.strip()}")
    entries = parse_name_status(proc.stdout)

    if include_working_tree:
        untracked = subprocess.run(
            ["git", "-C", str(repo_root), "ls-files", "--others", "--exclude-standard"],
            capture_output=True,
            text=True,
            check=False,
        )
        if untracked.returncode != 0:
            raise RuntimeError(f"git ls-files failed ({untracked.returncode}): {untracked.stderr.strip()}")
        seen = {e.path for e in entries}
        for line in untracked.stdout.splitlines():
            path = line.strip()
            if path and path not in seen:
                entries.append(ChangedEntry(status="A", path=path))
                seen.add(path)

    return entries


def _normalize_inventory(ui_inventory: UITestInventory | list[str]) -> UITestInventory:
    if isinstance(ui_inventory, UITestInventory):
        return ui_inventory
    file_to_classes = {f"PubkyAppUITests/{cls}.swift": [cls] for cls in ui_inventory}
    return UITestInventory(all_classes=list(ui_inventory), file_to_classes=file_to_classes, complete=True)


def plan_from_entries(
    entries: list[ChangedEntry] | None,
    ui_inventory: UITestInventory | list[str],
    *,
    event: str = "pull_request",
    force_full: bool = False,
    ui_shards: int = 3,
    fallback_reason: str | None = None,
) -> CIPlan:
    plan = _plan_apple_jobs(
        entries,
        ui_inventory,
        event=event,
        force_full=force_full,
        ui_shards=ui_shards,
        fallback_reason=fallback_reason,
    )
    full_run = force_full or event in {"workflow_dispatch", "schedule"} or bool(fallback_reason) or not entries
    if full_run:
        plan.run_rust_linux = True
        plan.run_android = True
        platform_reasons = ["rust-linux:full-run", "android:full-run"]
    else:
        assert entries is not None
        plan.run_rust_linux, plan.run_android, platform_reasons = route_other_platforms(entries, event=event)
    plan.reasons = list(dict.fromkeys(platform_reasons + plan.reasons))
    return plan


def _plan_apple_jobs(
    entries: list[ChangedEntry] | None,
    ui_inventory: UITestInventory | list[str],
    *,
    event: str = "pull_request",
    force_full: bool = False,
    ui_shards: int = 3,
    fallback_reason: str | None = None,
) -> CIPlan:
    """Plan the Apple jobs (build-and-unit-test, project-drift, UI tests). Android-only paths do not reach them."""
    inventory = _normalize_inventory(ui_inventory)
    all_ui_classes = inventory.all_classes
    all_ui_set = set(all_ui_classes)

    def full_ui_shards() -> list[dict[str, object]]:
        if not inventory.complete:
            return whole_target_ui_shard(all_ui_classes)
        return pack_ui_shards(all_ui_classes, ui_shards)

    def full_plan(reason: str, count: int = 0) -> CIPlan:
        reasons = [reason] + (inventory.uncertainty_reasons if not inventory.complete else [])
        return CIPlan(
            run_build_and_unit=True,
            run_project_drift=True,
            ui_test_mode="full",
            ui_test_classes=list(all_ui_classes),
            ui_shards=full_ui_shards(),
            reasons=list(dict.fromkeys(reasons)),
            changed_count=count,
        )

    if force_full:
        return full_plan("forced-full", len(entries) if entries else 0)
    if event in {"workflow_dispatch", "schedule"}:
        return full_plan(f"event:{event}", len(entries) if entries else 0)
    if fallback_reason:
        return full_plan(fallback_reason, 0)
    if not entries:
        return full_plan("uncertain-empty-diff", 0)

    reasons: list[str] = []
    run_build = False
    run_drift = False
    android_paths = False

    for entry in entries:
        if any(is_android_only_for_apple(entry, p) for p in entry.all_paths):
            android_paths = True
        if not all(is_non_build_path(p) or is_android_only_for_apple(entry, p) for p in entry.all_paths):
            run_build = True
        drift_reason = needs_project_drift(entry)
        if drift_reason:
            run_drift = True
            if drift_reason not in reasons:
                reasons.append(drift_reason)

    if not run_build:
        return CIPlan(
            run_build_and_unit=False,
            run_project_drift=run_drift,
            ui_test_mode="skip",
            ui_test_classes=[],
            ui_shards=[],
            reasons=(["apple-skipped:android-or-non-build-only"] if android_paths else ["docs-or-non-build-only"]) + reasons,
            changed_count=len(entries),
        )

    if not run_drift:
        reasons.append("project-drift-skipped:no-project-or-tree-changes")

    # On pushes to main, run the full UI test suite as a backstop so a scoped PR landing never
    # skips the same journey twice.
    if event == "push":
        push_reasons = list(dict.fromkeys(reasons + ["event:push-full-ui-backstop"] + inventory.uncertainty_reasons))
        return CIPlan(
            run_build_and_unit=True,
            run_project_drift=run_drift,
            ui_test_mode="full",
            ui_test_classes=list(all_ui_classes),
            ui_shards=full_ui_shards(),
            reasons=push_reasons,
            changed_count=len(entries),
        )

    # Determine UI test selection conservatively.
    selected_ui: set[str] = set()
    ui_full_reasons: list[str] = []
    if not inventory.complete:
        ui_full_reasons.extend(inventory.uncertainty_reasons)

    for entry in entries:
        # Check deletions and renames across BOTH old_path and path BEFORE any skip rule so
        # moving a file out of PubkyApp/ or PubkyAppUITests/ into docs/ or PubkyAppTests/ never skips UI.
        if entry.status[:1] in {"D", "R"}:
            for p in entry.all_paths:
                if p.startswith("PubkyApp/") or p.startswith("PubkyAppUITests/"):
                    ui_full_reasons.append(f"deleted-or-renamed:{entry.status}:{p}")
            if any(p.startswith("PubkyApp/") or p.startswith("PubkyAppUITests/") for p in entry.all_paths):
                continue

        # Classify every path on the entry (source and destination for renames/copies).
        for path in entry.all_paths:
            if is_non_build_path(path) or is_android_only_for_apple(entry, path):
                continue
            if path.startswith("PubkyAppTests/") or path.startswith("PubkyAppLiveTests/"):
                reasons.append(f"unit-or-live-test-only:{path}")
                continue
            if path == "scripts/test-changed.sh":
                continue

            # Direct UI test file edit: select every XCTestCase class declared in that file,
            # unless it defines a shared base class inherited by other UI tests.
            if path.startswith("PubkyAppUITests/"):
                if path in inventory.shared_base_files:
                    ui_full_reasons.append(f"ui-test-shared-base:{path}")
                    continue
                classes_in_file = inventory.file_to_classes.get(path, [])
                if classes_in_file:
                    selected_ui.update(classes_in_file)
                    reasons.append(f"changed-ui-test:{','.join(classes_in_file)}")
                else:
                    # Shared UI test helper (e.g. FeedScrolling.swift) or unrecognized file -> full.
                    ui_full_reasons.append(f"ui-test-helper-or-unknown:{path}")
                continue

            # Exact feature file owner.
            if path in FEATURE_FILE_UI_OWNERS:
                owners = FEATURE_FILE_UI_OWNERS[path]
                selected_ui.update(owners)
                reasons.append(f"feature-file-owner:{path}")
                continue

            # Scoped feature directory owner.
            matched_prefix = False
            for prefix, owners in FEATURE_PREFIX_UI_OWNERS:
                if path.startswith(prefix):
                    selected_ui.update(owners)
                    reasons.append(f"feature-prefix-owner:{prefix}")
                    matched_prefix = True
                    break
            if matched_prefix:
                continue

            # Anything else (shared App/Model/Nexus/Debug/DesignSystem/Views/rust/Packages/CI) -> full.
            ui_full_reasons.append(f"shared-or-unmapped:{path}")

    # Validate that every selected class actually exists on disk; otherwise fail safe to full.
    if not ui_full_reasons and selected_ui:
        missing = sorted(selected_ui - all_ui_set)
        if missing:
            ui_full_reasons.append(f"missing-ui-test-owner:{','.join(missing)}")

    # Deduplicate reasons while preserving order.
    dedup_reasons = list(dict.fromkeys(reasons + ui_full_reasons))

    if ui_full_reasons:
        return CIPlan(
            run_build_and_unit=True,
            run_project_drift=run_drift,
            ui_test_mode="full",
            ui_test_classes=list(all_ui_classes),
            ui_shards=full_ui_shards(),
            reasons=dedup_reasons,
            changed_count=len(entries),
        )

    if not selected_ui:
        return CIPlan(
            run_build_and_unit=True,
            run_project_drift=run_drift,
            ui_test_mode="skip",
            ui_test_classes=[],
            ui_shards=[],
            reasons=dedup_reasons or ["no-ui-affecting-changes"],
            changed_count=len(entries),
        )

    ordered_selected = sorted(selected_ui)
    return CIPlan(
        run_build_and_unit=True,
        run_project_drift=run_drift,
        ui_test_mode="selected",
        ui_test_classes=ordered_selected,
        ui_shards=pack_ui_shards(ordered_selected, ui_shards),
        reasons=dedup_reasons,
        changed_count=len(entries),
    )


def _sanitize_github_output_value(value: str) -> str:
    """Ensure GITHUB_OUTPUT values stay single-line so multiline errors or filenames never break preflight."""
    return " ".join(value.replace("\r\n", "\n").replace("\r", "\n").splitlines()).strip()


def write_github_output(plan: CIPlan, output_path: Path) -> None:
    lines = [
        f"run_build_and_unit={'true' if plan.run_build_and_unit else 'false'}",
        f"run_project_drift={'true' if plan.run_project_drift else 'false'}",
        f"run_rust_linux={'true' if plan.run_rust_linux else 'false'}",
        f"run_android={'true' if plan.run_android else 'false'}",
        f"ui_test_mode={_sanitize_github_output_value(plan.ui_test_mode)}",
        f"ui_test_count={len(plan.ui_test_classes)}",
        f"ui_only_testing={_sanitize_github_output_value(' '.join(plan.ui_only_testing_args))}",
        f"ui_shards_json={json.dumps(plan.ui_shards, separators=(',', ':'))}",
        f"changed_count={plan.changed_count}",
        f"reasons={_sanitize_github_output_value('; '.join(plan.reasons[:12]))}",
    ]
    with output_path.open("a", encoding="utf-8") as handle:
        handle.write("\n".join(lines) + "\n")


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Deterministic CI diff planner for pubky-native.")
    parser.add_argument("--repo-root", type=Path, default=Path(__file__).resolve().parent.parent)
    parser.add_argument("--base", default="", help="Base Git revision (e.g. PR base SHA or push before SHA).")
    parser.add_argument("--head", default="HEAD", help="Head Git revision (default: HEAD).")
    parser.add_argument(
        "--include-working-tree",
        action="store_true",
        help="Diff base against the working tree (committed + staged + unstaged + untracked files).",
    )
    parser.add_argument("--event", default=os.environ.get("GITHUB_EVENT_NAME", "pull_request"))
    parser.add_argument("--force-full", action="store_true")
    parser.add_argument("--ui-shards", type=int, default=3)
    parser.add_argument("--status-file", type=Path, help="Read git diff --name-status lines from file instead of git.")
    parser.add_argument("--github-output", type=Path, help="Append step outputs to this file.")
    parser.add_argument("--json", action="store_true", help="Print plan as JSON.")
    args = parser.parse_args(argv)

    force_full = args.force_full or os.environ.get("PUBKY_CI_FORCE_FULL", "").lower() == "true"
    ui_inventory = discover_ui_test_inventory(args.repo_root)

    entries: list[ChangedEntry] | None = None
    fallback_reason: str | None = None

    if args.status_file is not None:
        try:
            entries = parse_name_status(args.status_file.read_text(encoding="utf-8"))
        except Exception as exc:  # noqa: BLE001
            fallback_reason = f"uncertain-status-file:{exc}"
    elif not force_full and args.event not in {"workflow_dispatch", "schedule"}:
        try:
            entries = git_diff_entries(
                args.repo_root,
                args.base,
                args.head,
                include_working_tree=args.include_working_tree,
            )
        except Exception as exc:  # noqa: BLE001
            fallback_reason = f"uncertain-git-diff:{exc}"

    plan = plan_from_entries(
        entries,
        ui_inventory,
        event=args.event,
        force_full=force_full,
        ui_shards=args.ui_shards,
        fallback_reason=fallback_reason,
    )

    if args.github_output is not None:
        write_github_output(plan, args.github_output)

    if args.json:
        print(json.dumps(plan.to_dict(), indent=2))
    else:
        print(f"Changed files      : {plan.changed_count}")
        print(f"build-and-unit-test: {plan.run_build_and_unit}")
        print(f"project-drift      : {plan.run_project_drift}")
        print(f"rust-linux         : {plan.run_rust_linux}")
        print(f"android-build      : {plan.run_android}")
        print(f"ui-test mode       : {plan.ui_test_mode} ({len(plan.ui_test_classes)} classes, {len(plan.ui_shards)} shard(s))")
        if plan.ui_test_mode == "selected":
            print(f"ui-test classes    : {', '.join(plan.ui_test_classes)}")
        print(f"reasons            : {', '.join(plan.reasons[:10])}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
