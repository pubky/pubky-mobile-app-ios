#!/usr/bin/env python3
"""Writes the Android app's third-party licence notices from pinned inputs. A second run changes nothing.

Output: android/app/src/main/assets/licenses/generated/, which holds notices.json (who has which licence) and the texts it names. The app's
Acknowledgements read it (app.pubky.acknowledgements), and LicenceNoticesTest checks it against what the app ships.

Inputs:
  - The modules of :app's release runtime classpath (Gradle's :app:writeShippedModules), their POMs and artifacts from Gradle's cache.
  - The Rust crates of the Android targets (rust/pubky-app-specs-ffi/Cargo.lock), read by cargo-about with scripts/licences/about.toml and
    about.hbs, the iPhone's, of which only the targets are replaced, in a copy.
  - Inter Tight and Lucide, and what components.toml says by hand.

Anything without a known licence, any licence file or native library nobody has looked at, any licence text with a placeholder for its
copyright line and any MPL component without the address of its source stops the run.

Requirements: Python 3.11, the Android setup of android/AGENTS.md with the Rust library built, cargo and
`cargo install --locked cargo-about --version 0.9.2 --features cli`. The network, for what is not in Gradle's and Cargo's caches.

Usage: android/licences/generate.py [--modules FILE]   # FILE: the list from an earlier :app:writeShippedModules, to not run Gradle here
"""

import argparse
import hashlib
import io
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import tomllib
import zipfile
from pathlib import Path
from xml.etree import ElementTree

HERE = Path(__file__).resolve().parent
ANDROID = HERE.parent
REPO = ANDROID.parent
LICENSES = ANDROID / "app/src/main/assets/licenses"
OUT = LICENSES / "generated"
CRATE = REPO / "rust/pubky-app-specs-ffi"
ABOUT = REPO / "scripts/licences/about.toml"
TARGETS = 'targets = ["aarch64-linux-android", "x86_64-linux-android"]'
ABOUT_VERSION = "0.9.2"
APACHE = "Apache-2.0.txt"
RULE = "\n----------------------------------------\n\n"
LICENCE_FILE = re.compile(r"(^|[^a-z])(licen[cs]es?|notices?|copying|copyright|unlicense|al2\.0|a?l?gpl[\d.]*)([^a-z]|$)", re.IGNORECASE)
# In the bare licence texts of SPDX. The Apache licence's own "[yyyy] [name of copyright owner]" is part of it.
PLACEHOLDER = re.compile(r"(?i)copyright.*(<(year|owner|copyright holders?|name[^>@]*)>|\[(year|fullname)\])")
POM = "{http://maven.apache.org/POM/4.0.0}"


def fail(message: str):
    sys.exit(f"generate.py: {message}")


def words(text: str) -> str:
    """The text without its layout, to compare two copies."""
    return re.sub(r"\W+", " ", text.replace("https:", "http:")).strip().lower()


class Notices:
    def __init__(self, config: dict):
        self.accepted = set(tomllib.loads(ABOUT.read_text())["accepted"]) | set(config["accept"])
        whole = words((HERE / "texts" / APACHE).read_text())
        end = "end of terms and conditions"
        self.apache = {whole, whole[: whole.index(end) + len(end)]}
        self.entries: list[dict] = []
        self.texts: dict[str, str] = {}

    def is_apache(self, text: str) -> bool:
        """Whether [text] is the Apache licence and nothing else, with its appendix or, as in AndroidX's artifacts, without."""
        return words(text) in self.apache

    def accept(self, licence: str, whose: str) -> str:
        if licence not in self.accepted:
            fail(f"{whose}: {licence} is not an accepted licence ({ABOUT.relative_to(REPO)}, components.toml)")
        return licence

    def text(self, name: str, content: str) -> str:
        """Keeps [content] as the file [name], in one form whatever the source's line ends are."""
        content = "\n".join(line.rstrip() for line in content.replace("\r\n", "\n").split("\n")).strip("\n") + "\n"
        if self.texts.setdefault(name, content) != content:
            fail(f"two texts want the name {name}")
        return f"generated/{name}"

    def by_hand(self, name: str) -> str:
        return self.text(name, (HERE / "texts" / name).read_text())

    def with_source(self, licence: str, name: str, address: str | None, whose: str):
        """Fails for the MPL unless the text [name] says at [address] where the source is, as its section 3.2 asks."""
        if licence == "MPL-2.0" and (not address or address not in self.texts[name]):
            fail(f"{whose}: the MPL asks for the address of its source; put it in components.toml and in the text")

    def add(self, title: str, licences: list[str], texts: list[str], modules=(), crates=()):
        entry = {"title": title, "licences": list(dict.fromkeys(licences)), "texts": list(dict.fromkeys(texts))}
        if modules:
            entry["modules"] = sorted(modules)
        if crates:
            entry["crates"] = sorted(crates)
        self.entries.append(entry)

    def write(self, **checked):
        titles = [entry["title"] for entry in self.entries]
        if len(set(titles)) != len(titles):
            fail("two entries have the same title")
        for name, content in self.texts.items():
            if left := PLACEHOLDER.search(content):
                fail(f"{name} has the placeholder '{left[0]}' where a copyright line belongs")
        self.entries.sort(key=lambda entry: entry["title"].lower())
        shutil.rmtree(OUT, ignore_errors=True)
        OUT.mkdir(parents=True)
        for name, content in self.texts.items():
            (OUT / name).write_text(content)
        index = {"comment": "Generated by android/licences/generate.py; edit components.toml there, not this file.", **checked, "entries": self.entries}
        (OUT / "notices.json").write_text(json.dumps(index, indent=1, ensure_ascii=False) + "\n")


def pinned(kind: str, name: str, version: str, config: dict):
    if config["version"] != version:
        fail(f"{kind} {name} is {version}, but components.toml was checked against {config['version']}: read its notices again")


# --- Gradle modules ---------------------------------------------------------------------------------------------------------------------


def shipped_modules(path: str | None) -> list[str]:
    if path is None:
        subprocess.run(["./gradlew", "--quiet", ":app:writeShippedModules"], cwd=ANDROID, check=True)
        path = ANDROID / "app/build/shipped-modules.txt"
    return Path(path).read_text().split()


def files_of(group: str, name: str, version: str, suffixes: tuple[str, ...]) -> list[Path]:
    """The module's files, from Gradle's cache or, for rustls-platform-verifier, where build-android-rust.sh puts it."""
    home = Path(os.environ.get("GRADLE_USER_HOME", Path.home() / ".gradle"))
    cached = home / "caches/modules-2/files-2.1" / group / name / version
    staged = ANDROID / "rust-adapter/generated/maven" / group.replace(".", "/") / name / version
    found = [file for file in [*cached.glob("*/*"), *staged.glob("*")] if file.name.endswith(suffixes)]
    return sorted(file for file in found if not file.name.endswith(("-sources.jar", "-javadoc.jar")))


def pom_licences(group: str, name: str, version: str) -> list[str]:
    """The names in the POM's licences, or in its closest parent's that has any."""
    poms = files_of(group, name, version, (".pom",))
    if not poms:
        fail(f"no POM of {group}:{name}:{version} in Gradle's cache")
    pom = ElementTree.parse(poms[0]).getroot()
    names = [licence.findtext(f"{POM}name", "").strip() for licence in pom.iterfind(f"{POM}licenses/{POM}license")]
    parent = pom.find(f"{POM}parent")
    if names or parent is None:
        return names
    return pom_licences(*(parent.findtext(f"{POM}{field}", "").strip() for field in ("groupId", "artifactId", "version")))


def contents(archive: zipfile.ZipFile):
    """The files of an artifact and of the JARs in it that reach the app: not lint's checks nor the layout inspector's."""
    for name in archive.namelist():
        if name.endswith(".jar"):
            if name not in ("lint.jar", "inspector.jar"):
                yield from contents(zipfile.ZipFile(io.BytesIO(archive.read(name))))
        elif not name.endswith((".class", "/")):
            yield name, archive


def add_modules(notices: Notices, config: dict, modules: list[str]):
    groups: dict[tuple[str, str], dict] = {}
    unused = set(config["modules"])
    for module in modules:
        group, name, version = module.split(":")
        by_hand = config["modules"].get(f"{group}:{name}", {})
        if by_hand:
            unused.discard(f"{group}:{name}")
            pinned("module", f"{group}:{name}", version, by_hand)

        offered = []
        for pom_name in pom_licences(group, name, version):
            if pom_name not in config["pom"]:
                fail(f"{module}: its POM names the licence '{pom_name}', which components.toml does not know")
            offered.append(config["pom"][pom_name])
        licence = by_hand.get("licence") or (offered[0] if len(offered) == 1 else None)
        if licence is None:
            fail(f"{module}: its POM names {offered or 'no licence'}; say which one holds in components.toml")
        if offered and licence not in offered:
            fail(f"{module}: components.toml says {licence}, its POM {offered}")
        if notices.accept(licence, module) != "Apache-2.0":
            fail(f"{module}: {licence} needs the text with its copyright line, which this script finds for Apache-2.0 only")

        entry = groups.setdefault((group, licence), {"modules": [], "licences": [licence], "texts": [], "after": [notices.by_hand(APACHE)]})
        entry["modules"].append(module)

        artifacts = files_of(group, name, version, (".jar", ".aar"))
        if not artifacts:
            fail(f"no artifact of {module} in Gradle's cache")
        looked_at, native = set(), set()
        for artifact in artifacts:
            for path, archive in contents(zipfile.ZipFile(artifact)):
                if path.endswith(".so"):
                    native.add(path.rsplit("/", 1)[-1])
                if not LICENCE_FILE.search(path.rsplit("/", 1)[-1]):
                    continue
                text = archive.read(path).decode()
                if path in by_hand.get("keep", ()):
                    looked_at.add(path)
                    entry["texts"].append(notices.text(f"{name}-{path.rsplit('/', 1)[-1]}.txt", text))
                elif path in by_hand.get("drop", ()):
                    looked_at.add(path)
                elif not notices.is_apache(text):
                    fail(f"{module} has the licence file {path}: put it under keep or drop in components.toml")
        missing = {*by_hand.get("keep", ()), *by_hand.get("drop", ())} - looked_at
        if missing:
            fail(f"{module} has no {', '.join(sorted(missing))}")
        if native != set(by_hand.get("native", ())):
            fail(f"{module} has the native libraries {sorted(native)}, components.toml {by_hand.get('native', [])}: look at what is in them")
        for part in by_hand.get("parts", ()):
            entry["licences"].append(notices.accept(part["licence"], module))
            entry["texts"].append(notices.by_hand(part["text"]))
            notices.with_source(part["licence"], part["text"], part.get("source"), module)
    if unused:
        fail(f"components.toml has modules the app does not ship: {', '.join(sorted(unused))}")

    for (group, _), entry in groups.items():
        # The licence's own text last, after what is particular to the component.
        notices.add(title_of(group, config), entry["licences"], entry["texts"] + entry["after"], modules=entry["modules"])


def title_of(group: str, config: dict) -> str:
    if group in config["titles"]:
        return config["titles"][group]
    if not group.startswith("androidx."):
        fail(f"no title for the group {group} in components.toml")
    return "AndroidX " + " ".join("UI" if part == "ui" else part.capitalize() for part in group.split(".")[1:])


# --- Rust crates ------------------------------------------------------------------------------------------------------------------------


def about(scratch: Path) -> str:
    """cargo-about's notices for the Android targets, one section per licence (scripts/licences/about.hbs)."""
    version = subprocess.run(["cargo", "about", "--version"], capture_output=True, text=True)
    if version.returncode != 0 or version.stdout.split()[-1] != ABOUT_VERSION:
        fail(f"cargo-about {ABOUT_VERSION} is not installed (see the requirements at the top of this script)")
    config, replaced = re.subn(r"(?m)^targets = \[.*\]$", TARGETS, ABOUT.read_text())
    if replaced != 1:
        fail(f"no single line of targets in {ABOUT.relative_to(REPO)}")
    (scratch / "about.toml").write_text(config)
    manifest = CRATE / "Cargo.toml"
    # In the crate's directory, for its rust-toolchain.toml. Every crate first, so cargo-about reads only the published ones.
    subprocess.run(["cargo", "fetch", "--locked", "--quiet"], cwd=CRATE, check=True)
    run = subprocess.run(
        ["cargo", "about", "--color", "never", "generate", "--frozen", "--fail", "--config", scratch / "about.toml",
         "--manifest-path", manifest, "--output-file", scratch / "about.txt", ABOUT.with_name("about.hbs")],
        cwd=CRATE, stderr=subprocess.PIPE, text=True,
    )
    # A crate it could not classify, or a clarification whose checksum no longer matches, is only a warning there.
    if run.returncode != 0 or re.search(r"\[(WARN|ERROR)\]", run.stderr):
        fail(f"cargo-about failed or warned; clarify the crate in {ABOUT.relative_to(REPO)}\n{run.stderr}")
    return (scratch / "about.txt").read_text().replace("\r\n", "\n")


def with_notices(config: dict, text: str, packages: dict[str, dict], unused: set[str]) -> str:
    """cargo-about's [text] of one licence, with what components.toml has under `bare` in place of a text with a placeholder."""
    blocks = []
    for block in text.split(RULE):
        if not PLACEHOLDER.search(block):
            blocks.append(block)
            continue
        used, bare = block.split("\n\n", 1)
        terms = "\n".join(line for line in bare.split("\n") if not PLACEHOLDER.search(line)).strip("\n")
        shown: dict[str, list[str]] = {}
        for crate in used.removeprefix("Used by: ").split(", "):
            by_hand = config["bare"].get(crate)
            if by_hand is None:
                fail(f"{crate} comes with a bare licence text and no copyright line: say what to show in components.toml")
            unused.discard(crate)
            if by_hand.get("shown"):
                continue
            package = packages[crate]
            pieces = [(Path(package["manifest_path"]).parent / path).read_text().strip("\n") for path in by_hand.get("files", ())]
            if "text" in by_hand:
                pieces.append((HERE / "texts" / by_hand["text"]).read_text().strip("\n"))
            if by_hand.get("authors"):
                names = ", ".join(re.sub(r"\s*<.*>", "", author) for author in package["authors"])
                pieces.append(f"Authors, according to its Cargo.toml: {names}")
            if by_hand.get("terms"):
                pieces.append(terms)
            shown.setdefault("\n\n".join(pieces), []).append(crate)
        blocks += [f"Used by: {', '.join(crates)}\n\n{notice}\n" for notice, crates in shown.items()]
    return RULE.join(blocks)


def add_crates(notices: Notices, config: dict, output: str) -> int:
    head, *sections = re.split(r"(?m)^%%licence%% ", output)
    metadata = json.loads(subprocess.run(
        ["cargo", "metadata", "--frozen", "--format-version", "1"], cwd=CRATE, stdout=subprocess.PIPE, check=True).stdout)
    packages = {f"{package['name']} {package['version']}": package for package in metadata["packages"]}
    addresses = {crate: address for address, crates in config["sources"].items() for crate in crates}
    crates = set()
    bare = set(config["bare"])
    for section in sections:
        licence, text = section.split("\n", 1)
        used = {crate for line in re.findall(r"(?m)^Used by: (.*)$", text) for crate in line.split(", ")}
        crates |= used
        text = with_notices(config, text, packages, bare)
        name = f"rust-crates-{licence}.txt"
        if licence == "MPL-2.0":
            source = "".join(f"\n{address}\n" for address in dict.fromkeys(addresses[crate] for crate in sorted(used & addresses.keys())))
            text = f"The source code of these crates:\n{source}{RULE}{text}"
        notices.text(name, text)
        for crate in used:
            notices.with_source(licence, name, addresses.pop(crate, None), crate)
        notices.add(f"Rust crates ({licence})", [notices.accept(licence, "the crates")], [f"generated/{name}"], crates=used)
    if bare or addresses:
        fail(f"components.toml has crates that need no notice or no source address: {', '.join(sorted({*bare, *addresses}))}")
    if len(crates) != int(re.search(r"(?m)^%%crates%% (\d+)$", head)[1]):
        fail("cargo-about counts another number of crates than its texts name")

    known = words(output)
    unused = set(config["crates"])
    for package in metadata["packages"]:
        if f"{package['name']} {package['version']}" not in crates:
            continue
        root = Path(package["manifest_path"]).parent
        by_hand = config["crates"].get(package["name"], {"files": []})
        for file in sorted(root.rglob("*")):
            path = file.relative_to(root).as_posix()
            # Of the top directory only a NOTICE, which cargo-about does not keep.
            if ("/" not in path and "notice" not in path.lower()) or not file.is_file() or file.suffix in (".rs", ".go", ".py") or not LICENCE_FILE.search(file.name):
                continue
            text = file.read_text()
            if path not in by_hand["files"] and words(text) not in known and not notices.is_apache(text):
                fail(f"{package['name']} bundles {path}: say what it is in components.toml")
        if not by_hand["files"]:
            continue
        unused.discard(package["name"])
        pinned("crate", package["name"], package["version"], by_hand)
        text = notices.text(f"{package['name']}.txt", RULE.join((root / path).read_text() for path in by_hand["files"]))
        licences = [notices.accept(licence, package["name"]) for licence in by_hand["licence"].split(" AND ")]
        texts = [text] + ([notices.by_hand(by_hand["sources"])] if "sources" in by_hand else [])
        if "Apache-2.0" in licences:
            texts.append(notices.by_hand(APACHE))
        notices.add(by_hand["title"], licences, texts, crates=[f"{package['name']} {package['version']}"])
    if unused:
        fail(f"components.toml has crates the app does not ship: {', '.join(sorted(unused))}")
    return len(crates)


# ----------------------------------------------------------------------------------------------------------------------------------------


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--modules", metavar="FILE")
    options = parser.parse_args()
    config = tomllib.loads((HERE / "components.toml").read_text())
    notices = Notices(config)

    modules = shipped_modules(options.modules)
    add_modules(notices, config, modules)
    with tempfile.TemporaryDirectory(prefix="licences.") as scratch:
        crates = add_crates(notices, config, about(Path(scratch)))

    channel = tomllib.loads((CRATE / "rust-toolchain.toml").read_text())["toolchain"]["channel"]
    pinned("toolchain", "Rust", channel, config["rust"])
    notices.add("Rust standard library", config["rust"]["licences"], [notices.by_hand("rust-standard-library.txt")])

    for asset in config["assets"]:
        if (LICENSES / asset["text"]).read_bytes() != (REPO / asset["same"]).read_bytes():
            fail(f"{asset['text']} differs from {asset['same']}")
        notices.add(asset["title"], [notices.accept(licence, asset["title"]) for licence in asset["licence"].split(" AND ")], [asset["text"]])

    lock = hashlib.sha256((CRATE / "Cargo.lock").read_bytes()).hexdigest()
    notices.write(cargoLockSha256=lock, rust=channel)
    size = sum(file.stat().st_size for file in OUT.iterdir())
    print(f"generate.py: {len(modules)} modules and {crates} crates in {len(notices.entries)} entries, {len(notices.texts)} texts, {size} bytes")


if __name__ == "__main__":
    main()
