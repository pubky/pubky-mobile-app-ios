#!/usr/bin/env python3
"""Find, clone and read the repositories this one is developed alongside (see workspace.toml).

    scripts/workspace.py doctor                 what is checked out where, and which checks this machine can run
    scripts/workspace.py clone web [--path DIR] clone a missing repository and remember where it is
    scripts/workspace.py link web DIR           remember an existing checkout
    scripts/workspace.py show web PATH          print a file as it was at the parity baseline
    scripts/workspace.py editor                 write a multi-root pubky-native.code-workspace (git-ignored)

Nothing here fetches or changes another checkout unless the command says so: `clone` clones, `doctor --fetch`
fetches. Where a checkout lives is read from workspace.local.toml in this checkout, then from the same file in the
main checkout when this one is a Git worktree, then from a sibling directory named after the repository.
"""

from __future__ import annotations

import argparse
import json
import shutil
import subprocess
import sys
from dataclasses import dataclass
from pathlib import Path

MANIFEST = "workspace.toml"
LOCAL = "workspace.local.toml"
PARITY_DOC = "docs/feature-parity.md"
EDITOR_FILE = "pubky-native.code-workspace"


class WorkspaceError(Exception):
    """A problem the user can fix; printed without a traceback."""


@dataclass(frozen=True)
class Repository:
    name: str
    url: str
    default_branch: str
    role: str
    parity_baseline: str | None

    @property
    def directory_name(self) -> str:
        """The directory `git clone` would create: the last URL segment without `.git`."""
        tail = self.url.rstrip("/").rsplit("/", 1)[-1]
        return tail[:-4] if tail.endswith(".git") else tail


def parse_tables(text: str, source: str) -> dict[str, dict[str, str]]:
    """Parse the TOML subset workspace files use: `[a.b]` tables of `key = "string"` pairs and comments.

    Python gained a TOML reader in 3.11 and the Python that ships with Xcode is older, so the subset is read here.
    """
    tables: dict[str, dict[str, str]] = {}
    current: dict[str, str] | None = None
    for number, raw in enumerate(text.splitlines(), start=1):
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        if line.startswith("[") and line.endswith("]"):
            current = tables.setdefault(line[1:-1].strip(), {})
            continue
        key, separator, value = line.partition("=")
        value = value.strip()
        if not separator or current is None or len(value) < 2 or value[0] != '"' or value[-1] != '"':
            raise WorkspaceError(f"{source}:{number}: expected [table] or key = \"value\", found: {raw.strip()}")
        try:
            current[key.strip()] = json.loads(value)
        except json.JSONDecodeError as error:
            raise WorkspaceError(f"{source}:{number}: {error.msg}") from error
    return tables


def load_manifest(root: Path) -> dict[str, Repository]:
    path = root / MANIFEST
    if not path.is_file():
        raise WorkspaceError(f"{MANIFEST} not found in {root}")
    repositories: dict[str, Repository] = {}
    for table, values in parse_tables(path.read_text(encoding="utf-8"), MANIFEST).items():
        if not table.startswith("repositories."):
            continue
        name = table.split(".", 1)[1]
        missing = [key for key in ("url", "default_branch", "role") if not values.get(key)]
        if missing:
            raise WorkspaceError(f"{MANIFEST}: [{table}] is missing {', '.join(missing)}")
        repositories[name] = Repository(
            name=name,
            url=values["url"],
            default_branch=values["default_branch"],
            role=values["role"],
            parity_baseline=values.get("parity_baseline") or None,
        )
    return repositories


def git(directory: Path, *arguments: str) -> subprocess.CompletedProcess[str]:
    return subprocess.run(["git", "-C", str(directory), *arguments], capture_output=True, text=True, check=False)


def main_checkout(root: Path) -> Path | None:
    """The main checkout when `root` is a linked Git worktree, else None."""
    result = git(root, "rev-parse", "--path-format=absolute", "--git-common-dir")
    if result.returncode != 0:
        return None
    common = Path(result.stdout.strip())
    candidate = common.parent
    return candidate if common.name == ".git" and candidate.resolve() != root.resolve() else None


def local_paths(root: Path) -> dict[str, Path]:
    """Checkout paths from workspace.local.toml; this checkout's file wins over the main checkout's."""
    paths: dict[str, Path] = {}
    for base in (main_checkout(root), root):
        if base is None or not (base / LOCAL).is_file():
            continue
        for table, values in parse_tables((base / LOCAL).read_text(encoding="utf-8"), str(base / LOCAL)).items():
            if table.startswith("repositories.") and values.get("path"):
                path = Path(values["path"]).expanduser()
                paths[table.split(".", 1)[1]] = path if path.is_absolute() else (base / path)
    return paths


def locate(root: Path, repository: Repository) -> tuple[Path, str]:
    """Where the repository is expected, and how that was decided ("local file" or "sibling directory")."""
    configured = local_paths(root).get(repository.name)
    if configured is not None:
        return configured, "local file"
    base = main_checkout(root) or root
    return base.parent / repository.directory_name, "sibling directory"


def same_remote(a: str, b: str) -> bool:
    def normal(url: str) -> str:
        url = url.strip().lower().removesuffix("/").removesuffix(".git")
        for prefix in ("https://", "http://", "ssh://git@", "git@"):
            if url.startswith(prefix):
                url = url[len(prefix) :]
        return url.replace(":", "/")

    return normal(a) == normal(b)


def is_checkout_of(path: Path, repository: Repository) -> bool:
    if not path.is_dir():
        return False
    remotes = git(path, "remote", "-v")
    return remotes.returncode == 0 and any(
        same_remote(parts[1], repository.url) for parts in (line.split() for line in remotes.stdout.splitlines()) if len(parts) > 1
    )


def remember(root: Path, name: str, path: Path) -> None:
    """Record a checkout path in this checkout's workspace.local.toml, keeping the other entries."""
    entries: dict[str, str] = {}
    local = root / LOCAL
    if local.is_file():
        for table, values in parse_tables(local.read_text(encoding="utf-8"), LOCAL).items():
            if table.startswith("repositories.") and values.get("path"):
                entries[table.split(".", 1)[1]] = values["path"]
    entries[name] = str(path.resolve())
    lines = ["# Where this machine keeps the repositories named in workspace.toml. Git-ignored; edit freely.", ""]
    for key in sorted(entries):
        lines += [f"[repositories.{key}]", f"path = {json.dumps(entries[key])}", ""]
    local.write_text("\n".join(lines), encoding="utf-8")


def baseline_in_parity_doc(root: Path, repository: Repository) -> bool | None:
    """Whether docs/feature-parity.md cites the repository's parity baseline; None when there is nothing to compare."""
    document = root / PARITY_DOC
    if repository.parity_baseline is None or not document.is_file():
        return None
    return repository.parity_baseline in document.read_text(encoding="utf-8")


def machine_checks() -> list[tuple[str, bool, str]]:
    """Which of this repository's checks the machine can run: (check, available, why)."""
    xcode = shutil.which("xcodebuild") is not None
    cargo = shutil.which("cargo") is not None
    java = shutil.which("java") is not None
    return [
        ("iOS build, unit and UI tests", xcode, "xcodebuild found" if xcode else "needs a Mac with Xcode"),
        ("Rust crate tests", cargo, "cargo found" if cargo else "needs Rust (rustup)"),
        ("Android build and JVM tests", java, "java found" if java else "needs a JDK and the Android SDK"),
        (
            "Android emulator",
            Path("/dev/kvm").exists() or sys.platform == "darwin",
            "hardware acceleration available" if Path("/dev/kvm").exists() or sys.platform == "darwin" else "no /dev/kvm on this machine",
        ),
    ]


def command_doctor(root: Path, repositories: dict[str, Repository], fetch: bool) -> int:
    problems = 0
    for repository in repositories.values():
        path, how = locate(root, repository)
        print(f"{repository.name}: {repository.url}")
        print(f"  role: {repository.role}")
        if not is_checkout_of(path, repository):
            print(f"  checkout: not found at {path} ({how}). Run: scripts/workspace.py clone {repository.name}")
            problems += 1
        else:
            print(f"  checkout: {path} ({how})")
            if fetch:
                fetched = git(path, "fetch", "--quiet", "origin")
                print("  fetch: done" if fetched.returncode == 0 else f"  fetch: failed: {fetched.stderr.strip()}")
            head = git(path, "rev-parse", "--short", "HEAD").stdout.strip()
            branch = git(path, "rev-parse", "--abbrev-ref", "HEAD").stdout.strip()
            print(f"  checked out: {branch} at {head} (not changed by this script)")
            if repository.parity_baseline:
                baseline = repository.parity_baseline
                if git(path, "cat-file", "-e", f"{baseline}^{{commit}}").returncode != 0:
                    print(f"  parity baseline: {baseline[:12]} is not in this checkout. Run: scripts/workspace.py doctor --fetch")
                    problems += 1
                else:
                    ahead = git(path, "rev-list", "--count", f"{baseline}..origin/{repository.default_branch}")
                    moved = ahead.stdout.strip() if ahead.returncode == 0 else "unknown"
                    print(
                        f"  parity baseline: {baseline[:12]}; origin/{repository.default_branch} is {moved} commits "
                        "ahead as last fetched"
                    )
        cited = baseline_in_parity_doc(root, repository)
        if cited is False:
            print(f"  {PARITY_DOC} does not cite the baseline in {MANIFEST}: update them together.")
            problems += 1
    print("This machine:")
    for check, available, why in machine_checks():
        print(f"  {'can run' if available else 'cannot run'}: {check} ({why})")
    return 1 if problems else 0


def require(repositories: dict[str, Repository], name: str) -> Repository:
    if name not in repositories:
        raise WorkspaceError(f"{MANIFEST} has no repository named {name!r}; it has: {', '.join(sorted(repositories))}")
    return repositories[name]


def command_clone(root: Path, repository: Repository, destination: str | None) -> int:
    path = Path(destination).expanduser() if destination else locate(root, repository)[0]
    if is_checkout_of(path, repository):
        print(f"{repository.name} is already at {path}")
    elif path.exists():
        raise WorkspaceError(f"{path} exists and is not a checkout of {repository.url}")
    else:
        cloned = subprocess.run(["git", "clone", "--branch", repository.default_branch, repository.url, str(path)], check=False)
        if cloned.returncode != 0:
            raise WorkspaceError(f"git clone failed with status {cloned.returncode}")
    remember(root, repository.name, path)
    print(f"Recorded in {LOCAL}: {repository.name} -> {path.resolve()}")
    return 0


def command_link(root: Path, repository: Repository, directory: str) -> int:
    path = Path(directory).expanduser()
    if not is_checkout_of(path, repository):
        raise WorkspaceError(f"{path} is not a checkout of {repository.url}")
    remember(root, repository.name, path)
    print(f"Recorded in {LOCAL}: {repository.name} -> {path.resolve()}")
    return 0


def command_show(root: Path, repository: Repository, file_path: str) -> int:
    if repository.parity_baseline is None:
        raise WorkspaceError(f"{repository.name} has no parity_baseline in {MANIFEST}")
    path, _ = locate(root, repository)
    if not is_checkout_of(path, repository):
        raise WorkspaceError(f"{repository.name} is not checked out. Run: scripts/workspace.py clone {repository.name}")
    shown = git(path, "show", f"{repository.parity_baseline}:{file_path}")
    if shown.returncode != 0:
        raise WorkspaceError(shown.stderr.strip() or f"could not read {file_path} at {repository.parity_baseline[:12]}")
    sys.stdout.write(shown.stdout)
    return 0


def command_editor(root: Path, repositories: dict[str, Repository]) -> int:
    folders = [{"name": "pubky-native", "path": "."}]
    for repository in repositories.values():
        path, _ = locate(root, repository)
        if is_checkout_of(path, repository):
            folders.append({"name": repository.directory_name, "path": str(path.resolve())})
        else:
            print(f"Skipped {repository.name}: not checked out.")
    (root / EDITOR_FILE).write_text(json.dumps({"folders": folders}, indent=2) + "\n", encoding="utf-8")
    print(f"Wrote {EDITOR_FILE} with {len(folders)} folders.")
    return 0


def main(arguments: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Find, clone and read the repositories pubky-native is developed alongside.")
    parser.add_argument("--root", type=Path, default=Path(__file__).resolve().parent.parent, help=argparse.SUPPRESS)
    commands = parser.add_subparsers(dest="command", required=True)
    doctor = commands.add_parser("doctor", help="what is checked out where, and what this machine can run")
    doctor.add_argument("--fetch", action="store_true", help="fetch each checkout's origin first")
    clone = commands.add_parser("clone", help="clone a missing repository and remember where it is")
    clone.add_argument("name")
    clone.add_argument("--path", help="where to clone; default: beside this repository")
    link = commands.add_parser("link", help="remember an existing checkout")
    link.add_argument("name")
    link.add_argument("directory")
    show = commands.add_parser("show", help="print a file as it was at the parity baseline")
    show.add_argument("name")
    show.add_argument("path")
    commands.add_parser("editor", help=f"write {EDITOR_FILE}")
    options = parser.parse_args(arguments)
    try:
        repositories = load_manifest(options.root)
        if options.command == "doctor":
            return command_doctor(options.root, repositories, options.fetch)
        if options.command == "editor":
            return command_editor(options.root, repositories)
        repository = require(repositories, options.name)
        if options.command == "clone":
            return command_clone(options.root, repository, options.path)
        if options.command == "link":
            return command_link(options.root, repository, options.directory)
        return command_show(options.root, repository, options.path)
    except WorkspaceError as error:
        print(f"workspace: {error}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())
