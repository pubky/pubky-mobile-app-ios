#!/usr/bin/env python3
"""Tests for scripts/android_rust.py. Offline, and without the NDK: the ELF files are synthetic, built below."""

from __future__ import annotations

import struct
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import android_rust  # noqa: E402
from android_rust import CONTRACT_SYMBOL, LIBRARY, CheckError, check_library, check_libs, internalize_kotlin  # noqa: E402

AARCH64 = 183
X86_64 = 62


def make_elf(
    machine: int = AARCH64,
    aligns: tuple[int, ...] = (0x4000, 0x4000),
    needed: tuple[str, ...] = ("libc.so", "libm.so", "libdl.so"),
    symbols: tuple[str, ...] = (CONTRACT_SYMBOL,),
    symtab: bool = False,
    debug: bool = False,
    elf_type: int = 3,
) -> bytes:
    """A minimal 64-bit little-endian ELF shared object: LOAD segments and the sections the checks read."""
    dynstr = bytearray(b"\0")

    def add_string(text: str) -> int:
        offset = len(dynstr)
        dynstr.extend(text.encode() + b"\0")
        return offset

    dynamic = b"".join(struct.pack("<qQ", 1, add_string(name)) for name in needed) + struct.pack("<qQ", 0, 0)
    # A symbol is a name (a default-visibility GLOBAL FUNC) or (name, st_info, st_other, st_shndx).
    entries = [(symbol, 0x12, 0, 1) if isinstance(symbol, str) else symbol for symbol in symbols]
    dynsym = bytes(24) + b"".join(
        struct.pack("<IBBHQQ", add_string(name), info, other, shndx, 0, 0) for name, info, other, shndx in entries
    )

    # (name, type, payload, link to section index, entsize)
    sections = [
        (".shstrtab", 3, None, 0, 0),
        (".dynstr", 3, bytes(dynstr), 0, 0),
        (".dynamic", 6, dynamic, 2, 16),
        (".dynsym", 11, dynsym, 2, 24),
    ]
    if symtab:
        sections.append((".symtab", 2, bytes(24), 2, 24))
    if debug:
        sections.append((".debug_info", 1, b"\0" * 8, 0, 0))
    shstrtab = bytearray(b"\0")
    name_offsets = []
    for name, *_ in sections:
        name_offsets.append(len(shstrtab))
        shstrtab.extend(name.encode() + b"\0")
    sections[0] = (".shstrtab", 3, bytes(shstrtab), 0, 0)

    phoff = 64
    body = bytearray()
    data_start = phoff + 56 * len(aligns)
    placed = []
    for _name, _type, payload, _link, _entsize in sections:
        placed.append((data_start + len(body), len(payload)))
        body.extend(payload)
    shoff = data_start + len(body)

    header = bytearray(b"\x7fELF" + bytes([2, 1, 1]) + bytes(9))
    header += struct.pack("<HHIQQQIHHHHHH", elf_type, machine, 1, 0, phoff, shoff, 0, 64, 56, len(aligns), 64,
                          len(sections) + 1, 1)
    phdrs = b"".join(struct.pack("<IIQQQQQQ", 1, 5, 0, 0, 0, 0, 0, align) for align in aligns)
    shdrs = bytes(64)  # the null section
    for (name, sh_type, _payload, link, entsize), (offset, size), name_offset in zip(sections, placed, name_offsets):
        shdrs += struct.pack("<IIQQQQIIQQ", name_offset, sh_type, 0, 0, offset, size, link, 0, 1, entsize)
    # Links name section indexes counted with the null section: .shstrtab is 1, .dynstr 2.
    return bytes(header) + phdrs + bytes(body) + shdrs


class InternalizeKotlinTests(unittest.TestCase):
    def test_top_level_declarations_become_internal(self) -> None:
        source = "\n".join(
            [
                "public object FfiConverterString: FfiConverter<String, RustBuffer.ByValue> {",
                "    fun lift(value: RustBuffer.ByValue): String = TODO()",
                "}",
                "data class V1PostObject(var `uri`: String)",
                "sealed class AppException: Exception() {",
                "    class Network(): AppException()",
                "}",
                "@Throws(AppException::class)",
                "suspend fun `restoreSession`(`secret`: String): AuthenticatedSession = TODO()",
                "fun `v1ParseUri`(`uri`: String): V1ParsedUri = TODO()",
                "public abstract class FFIObject(protected val pointer: Pointer)",
                "interface Disposable { fun destroy() }",
                "inline fun <T : Disposable?, R> T.use(block: (T) -> R) = block(this)",
                "",
            ]
        )
        result = internalize_kotlin(source).splitlines()
        self.assertEqual(result[0], "internal object FfiConverterString: FfiConverter<String, RustBuffer.ByValue> {")
        self.assertEqual(result[1], "    fun lift(value: RustBuffer.ByValue): String = TODO()")
        self.assertEqual(result[3], "internal data class V1PostObject(var `uri`: String)")
        self.assertEqual(result[4], "internal sealed class AppException: Exception() {")
        self.assertEqual(result[5], "    class Network(): AppException()")
        self.assertEqual(result[7], "@Throws(AppException::class)")
        self.assertTrue(result[8].startswith("internal suspend fun `restoreSession`"))
        self.assertTrue(result[9].startswith("internal fun `v1ParseUri`"))
        self.assertEqual(result[10], "internal abstract class FFIObject(protected val pointer: Pointer)")
        self.assertEqual(result[11], "internal interface Disposable { fun destroy() }")
        self.assertTrue(result[12].startswith("internal inline fun"))

    def test_leaves_non_public_and_non_declaration_lines(self) -> None:
        source = "\n".join(
            [
                "// comment",
                "@file:Suppress(\"NAME_SHADOWING\")",
                "@Structure.FieldOrder(\"capacity\", \"len\", \"data\")",
                "@Synchronized",
                "package app.pubky.rustadapter.ffi;",
                "import com.sun.jna.Native",
                "internal const val UNIFFI_RUST_TASK_CALLBACK_SUCCESS = 0.toByte()",
                "private fun findLibraryName(componentName: String): String = componentName",
                "/* block",
                " * comment */",
                "}",
                "",
            ]
        )
        self.assertEqual(internalize_kotlin(source), source)

    def test_rejects_an_unrecognised_top_level_line(self) -> None:
        with self.assertRaises(CheckError) as raised:
            internalize_kotlin("fun ok() = 1\nexpect class Platform\n")
        self.assertIn("line 2", str(raised.exception))

    def test_rejects_a_declaration_after_an_annotation_on_the_same_line(self) -> None:
        for line in ("@Synchronized fun lock() = Unit", "@Throws(AppException::class) fun f() = 1"):
            with self.subTest(line=line), self.assertRaises(CheckError):
                internalize_kotlin(line + "\n")

    def test_tree_writes_every_file(self) -> None:
        with tempfile.TemporaryDirectory() as source, tempfile.TemporaryDirectory() as destination:
            (Path(source) / "a" / "b").mkdir(parents=True)
            (Path(source) / "a" / "b" / "x.kt").write_text("object X\n")
            written = android_rust.internalize_tree(Path(source), Path(destination))
            self.assertEqual([path.read_text() for path in written], ["internal object X\n"])

    def test_tree_rejects_an_empty_directory(self) -> None:
        with tempfile.TemporaryDirectory() as source, tempfile.TemporaryDirectory() as destination:
            with self.assertRaises(CheckError):
                android_rust.internalize_tree(Path(source), Path(destination))


class CheckLibraryTests(unittest.TestCase):
    def test_a_stripped_aligned_library_passes(self) -> None:
        self.assertEqual(check_library(make_elf(), "arm64-v8a"), [])
        self.assertEqual(check_library(make_elf(machine=X86_64, aligns=(0x10000,)), "x86_64"), [])

    def test_four_kib_alignment_fails(self) -> None:
        problems = check_library(make_elf(aligns=(0x4000, 0x1000)), "arm64-v8a")
        self.assertEqual(len(problems), 1)
        self.assertIn("not 16 KiB", problems[0])

    def test_wrong_machine_fails(self) -> None:
        self.assertIn("machine 62 is not arm64-v8a's (183)", check_library(make_elf(machine=X86_64), "arm64-v8a"))

    def test_unstripped_fails(self) -> None:
        problems = check_library(make_elf(symtab=True, debug=True), "arm64-v8a")
        self.assertEqual(problems, ["not stripped: has a symbol table", "not stripped: has .debug_info"])

    def test_ndk_runtime_dependency_fails(self) -> None:
        problems = check_library(make_elf(needed=("libc.so", "libc++_shared.so")), "arm64-v8a")
        self.assertEqual(problems, ["needs libraries Android does not provide: libc++_shared.so"])

    def test_missing_contract_symbol_fails(self) -> None:
        self.assertEqual(
            check_library(make_elf(symbols=("something_else",)), "arm64-v8a"),
            [f"does not export {CONTRACT_SYMBOL}"],
        )

    def test_the_contract_symbol_must_be_an_exported_function(self) -> None:
        # (st_info, st_other, st_shndx): a hidden function, a local function, a global object, an undefined import.
        for info, other, shndx in ((0x12, 2, 1), (0x02, 0, 1), (0x11, 0, 1), (0x12, 0, 0)):
            with self.subTest(info=info, other=other, shndx=shndx):
                self.assertEqual(
                    check_library(make_elf(symbols=((CONTRACT_SYMBOL, info, other, shndx),)), "arm64-v8a"),
                    [f"does not export {CONTRACT_SYMBOL}"],
                )
        # Weak and protected functions are exported.
        for info, other in ((0x22, 0), (0x12, 3)):
            with self.subTest(info=info, other=other):
                self.assertEqual(check_library(make_elf(symbols=((CONTRACT_SYMBOL, info, other, 1),)), "arm64-v8a"), [])

    def test_executable_fails(self) -> None:
        self.assertIn("not a shared object (e_type 2)", check_library(make_elf(elf_type=2), "arm64-v8a"))

    def test_garbage_fails(self) -> None:
        self.assertEqual(check_library(b"not an elf", "arm64-v8a"), ["not an ELF file"])
        self.assertEqual(check_library(b"\x7fELF" + bytes([1, 1]) + bytes(58), "x86_64"),
                         ["not a 64-bit little-endian ELF file"])


class CheckLibsTests(unittest.TestCase):
    def layout(self, root: Path, files: dict[str, bytes]) -> Path:
        for relative, data in files.items():
            path = root / relative
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(data)
        return root

    def test_exactly_the_expected_abis_pass(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = self.layout(
                Path(directory),
                {f"arm64-v8a/{LIBRARY}": make_elf(), f"x86_64/{LIBRARY}": make_elf(machine=X86_64)},
            )
            self.assertEqual(check_libs(root, ["arm64-v8a", "x86_64"]), [])
            self.assertEqual(
                check_libs(root, ["x86_64"]), [f"{root} holds ['arm64-v8a', 'x86_64'], expected exactly ['x86_64']"]
            )

    def test_missing_abi_extra_file_and_bad_library_are_reported(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = self.layout(
                Path(directory),
                {f"arm64-v8a/{LIBRARY}": make_elf(machine=X86_64), "arm64-v8a/libextra.so": make_elf()},
            )
            problems = check_libs(root, ["arm64-v8a", "x86_64"])
            self.assertEqual(
                problems,
                [
                    f"{root} holds ['arm64-v8a'], expected exactly ['arm64-v8a', 'x86_64']",
                    f"{root / 'arm64-v8a'} holds ['libextra.so', '{LIBRARY}'], expected exactly ['{LIBRARY}']",
                    f"arm64-v8a/{LIBRARY}: machine 62 is not arm64-v8a's (183)",
                ],
            )

    def test_an_abi_must_be_a_directory_and_the_library_a_file(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "arm64-v8a").write_bytes(make_elf())
            (root / "x86_64" / LIBRARY).mkdir(parents=True)
            self.assertEqual(
                check_libs(root, ["arm64-v8a", "x86_64"]),
                [f"{root / 'arm64-v8a'} is not a directory", f"{root / 'x86_64' / LIBRARY} is not a file"],
            )

    def test_unsupported_abi_is_refused(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            self.assertEqual(check_libs(Path(directory), ["armeabi-v7a"]), ["unsupported ABI: armeabi-v7a"])


if __name__ == "__main__":
    unittest.main()
