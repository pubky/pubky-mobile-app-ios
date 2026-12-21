#!/usr/bin/env python3
"""Build steps and static checks for the Android side of the shared Rust crate. Standard library only.

    android_rust.py internalize SRC DEST        copy UniFFI's Kotlin bindings, every top-level declaration `internal`,
                                                with error fields named `message` fixed (see fix_message_fields)
    android_rust.py check-libs DIR ABI...       check DIR/<abi>/libpubky_app_specs_ffi.so for each ABI, and nothing else
    android_rust.py check-apk APK ABI...        check the native libraries an APK packages

scripts/build-android-rust.sh runs the first two; CI runs check-apk on the debug and minified APKs. The checks read the
ELF and ZIP files themselves, so they need no NDK.

What a library must be (check-libs):
  - DIR holds exactly one directory per expected ABI, each holding exactly the crate's library;
  - a 64-bit little-endian shared object for that ABI's machine (AArch64 for arm64-v8a, x86-64 for x86_64);
  - every LOAD segment aligned to at least 16 KiB (a power of two), with offset and address congruent modulo it, so the
    library loads on devices with 16 KiB pages;
  - stripped: no symbol table and no debug sections (the dynamic symbols JNA resolves stay);
  - needing only Android system libraries (never an NDK runtime such as libc++_shared.so, which nothing packages);
  - exporting UniFFI's contract-version function, which the bindings call first, and the JNI entry point that
    initialises the TLS verifier (rust-adapter's RustPlatform.nativeInit).

What an APK must hold (check-apk):
  - under lib/, exactly one directory per expected ABI, each holding exactly APK_LIBRARIES (so a dependency that starts
    packaging native code fails here until it is reviewed and added);
  - every native library stored uncompressed, its data starting on a 16 KiB boundary in the file, so the system maps it
    straight from the APK on 16 KiB-page devices;
  - every native library an ELF file for its ABI's machine with 16 KiB LOAD alignment; the crate's library also passes
    every check-libs rule.
"""

from __future__ import annotations

import re
import struct
import sys
import zipfile
from dataclasses import dataclass
from pathlib import Path

LIBRARY = "libpubky_app_specs_ffi.so"
JNA_LIBRARY = "libjnidispatch.so"
# Every native library the app packages per ABI: the crate's, JNA's, and Compose UI's (androidx.graphics:graphics-path,
# through androidx.compose.ui:ui-graphics).
APK_LIBRARIES = frozenset({LIBRARY, JNA_LIBRARY, "libandroidx.graphics.path.so"})
CONTRACT_SYMBOL = "ffi_pubky_app_specs_ffi_uniffi_contract_version"
JNI_INIT_SYMBOL = "Java_app_pubky_rustadapter_RustPlatform_nativeInit"
REQUIRED_SYMBOLS = (CONTRACT_SYMBOL, JNI_INIT_SYMBOL)
PAGE_ALIGNMENT = 16384

# ELF e_machine per Android ABI.
ABI_MACHINES = {"arm64-v8a": 183, "x86_64": 62}
# Libraries every Android device provides (NDK "stable APIs" the crate can link against).
SYSTEM_LIBRARIES = frozenset({"libc.so", "libm.so", "libdl.so", "liblog.so", "libandroid.so"})

PT_LOAD = 1
SHT_SYMTAB = 2
SHT_DYNAMIC = 6
SHT_DYNSYM = 11
DT_NULL = 0
DT_NEEDED = 1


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


def internalize_tree(source: Path, destination: Path) -> list[Path]:
    files = sorted(source.rglob("*.kt"))
    if not files:
        raise CheckError(f"no Kotlin files under {source}")
    written = []
    for file in files:
        target = destination / file.relative_to(source)
        target.parent.mkdir(parents=True, exist_ok=True)
        try:
            text = fix_message_fields(file.read_text(encoding="utf-8"))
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
    defined_symbols: set[str]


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
    defined = set()
    for section in sections:
        if section.type == SHT_DYNAMIC:
            strings = strings_for(section)
            for entry in range(section.offset, section.offset + section.size, 16):
                tag, value = struct.unpack_from("<qQ", data, entry)
                if tag == DT_NULL:
                    break
                if tag == DT_NEEDED:
                    needed.append(_cstring(strings, value))
        elif section.type == SHT_DYNSYM:
            strings = strings_for(section)
            size = section.entsize or 24
            for entry in range(section.offset + size, section.offset + section.size, size):
                st_name, _info, _other, st_shndx = struct.unpack_from("<IBBH", data, entry)
                if st_shndx != 0:
                    defined.add(_cstring(strings, st_name))
    return Elf(machine, elf_type, segments, sections, needed, defined)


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


def check_foreign_library(data: bytes, abi: str) -> list[str]:
    """Problems with a library someone else built (JNA's, Compose's): only what loading it on the device needs."""
    try:
        return _check_loadable(parse_elf(data), abi)
    except CheckError as error:
        return [str(error)]


def check_library(data: bytes, abi: str) -> list[str]:
    """Every problem with one packaged copy of the crate's library for `abi`; empty when it passes."""
    try:
        elf = parse_elf(data)
    except CheckError as error:
        return [str(error)]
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
        if symbol not in elf.defined_symbols:
            problems.append(f"does not export {symbol}")
    return problems


def check_libs(directory: Path, abis: list[str]) -> list[str]:
    """Problems with a jniLibs-style directory: exactly `abis`, each holding exactly the crate's library."""
    unknown = sorted(set(abis) - set(ABI_MACHINES))
    if unknown:
        return [f"unsupported ABI: {', '.join(unknown)}"]
    if not directory.is_dir():
        return [f"{directory} is not a directory"]
    problems = []
    present = sorted(entry.name for entry in directory.iterdir())
    if present != sorted(abis):
        problems.append(f"{directory} holds {present}, expected exactly {sorted(abis)}")
    for abi in abis:
        abi_dir = directory / abi
        if not abi_dir.is_dir():
            continue
        files = sorted(entry.name for entry in abi_dir.iterdir())
        if files != [LIBRARY]:
            problems.append(f"{abi_dir} holds {files}, expected exactly [{LIBRARY!r}]")
        library = abi_dir / LIBRARY
        if library.is_file():
            problems.extend(f"{abi}/{LIBRARY}: {problem}" for problem in check_library(library.read_bytes(), abi))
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
    return problems


def main(argv: list[str]) -> int:
    if len(argv) >= 3 and argv[0] == "internalize":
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
        print(f"android_rust: {', '.join(abis)} passed (ABI, 16 KiB LOAD alignment, stripped, needed)", file=sys.stderr)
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
    print(__doc__.split("\n\n")[1], file=sys.stderr)
    return 2


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
