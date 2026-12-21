#!/usr/bin/env python3
"""Build steps and static checks for the Android side of the shared Rust crate. Standard library only.

    android_rust.py internalize SRC DEST        copy UniFFI's Kotlin bindings, every top-level declaration `internal`
    android_rust.py check-libs DIR ABI...       check DIR/<abi>/libpubky_app_specs_ffi.so for each ABI, and nothing else

scripts/build-android-rust.sh runs both. The checks read the ELF files themselves, so they need no NDK.

What a library must be (check-libs):
  - DIR holds exactly one directory per expected ABI, each holding exactly the crate's library;
  - a 64-bit little-endian shared object for that ABI's machine (AArch64 for arm64-v8a, x86-64 for x86_64);
  - every LOAD segment aligned to at least 16 KiB (a power of two), with offset and address congruent modulo it, so the
    library loads on devices with 16 KiB pages;
  - stripped: no symbol table and no debug sections (the dynamic symbols JNA resolves stay);
  - needing only Android system libraries (never an NDK runtime such as libc++_shared.so, which nothing packages);
  - exporting UniFFI's contract-version function, which the bindings call first: a defined GLOBAL or WEAK function with
    default or protected visibility (a hidden or local symbol cannot be found by JNA);
  - DIR/<abi> a directory and the library in it a regular file.
"""

from __future__ import annotations

import re
import struct
import sys
from dataclasses import dataclass
from pathlib import Path

LIBRARY = "libpubky_app_specs_ffi.so"
CONTRACT_SYMBOL = "ffi_pubky_app_specs_ffi_uniffi_contract_version"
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


def internalize_tree(source: Path, destination: Path) -> list[Path]:
    files = sorted(source.rglob("*.kt"))
    if not files:
        raise CheckError(f"no Kotlin files under {source}")
    written = []
    for file in files:
        target = destination / file.relative_to(source)
        target.parent.mkdir(parents=True, exist_ok=True)
        try:
            target.write_text(internalize_kotlin(file.read_text(encoding="utf-8")), encoding="utf-8")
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
    exported = set()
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
                st_name, st_info, st_other, st_shndx = struct.unpack_from("<IBBH", data, entry)
                bind, kind, visibility = st_info >> 4, st_info & 0xF, st_other & 0x3
                if st_shndx != 0 and bind in (STB_GLOBAL, STB_WEAK) and kind == STT_FUNC and visibility in (
                    STV_DEFAULT,
                    STV_PROTECTED,
                ):
                    exported.add(_cstring(strings, st_name))
    return Elf(machine, elf_type, segments, sections, needed, exported)


def check_library(data: bytes, abi: str) -> list[str]:
    """Every problem with one packaged copy of the crate's library for `abi`; empty when it passes."""
    try:
        elf = parse_elf(data)
    except CheckError as error:
        return [str(error)]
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
    if any(section.type == SHT_SYMTAB for section in elf.sections):
        problems.append("not stripped: has a symbol table")
    debug = sorted(section.name for section in elf.sections if section.name.startswith(".debug"))
    if debug:
        problems.append(f"not stripped: has {', '.join(debug)}")
    foreign = sorted(set(elf.needed) - SYSTEM_LIBRARIES)
    if foreign:
        problems.append(f"needs libraries Android does not provide: {', '.join(foreign)}")
    if CONTRACT_SYMBOL not in elf.exported_functions:
        problems.append(f"does not export {CONTRACT_SYMBOL}")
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
        if not abi_dir.exists():
            continue  # reported above
        if not abi_dir.is_dir():
            problems.append(f"{abi_dir} is not a directory")
            continue
        files = sorted(entry.name for entry in abi_dir.iterdir())
        if files != [LIBRARY]:
            problems.append(f"{abi_dir} holds {files}, expected exactly [{LIBRARY!r}]")
        library = abi_dir / LIBRARY
        if library.exists() and not library.is_file():
            problems.append(f"{library} is not a file")
        elif library.is_file():
            problems.extend(f"{abi}/{LIBRARY}: {problem}" for problem in check_library(library.read_bytes(), abi))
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
    print(__doc__.split("\n\n")[1], file=sys.stderr)
    return 2


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
