#!/usr/bin/env python3
"""Build steps and static checks for the Android side of the shared Rust crate. Standard library only.

    android_rust.py internalize [--package PACKAGE --library NAME] SRC DEST
                                                copy UniFFI's Kotlin bindings, every top-level declaration `internal`,
                                                with error fields named `message` fixed (see fix_message_fields); with
                                                --package and --library, moved to that package and loading lib<NAME>.so
                                                (the test library's bindings, see retarget_kotlin)
    android_rust.py check-libs DIR ABI...       check DIR/<abi>/libpubky_app_specs_ffi.so for each ABI, and nothing else
    android_rust.py check-test-libs DIR ABI...  the same for the test library, DIR/<abi>/libpubky_app_specs_ffi_testing.so
    android_rust.py check-apk APK ABI...        check the native libraries an APK packages
    android_rust.py check-test-apk DEXDUMP APP_APK TEST_APK PREFIX...
                                                check that the test APK's code under each class PREFIX finds every
                                                class and member it uses in one of the two APKs or in Android itself
    android_rust.py check-upgrade DIR           check the names R8 gave in the builds an upgrade run installs over each
                                                other: DIR/a.apk, b.apk, c.apk and each one's <name>-mapping.txt

scripts/build-android-rust.sh runs the first three; `ci-android-emulator.sh upgrade` the last; CI runs check-apk on the debug and minified APKs, and check-test-apk on
the minified app and its instrumentation APK. The ELF and ZIP checks read the files themselves, so they need no NDK;
check-test-apk reads the DEX files through the build tools' dexdump.

What a library must be (check-libs):
  - DIR holds exactly one directory per expected ABI, each holding exactly the crate's library;
  - a 64-bit little-endian shared object for that ABI's machine (AArch64 for arm64-v8a, x86-64 for x86_64);
  - every LOAD segment aligned to at least 16 KiB (a power of two), with offset and address congruent modulo it, so the
    library loads on devices with 16 KiB pages;
  - stripped: no symbol table and no debug sections (the dynamic symbols JNA resolves stay);
  - needing only Android system libraries (never an NDK runtime such as libc++_shared.so, which nothing packages);
  - exporting UniFFI's contract-version function, which the bindings call first, and the JNI entry point that
    initialises the TLS verifier (rust-adapter's RustPlatform.nativeInit): each a defined GLOBAL or WEAK function with
    default or protected visibility (a hidden or local symbol cannot be found by JNA or the JVM);
  - exporting no test entry point: no symbol whose name matches TEST_HOOKS (`test_hooks`, `testhooks`, any case), which
    every name in the crate's off-by-default `android-test-hooks` feature (src/test_hooks.rs) carries;
  - no SONAME, or its own file name;
  - DIR/<abi> a directory and the library in it a regular file.

What the test library must be (check-test-libs): the same, except that it is libpubky_app_specs_ffi_testing.so, its
SONAME is that name (the two libraries share every UniFFI symbol name, and are told apart by file and SONAME), and it
must export the test entry points: the test JNI entry point and each of TEST_UNIFFI_FUNCTIONS, every one matching
TEST_HOOKS. So the pattern the shipped libraries are checked against is proven, on every build, to match the names the
feature really exports.

What an APK must hold (check-apk):
  - under lib/, exactly one directory per expected ABI, each holding exactly APK_LIBRARIES (so a dependency that starts
    packaging native code fails here until it is reviewed and added);
  - every native library stored uncompressed, its data starting on a 16 KiB boundary in the file, so the system maps it
    straight from the APK on 16 KiB-page devices;
  - every native library an ELF file for its ABI's machine with 16 KiB LOAD alignment; the crate's library also passes
    every check-libs rule;
  - nothing of the test library, whatever a library is called: no native library exports a name matching TEST_HOOKS
    or carries the test library's SONAME, and no classes*.dex holds the test bindings' package
    (TEST_BINDINGS_DESCRIPTOR) or the test library's name (TEST_LIBRARY_NAME, which the bindings load by and which
    survives R8 as a string even when class names do not). The DEX check is a search of the files' bytes, which hold
    every class name and string constant as plain (modified) UTF-8.

What a minified instrumentation APK must find (check-test-apk): the instrumentation APK leaves out every library the app
already has, and runs against the app's copies of them. When R8 has removed one of those classes or members from the
app, the test fails on the device with NoClassDefFoundError or NoSuchMethodError, or crashes the runner before any test
starts. So every class, method and field that the test APK's code under the given prefixes (the runner, JUnit, the
tests that run on the minified build) refers to must be defined in one of the two APKs, on the class's superclass or
interface chain, or in Android's own packages (FRAMEWORK_PREFIXES). It flags a reference in code that never runs too:
the fix, a keep rule in app/proguard-minified.pro, costs nothing. Every prefix must match at least one class, so a
smoke test missing from the APK fails rather than passing on the runner's classes alone. Limits: a constructor must be
declared by its own class, and a member reached through a framework superclass or interface (other than a marker
interface such as Serializable) is assumed to exist, because the framework's members are not read; classes loaded by
name at run time are not seen. The emulator run covers what this cannot.

What the builds of an upgrade run must be (check-upgrade), or it could not find data that is stored under a name R8 picked: every class
and field of the app that A renamed and that B has too has another name in B, at least one of them was renamed, and C, the recovery build
of A's code, gave exactly A's names. Each mapping must be the one of its APK, whose DEX files hold the mapping's ID.
"""

from __future__ import annotations

import re
import struct
import subprocess
import sys
import zipfile
from dataclasses import dataclass, field
from pathlib import Path

LIBRARY = "libpubky_app_specs_ffi.so"
JNA_LIBRARY = "libjnidispatch.so"
# Every native library the app packages per ABI: the crate's, JNA's, and Compose UI's (androidx.graphics:graphics-path,
# through androidx.compose.ui:ui-graphics).
APK_LIBRARIES = frozenset({LIBRARY, JNA_LIBRARY, "libandroidx.graphics.path.so"})
CONTRACT_SYMBOL = "ffi_pubky_app_specs_ffi_uniffi_contract_version"
JNI_INIT_SYMBOL = "Java_app_pubky_rustadapter_RustPlatform_nativeInit"
REQUIRED_SYMBOLS = (CONTRACT_SYMBOL, JNI_INIT_SYMBOL)
# The test library: the crate built with its `android-test-hooks` feature, packaged only in APKs that hold tests:
# rust-adapter's, the app's debug one, and the shrunk build.
TEST_LIBRARY = "libpubky_app_specs_ffi_testing.so"
TEST_JNI_INIT_SYMBOL = "Java_app_pubky_rustadapter_testhooks_TestHooksPlatform_nativeInit"
# The app's debug instrumentation APK's own entry points (`app.pubky.testhooks.TestHooksNetwork`).
TEST_JNI_SYMBOLS = (TEST_JNI_INIT_SYMBOL,) + tuple(
    "Java_app_pubky_testhooks_TestHooksNetwork_" + name for name in ("nativeInit", "nativeUseRelay")
)
TEST_UNIFFI_PREFIX = "uniffi_pubky_app_specs_ffi_fn_func_test_hooks_"
# Every UniFFI function src/test_hooks.rs exports; the test library must export each.
TEST_UNIFFI_FUNCTIONS = tuple(
    TEST_UNIFFI_PREFIX + name for name in ("https_get", "relay_get", "tls_gate_open", "drive_migration_progress")
)
# What the test bindings leave in a DEX file: their package as a class-name prefix, and the library they load.
TEST_BINDINGS_DESCRIPTOR = "Lapp/pubky/rustadapter/ffi/testhooks/"
TEST_LIBRARY_NAME = "pubky_app_specs_ffi_testing"
# Every name the feature adds matches; no shipped library may export one.
TEST_HOOKS = re.compile(r"test_?hooks", re.IGNORECASE)
PAGE_ALIGNMENT = 16384

# ELF e_machine per Android ABI.
ABI_MACHINES = {"arm64-v8a": 183, "x86_64": 62}
# Libraries every Android device provides (NDK "stable APIs" the crate can link against).
SYSTEM_LIBRARIES = frozenset({"libc.so", "libm.so", "libdl.so", "liblog.so", "libandroid.so"})

PT_LOAD = 1
SHT_SYMTAB = 2
SHT_DYNAMIC = 6
SHT_DYNSYM = 11
STB_GLOBAL, STB_WEAK = 1, 2
STT_FUNC = 2
STV_DEFAULT, STV_PROTECTED = 0, 3
DT_NULL = 0
DT_NEEDED = 1
DT_SONAME = 14


class CheckError(Exception):
    pass


# --- Kotlin bindings ------------------------------------------------------------------------------------------------

# A top-level declaration in UniFFI's Kotlin output starts in column 0 with one of these. `public` is dropped first.
_DECLARATION = re.compile(
    r"^(?:(?:data|enum|sealed|open|abstract|annotation|inline|value|suspend|const)\s+)*"
    r"(?:class|interface|object|fun|val|var|typealias)\b"
)
# Column-0 lines that are not declarations, or already are not public.
# An annotation passes only alone on its line (arguments: string literals or a class reference), so a declaration
# that follows it on the same line is never left public.
_PASSTHROUGH = re.compile(
    r"^(?:$|//|/\*|\*|\s|[})\]]|import\s|package\s|internal\s|private\s"
    r"|@[\w.:]+(?:\((?:\"[^\"]*\"(?:,\s*\"[^\"]*\")*|[\w.]+::class)\))?\s*$)"
)


def internalize_kotlin(source: str) -> str:
    """Makes every top-level declaration `internal`. Fails on a column-0 line it does not recognise, so a UniFFI upgrade
    that emits a new kind of declaration cannot leave it public."""
    lines = []
    for number, line in enumerate(source.splitlines(keepends=True), start=1):
        bare = line[len("public "):] if line.startswith("public ") else line
        if _DECLARATION.match(bare):
            line = "internal " + bare
        elif not _PASSTHROUGH.match(line):
            raise CheckError(f"line {number}: unrecognised top-level line in the bindings: {line.strip()[:80]!r}")
        lines.append(line)
    return "".join(lines)


# UniFFI 0.25.3's Kotlin for an error variant with a field named `message` (AppError::Validation, SpecsError::Validation)
# declares that field beside the `message` it overrides from Throwable, which does not compile. The field becomes the
# override itself; reading and writing it (`value.`message``) are unchanged, and only the Throwable message loses its
# "message=" prefix.
_MESSAGE_FIELD = re.compile(
    r"(\n    class \w+\(\n)"
    r"        val `message`: String\n"
    r"(        \) : \w+\(\) \{\n)"
    r"        override val message\n"
    r"            get\(\) = \"message=\$\{ `message` \}\"\n"
)


def fix_message_fields(source: str) -> str:
    return _MESSAGE_FIELD.sub(r"\1        override val `message`: String\n\2", source)


BINDINGS_PACKAGE = "app.pubky.rustadapter.ffi"
BINDINGS_LIBRARY = "pubky_app_specs_ffi"


def retarget_kotlin(source: str, package: str, library: str) -> str:
    """Moves one generated bindings file to `package` and makes it load lib`library`.so, for the test library's
    bindings to sit beside the production ones. UniFFI 0.25.3's library mode takes no --config, so this replaces what
    uniffi.toml set: the one `package` line and the two "pubky_app_specs_ffi" literals (the component name the bindings
    load, and findLibraryName's default). Anything else fails, so a UniFFI change cannot leave the copy loading the
    production library."""
    if not re.fullmatch(r"[a-z0-9_]+", library):
        raise CheckError(f"{library!r} is not a library name (lib<name>.so's <name>)")
    lines = source.splitlines(keepends=True)
    packages = [index for index, line in enumerate(lines) if line.startswith("package ")]
    if len(packages) != 1 or lines[packages[0]].strip().rstrip(";") != f"package {BINDINGS_PACKAGE}":
        raise CheckError(f"expected one 'package {BINDINGS_PACKAGE}' line, found {len(packages)}")
    lines[packages[0]] = f"package {package}\n"
    text = "".join(lines)
    literal = f'"{BINDINGS_LIBRARY}"'
    if text.count(literal) != 2:
        raise CheckError(f"expected the library name {literal} twice, found it {text.count(literal)} time(s)")
    return text.replace(literal, f'"{library}"')


def internalize_tree(
    source: Path, destination: Path, package: str | None = None, library: str | None = None
) -> list[Path]:
    files = sorted(source.rglob("*.kt"))
    if not files:
        raise CheckError(f"no Kotlin files under {source}")
    written = []
    for file in files:
        relative = file.relative_to(source)
        if package is not None:
            # The generated tree mirrors the package; move the file with it.
            old = Path(*BINDINGS_PACKAGE.split("."))
            if relative.parent != old:
                raise CheckError(f"{file}: not under {old}")
            relative = Path(*package.split(".")) / relative.name
        target = destination / relative
        target.parent.mkdir(parents=True, exist_ok=True)
        try:
            text = fix_message_fields(file.read_text(encoding="utf-8"))
            if package is not None:
                text = retarget_kotlin(text, package, library or BINDINGS_LIBRARY)
            target.write_text(internalize_kotlin(text), encoding="utf-8")
        except CheckError as error:
            raise CheckError(f"{file}: {error}") from None
        written.append(target)
    return written


# --- ELF ------------------------------------------------------------------------------------------------------------


@dataclass
class Segment:
    type: int
    offset: int
    vaddr: int
    align: int


@dataclass
class Section:
    name: str
    type: int
    offset: int
    size: int
    link: int
    entsize: int


@dataclass
class Elf:
    machine: int
    elf_type: int
    segments: list[Segment]
    sections: list[Section]
    needed: list[str]
    exported_functions: set[str]  # defined GLOBAL or WEAK functions with default or protected visibility
    exported_names: set[str] = field(default_factory=set)  # the same, of any symbol type (functions, data, ...)
    soname: str | None = None


def _cstring(table: bytes, offset: int) -> str:
    end = table.find(b"\0", offset)
    return table[offset : end if end >= 0 else len(table)].decode("utf-8", "replace")


def parse_elf(data: bytes) -> Elf:
    """Parses the parts of a 64-bit little-endian ELF file the checks need."""
    if len(data) < 64 or data[:4] != b"\x7fELF":
        raise CheckError("not an ELF file")
    if data[4] != 2 or data[5] != 1:
        raise CheckError("not a 64-bit little-endian ELF file")
    try:
        elf_type, machine = struct.unpack_from("<HH", data, 16)
        phoff, shoff = struct.unpack_from("<QQ", data, 32)
        phentsize, phnum, shentsize, shnum, shstrndx = struct.unpack_from("<HHHHH", data, 54)
        segments = []
        for index in range(phnum):
            p_type, _flags, p_offset, p_vaddr, _paddr, _filesz, _memsz, p_align = struct.unpack_from(
                "<IIQQQQQQ", data, phoff + index * phentsize
            )
            segments.append(Segment(p_type, p_offset, p_vaddr, p_align))
        raw_sections = []
        for index in range(shnum):
            name, sh_type, _flags, _addr, offset, size, link, _info, _addralign, entsize = struct.unpack_from(
                "<IIQQQQIIQQ", data, shoff + index * shentsize
            )
            raw_sections.append((name, sh_type, offset, size, link, entsize))
    except struct.error:
        raise CheckError("truncated ELF headers") from None

    names = b""
    if raw_sections and shstrndx < len(raw_sections):
        _, _, offset, size, _, _ = raw_sections[shstrndx]
        names = data[offset : offset + size]
    sections = [Section(_cstring(names, n), t, o, s, l, e) for n, t, o, s, l, e in raw_sections]

    def strings_for(section: Section) -> bytes:
        if section.link >= len(sections):
            raise CheckError(f"section {section.name} links to a missing string table")
        table = sections[section.link]
        return data[table.offset : table.offset + table.size]

    needed = []
    soname = None
    exported = set()
    exported_names = set()
    for section in sections:
        if section.type == SHT_DYNAMIC:
            strings = strings_for(section)
            for entry in range(section.offset, section.offset + section.size, 16):
                tag, value = struct.unpack_from("<qQ", data, entry)
                if tag == DT_NULL:
                    break
                if tag == DT_NEEDED:
                    needed.append(_cstring(strings, value))
                elif tag == DT_SONAME:
                    soname = _cstring(strings, value)
        elif section.type == SHT_DYNSYM:
            strings = strings_for(section)
            size = section.entsize or 24
            for entry in range(section.offset + size, section.offset + section.size, size):
                st_name, st_info, st_other, st_shndx = struct.unpack_from("<IBBH", data, entry)
                bind, kind, visibility = st_info >> 4, st_info & 0xF, st_other & 0x3
                if st_shndx != 0 and bind in (STB_GLOBAL, STB_WEAK) and visibility in (STV_DEFAULT, STV_PROTECTED):
                    name = _cstring(strings, st_name)
                    exported_names.add(name)
                    if kind == STT_FUNC:
                        exported.add(name)
    return Elf(machine, elf_type, segments, sections, needed, exported, exported_names, soname)


def _check_loadable(elf: Elf, abi: str) -> list[str]:
    problems = []
    if elf.elf_type != 3:
        problems.append(f"not a shared object (e_type {elf.elf_type})")
    if elf.machine != ABI_MACHINES[abi]:
        problems.append(f"machine {elf.machine} is not {abi}'s ({ABI_MACHINES[abi]})")
    loads = [segment for segment in elf.segments if segment.type == PT_LOAD]
    if not loads:
        problems.append("no LOAD segments")
    for segment in loads:
        align = segment.align
        if align < PAGE_ALIGNMENT or align & (align - 1):
            problems.append(f"LOAD segment at offset {segment.offset:#x} is aligned to {align:#x}, not 16 KiB or more")
        elif segment.offset % align != segment.vaddr % align:
            problems.append(f"LOAD segment at offset {segment.offset:#x} is not congruent with {segment.vaddr:#x}")
    return problems


def _test_hook_exports(elf: Elf) -> list[str]:
    """An exported test entry point, which no shipped library may have, whatever its name."""
    hooks = sorted(name for name in elf.exported_names if TEST_HOOKS.search(name))
    if not hooks:
        return []
    shown = ", ".join(hooks[:5]) + (f" and {len(hooks) - 5} more" if len(hooks) > 5 else "")
    return [f"exports test entry points (the android-test-hooks feature): {shown}"]


def check_foreign_library(data: bytes, abi: str) -> list[str]:
    """Problems with a library someone else built (JNA's, Compose's): what loading it on the device needs, and no trace
    of the test library (a copy of it under another name)."""
    try:
        elf = parse_elf(data)
    except CheckError as error:
        return [str(error)]
    problems = _check_loadable(elf, abi) + _test_hook_exports(elf)
    if elf.soname == TEST_LIBRARY:
        problems.append(f"has the test library's SONAME {TEST_LIBRARY!r}")
    return problems


def _check_crate_library(elf: Elf, abi: str) -> list[str]:
    """What the shipped and the test library share: loadable, stripped, system libraries only, the required exports."""
    problems = _check_loadable(elf, abi)
    if any(section.type == SHT_SYMTAB for section in elf.sections):
        problems.append("not stripped: has a symbol table")
    debug = sorted(section.name for section in elf.sections if section.name.startswith(".debug"))
    if debug:
        problems.append(f"not stripped: has {', '.join(debug)}")
    foreign = sorted(set(elf.needed) - SYSTEM_LIBRARIES)
    if foreign:
        problems.append(f"needs libraries Android does not provide: {', '.join(foreign)}")
    for symbol in REQUIRED_SYMBOLS:
        if symbol not in elf.exported_functions:
            problems.append(f"does not export {symbol}")
    return problems


def check_library(data: bytes, abi: str) -> list[str]:
    """Every problem with one packaged copy of the crate's library for `abi`; empty when it passes."""
    try:
        elf = parse_elf(data)
    except CheckError as error:
        return [str(error)]
    problems = _check_crate_library(elf, abi) + _test_hook_exports(elf)
    if elf.soname not in (None, LIBRARY):
        problems.append(f"has SONAME {elf.soname!r}, not {LIBRARY!r} or none")
    return problems


# An APK's DEX files: classes.dex, classes2.dex, ... at the top level.
_DEX_FILE = re.compile(r"classes\d*\.dex")


def check_dex(name: str, data: bytes) -> list[str]:
    """Problems with one of an APK's DEX files: any trace of the test bindings."""
    problems = []
    for trace, what in (
        (TEST_BINDINGS_DESCRIPTOR, "the test bindings' package"),
        (TEST_LIBRARY_NAME, "the test library's name"),
    ):
        if trace.encode() in data:
            problems.append(f"{name}: holds {what} ({trace})")
    return problems


def check_test_library(data: bytes, abi: str) -> list[str]:
    """Every problem with one copy of the test library for `abi`; empty when it passes."""
    try:
        elf = parse_elf(data)
    except CheckError as error:
        return [str(error)]
    problems = _check_crate_library(elf, abi)
    for symbol in TEST_JNI_SYMBOLS + TEST_UNIFFI_FUNCTIONS:
        if symbol not in elf.exported_functions:
            problems.append(f"does not export {symbol}")
    unmatched = sorted(
        name for name in elf.exported_functions
        if (name in TEST_JNI_SYMBOLS or name.startswith(TEST_UNIFFI_PREFIX)) and not TEST_HOOKS.search(name)
    )
    if unmatched:
        problems.append(f"test entry points the shipped-library check would miss: {', '.join(unmatched)}")
    if elf.soname != TEST_LIBRARY:
        problems.append(f"has SONAME {elf.soname!r}, not {TEST_LIBRARY!r}")
    return problems


def check_libs(directory: Path, abis: list[str], library: str = LIBRARY, check=check_library) -> list[str]:
    """Problems with a jniLibs-style directory: a real directory holding exactly `abis`, each a real directory holding
    exactly `library` as a regular file that passes `check` (no symbolic links, the directory itself included)."""
    unknown = sorted(set(abis) - set(ABI_MACHINES))
    if unknown:
        return [f"unsupported ABI: {', '.join(unknown)}"]
    if directory.is_symlink():
        return [f"{directory} is a symbolic link"]
    if not directory.is_dir():
        return [f"{directory} is not a directory"]
    problems = []
    present = sorted(entry.name for entry in directory.iterdir())
    if present != sorted(abis):
        problems.append(f"{directory} holds {present}, expected exactly {sorted(abis)}")
    # Every name is judged by its own type, never by `exists()`, which follows a symbolic link and calls a dangling one
    # absent. A link, dangling or not, is reported: packaging would copy whatever it names, not what was checked.
    for abi in abis:
        abi_dir = directory / abi
        if abi not in present:
            continue  # reported above
        if abi_dir.is_symlink():
            problems.append(f"{abi_dir} is a symbolic link")
            continue
        if not abi_dir.is_dir():
            problems.append(f"{abi_dir} is not a directory")
            continue
        files = sorted(entry.name for entry in abi_dir.iterdir())
        if files != [library]:
            problems.append(f"{abi_dir} holds {files}, expected exactly [{library!r}]")
        if library not in files:
            continue  # reported just above
        path = abi_dir / library
        if path.is_symlink():
            problems.append(f"{path} is a symbolic link")
        elif not path.is_file():
            problems.append(f"{path} is not a file")
        else:
            problems.extend(f"{abi}/{library}: {problem}" for problem in check(path.read_bytes(), abi))
    return problems


def _data_offset(apk: zipfile.ZipFile, info: zipfile.ZipInfo) -> int:
    """Where an entry's bytes start: after its local header, whose name and extra field may differ from the central
    directory's."""
    apk.fp.seek(info.header_offset)
    header = apk.fp.read(30)
    if len(header) != 30 or header[:4] != b"PK\x03\x04":
        raise CheckError(f"{info.filename}: no local file header")
    name_length, extra_length = struct.unpack_from("<HH", header, 26)
    return info.header_offset + 30 + name_length + extra_length


def check_apk(path: Path, abis: list[str]) -> list[str]:
    """Problems with the native libraries an APK packages; empty when it passes."""
    unknown = sorted(set(abis) - set(ABI_MACHINES))
    if unknown:
        return [f"unsupported ABI: {', '.join(unknown)}"]
    try:
        apk = zipfile.ZipFile(path)
    except (OSError, zipfile.BadZipFile) as error:
        return [f"{path}: not a readable APK ({error})"]
    problems = []
    with apk:
        native = [info for info in apk.infolist() if info.filename.startswith("lib/") and not info.is_dir()]
        layout: dict[str, list[str]] = {}
        for info in native:
            parts = info.filename.split("/")
            if len(parts) != 3:
                problems.append(f"{info.filename}: not lib/<abi>/<library>")
                continue
            layout.setdefault(parts[1], []).append(parts[2])
        if sorted(layout) != sorted(abis):
            problems.append(f"lib/ holds {sorted(layout)}, expected exactly {sorted(abis)}")
        expected = sorted(APK_LIBRARIES)
        for abi in abis:
            if abi in layout and sorted(layout[abi]) != expected:
                problems.append(f"lib/{abi}/ holds {sorted(layout[abi])}, expected exactly {expected}")
        for info in native:
            parts = info.filename.split("/")
            if len(parts) != 3 or parts[1] not in ABI_MACHINES:
                continue
            abi, name = parts[1], parts[2]
            if info.compress_type != zipfile.ZIP_STORED:
                problems.append(f"{info.filename}: compressed; native libraries must be stored")
            try:
                offset = _data_offset(apk, info)
            except CheckError as error:
                problems.append(str(error))
                continue
            if offset % PAGE_ALIGNMENT:
                problems.append(f"{info.filename}: data at offset {offset:#x} is not 16 KiB aligned")
            check = check_library if name == LIBRARY else check_foreign_library
            problems.extend(f"{info.filename}: {problem}" for problem in check(apk.read(info), abi))
        for info in apk.infolist():
            if _DEX_FILE.fullmatch(info.filename):
                problems.extend(check_dex(info.filename, apk.read(info)))
    return problems


# Packages the device provides. `Landroid/` does not cover AndroidX (`Landroidx/`), which apps package themselves.
FRAMEWORK_PREFIXES = (
    "Landroid/",
    "Ldalvik/",
    "Ljava/",
    "Ljavax/crypto/",
    "Ljavax/microedition/",
    "Ljavax/net/",
    "Ljavax/security/",
    "Ljavax/sql/",
    "Lorg/xmlpull/",
    "Ljavax/xml/",
    "Lorg/apache/http/",
    "Lorg/json/",
    "Lorg/w3c/",
    "Lorg/xml/",
)


@dataclass
class DexClass:
    superclass: str | None = None
    interfaces: list[str] = field(default_factory=list)
    members: set[tuple[str, str]] = field(default_factory=set)
    # (class, member name or None for the class itself, member type or signature)
    references: set[tuple[str, str | None, str]] = field(default_factory=set)


_DEX_CLASS = re.compile(r"^\s*Class descriptor\s*:\s*'([^']+)'")
_DEX_SUPERCLASS = re.compile(r"^\s*Superclass\s*:\s*'([^']+)'")
_DEX_INTERFACE = re.compile(r"^\s*#\d+\s*:\s*'([^']+)'")
_DEX_MEMBER_NAME = re.compile(r"^\s*name\s*:\s*'([^']*)'")
_DEX_MEMBER_TYPE = re.compile(r"^\s*type\s*:\s*'([^']*)'")
_DEX_MEMBER_REFERENCE = re.compile(r"(\[*L[^;\s]+;)\.([^:\s]+):(\S+) // (?:method|field)@")
_DEX_TYPE_REFERENCE = re.compile(r"(\[*L[^;\s]+;) // type@")


def parse_dexdump(text: str) -> dict[str, DexClass]:
    """The classes in `dexdump -d` output: superclass, interfaces, declared members and what their code refers to."""
    classes: dict[str, DexClass] = {}
    current: DexClass | None = None
    in_interfaces = False
    name: str | None = None
    for line in text.splitlines():
        if match := _DEX_CLASS.match(line):
            current = classes.setdefault(match.group(1), DexClass())
            in_interfaces = False
            name = None
            continue
        if current is None:
            continue
        if match := _DEX_SUPERCLASS.match(line):
            current.superclass = match.group(1)
        elif line.strip().startswith("Interfaces"):
            in_interfaces = True
        elif line.strip().startswith(("Static fields", "Instance fields", "Direct methods", "Virtual methods")):
            in_interfaces = False
        elif in_interfaces and (match := _DEX_INTERFACE.match(line)):
            current.interfaces.append(match.group(1))
        elif match := _DEX_MEMBER_NAME.match(line):
            name = match.group(1)
        elif name is not None and (match := _DEX_MEMBER_TYPE.match(line)):
            current.members.add((name, match.group(1)))
            name = None
        elif "|" in line:
            for owner, member, signature in _DEX_MEMBER_REFERENCE.findall(line):
                current.references.add((owner, member, signature))
            for owner in _DEX_TYPE_REFERENCE.findall(line):
                current.references.add((owner, None, ""))
    return classes


def _element(descriptor: str) -> str:
    return descriptor.lstrip("[")


def _is_framework(descriptor: str) -> bool:
    element = _element(descriptor)
    return not element.startswith("L") or element.startswith(FRAMEWORK_PREFIXES)


# Every class reaches java.lang.Object, so it answers only for its own methods, not as "the framework".
_OBJECT_METHODS = frozenset(
    {"<init>", "clone", "equals", "finalize", "getClass", "hashCode", "notify", "notifyAll", "toString", "wait"}
)


# Framework interfaces that declare no members, so they never supply one.
_MARKER_INTERFACES = frozenset(
    {
        "Ljava/io/Serializable;",
        "Ljava/lang/Cloneable;",
        "Ljava/util/EventListener;",
        "Ljava/util/RandomAccess;",
    }
)


def _defines(classes: dict[str, DexClass], owner: str, member: str, signature: str) -> bool:
    """Whether `owner` or a class it extends or implements declares the member (the framework is assumed to).
    Constructors are not inherited: one must be declared by `owner` itself."""
    if member in ("<init>", "<clinit>"):
        found = classes.get(owner)
        return found is None and _is_framework(owner) or found is not None and (member, signature) in found.members
    pending, seen = [owner], set()
    while pending:
        descriptor = pending.pop()
        if descriptor in seen:
            continue
        seen.add(descriptor)
        if descriptor == "Ljava/lang/Object;":
            if member in _OBJECT_METHODS:
                return True
            continue
        if descriptor in _MARKER_INTERFACES:
            continue
        if _is_framework(descriptor):
            return True  # a framework class's members are not listed; assume the device has it
        found = classes.get(descriptor)
        if found is None:
            continue
        if (member, signature) in found.members:
            return True
        pending.extend(found.interfaces)
        if found.superclass:
            pending.append(found.superclass)
    return False


def unresolved_references(app: dict[str, DexClass], test: dict[str, DexClass], prefixes: list[str]) -> list[str]:
    """What the test APK's classes under `prefixes` use that neither APK nor the framework defines, sorted."""
    classes = {**app, **test}
    problems: set[str] = set()
    for descriptor, found in test.items():
        if not descriptor.startswith(tuple(prefixes)):
            continue
        uses = {(found.superclass, None, "")} if found.superclass else set()
        uses |= {(interface, None, "") for interface in found.interfaces} | found.references
        for owner, member, signature in uses:
            if _is_framework(owner):
                continue
            if _element(owner) not in classes:
                problems.add(f"{descriptor} uses {_element(owner)}, which neither APK defines")
            elif member is not None and not owner.startswith("[") and not _defines(classes, owner, member, signature):
                problems.add(f"{descriptor} uses {owner}.{member}:{signature}, which neither APK defines")
    return sorted(problems)


def check_test_apk(dexdump: Path, app_apk: Path, test_apk: Path, prefixes: list[str]) -> list[str]:
    dumps = []
    for apk in (app_apk, test_apk):
        # DEX strings are Modified UTF-8, which Python's codec rejects in places; names the check compares are ASCII.
        result = subprocess.run(
            [str(dexdump), "-d", "-n", str(apk)], capture_output=True, encoding="utf-8", errors="replace"
        )
        if result.returncode != 0:
            return [f"{apk}: dexdump failed: {result.stderr.strip()[-300:]}"]
        dumps.append(parse_dexdump(result.stdout))
    app, test = dumps
    missing = [prefix for prefix in prefixes if not any(descriptor.startswith(prefix) for descriptor in test)]
    if missing:
        return [f"{test_apk.name}: no class starts with {prefix}" for prefix in missing]
    return unresolved_references(app, test, prefixes)


APP_PACKAGE = "app.pubky."


def parse_mapping(path: Path) -> tuple[str, dict[str, str]]:
    """The ID of an R8 mapping, and the new name of each class (`package.Class`) and field (`package.Class field`) of the app that is left."""
    identity, owner, names = "", None, {}
    with path.open(encoding="utf-8") as lines:
        for line in lines:
            if line.startswith("# pg_map_id: "):
                identity = line.split()[2]
            if line.lstrip().startswith("#"):
                continue
            old, _, new = line.strip().partition(" -> ")
            if not line.startswith(" "):
                is_left = old.startswith(APP_PACKAGE) and "$$REMOVED$$" not in new
                owner = old if is_left else None
                if owner:
                    names[owner] = new.removesuffix(":")
            elif owner and "(" not in old:  # a field: `type name`
                names[f"{owner} {old.split(' ')[-1]}"] = new
    return identity, names


def check_upgrade(directory: Path) -> list[str]:
    problems, names = [], {}
    for version in "abc":
        apk, mapping = directory / f"{version}.apk", directory / f"{version}-mapping.txt"
        try:
            identity, names[version] = parse_mapping(mapping)
            with zipfile.ZipFile(apk) as archive:
                dex = [archive.read(name) for name in archive.namelist() if re.fullmatch(r"classes\d*\.dex", name)]
        except (OSError, zipfile.BadZipFile) as error:
            return [f"{version}: {error}"]
        if not identity or not any(f'"pg-map-id":"{identity}"'.encode() in data for data in dex):
            problems.append(f"{mapping.name} is not the mapping of {apk.name}")
    a, b, c = names["a"], names["b"], names["c"]
    # A class keeps its whole name, a field its own.
    renamed = {name for name, new in a.items() if name in b and new != name.split(" ")[-1]}
    same = sorted(name for name in renamed if a[name] == b[name])
    if not renamed:
        problems.append("R8 renamed nothing of the app that both a and b have")
    if same:
        problems.append(f"b gives {len(same)} of a's {len(renamed)} new names again, among them {', '.join(same[:3])}")
    if a != c:
        problems.append("c does not have a's names: it is not a's code")
    return problems


def main(argv: list[str]) -> int:
    if len(argv) == 7 and argv[0] == "internalize" and argv[1] == "--package" and argv[3] == "--library":
        package, library, source, destination = argv[2], argv[4], Path(argv[5]), Path(argv[6])
        try:
            written = internalize_tree(source, destination, package, library)
        except CheckError as error:
            print(f"android_rust: {error}", file=sys.stderr)
            return 1
        print(f"android_rust: wrote {len(written)} internal binding file(s) for {package} to {destination}",
              file=sys.stderr)
        return 0
    if len(argv) == 3 and argv[0] == "internalize":
        source, destination = Path(argv[1]), Path(argv[2])
        try:
            written = internalize_tree(source, destination)
        except CheckError as error:
            print(f"android_rust: {error}", file=sys.stderr)
            return 1
        print(f"android_rust: wrote {len(written)} internal binding file(s) to {destination}", file=sys.stderr)
        return 0
    if len(argv) >= 3 and argv[0] == "check-libs":
        directory, abis = Path(argv[1]), argv[2:]
        problems = check_libs(directory, abis)
        for problem in problems:
            print(f"android_rust: {problem}", file=sys.stderr)
        if problems:
            return 1
        print(f"android_rust: {', '.join(abis)} passed (ABI, 16 KiB LOAD alignment, stripped, needed, no test entry "
              "points)", file=sys.stderr)
        return 0
    if len(argv) >= 3 and argv[0] == "check-test-libs":
        directory, abis = Path(argv[1]), argv[2:]
        problems = check_libs(directory, abis, TEST_LIBRARY, check_test_library)
        for problem in problems:
            print(f"android_rust: {problem}", file=sys.stderr)
        if problems:
            return 1
        print(f"android_rust: test library {', '.join(abis)} passed (ABI, 16 KiB LOAD alignment, stripped, needed, "
              "test entry points)", file=sys.stderr)
        return 0
    if len(argv) >= 3 and argv[0] == "check-apk":
        apk, abis = Path(argv[1]), argv[2:]
        problems = check_apk(apk, abis)
        for problem in problems:
            print(f"android_rust: {problem}", file=sys.stderr)
        if problems:
            return 1
        print(f"android_rust: {apk.name}: {', '.join(abis)} passed (contents, stored, 16 KiB aligned)", file=sys.stderr)
        return 0
    if len(argv) >= 5 and argv[0] == "check-test-apk":
        dexdump, app_apk, test_apk, prefixes = Path(argv[1]), Path(argv[2]), Path(argv[3]), argv[4:]
        problems = check_test_apk(dexdump, app_apk, test_apk, prefixes)
        for problem in problems:
            print(f"android_rust: {problem}", file=sys.stderr)
        if problems:
            print(f"android_rust: {len(problems)} problem(s); keep what is missing in its build type's R8 rules",
                  file=sys.stderr)
            return 1
        print(f"android_rust: {test_apk.name}: every reference from {', '.join(prefixes)} resolves", file=sys.stderr)
        return 0
    if len(argv) == 2 and argv[0] == "check-upgrade":
        problems = check_upgrade(Path(argv[1]))
        for problem in problems:
            print(f"android_rust: {problem}", file=sys.stderr)
        if problems:
            return 1
        print("android_rust: b gives other names than a wherever a gave new ones, and c gives a's", file=sys.stderr)
        return 0
    print(__doc__.split("\n\n")[1], file=sys.stderr)
    return 2


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
