#!/usr/bin/env python3
"""Tests for scripts/android_rust.py. Offline, and without the NDK: the ELF files are synthetic, built below."""

from __future__ import annotations

import struct
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import android_rust  # noqa: E402
from android_rust import (  # noqa: E402
    APK_LIBRARIES,
    CONTRACT_SYMBOL,
    JNA_LIBRARY,
    JNI_INIT_SYMBOL,
    LIBRARY,
    REQUIRED_SYMBOLS,
    CheckError,
    check_apk,
    check_library,
    check_libs,
    internalize_kotlin,
)

AARCH64 = 183
X86_64 = 62


def make_elf(
    machine: int = AARCH64,
    aligns: tuple[int, ...] = (0x4000, 0x4000),
    needed: tuple[str, ...] = ("libc.so", "libm.so", "libdl.so"),
    symbols: tuple[str, ...] = REQUIRED_SYMBOLS,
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
    dynsym = bytes(24) + b"".join(struct.pack("<IBBHQQ", add_string(name), 0x12, 0, 1, 0, 0) for name in symbols)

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


class FixMessageFieldsTests(unittest.TestCase):
    GENERATED = (
        "internal sealed class SpecsException: Exception() {\n"
        "    // Each variant is a nested class\n"
        "    \n"
        "    class Validation(\n"
        "        val `message`: String\n"
        "        ) : SpecsException() {\n"
        "        override val message\n"
        "            get() = \"message=${ `message` }\"\n"
        "    }\n"
        "    \n"
        "    class Server(\n"
        "        val `status`: UShort\n"
        "        ) : SpecsException() {\n"
        "        override val message\n"
        "            get() = \"status=${ `status` }\"\n"
        "    }\n"
    )

    def test_a_message_field_becomes_the_override(self) -> None:
        fixed = android_rust.fix_message_fields(self.GENERATED)
        self.assertIn(
            "    class Validation(\n        override val `message`: String\n        ) : SpecsException() {\n    }\n", fixed
        )
        self.assertNotIn("message=", fixed)

    def test_other_fields_are_unchanged(self) -> None:
        fixed = android_rust.fix_message_fields(self.GENERATED)
        self.assertIn("        val `status`: UShort\n        ) : SpecsException() {\n        override val message\n", fixed)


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

    def test_missing_contract_or_jni_init_symbol_fails(self) -> None:
        self.assertEqual(
            check_library(make_elf(symbols=(JNI_INIT_SYMBOL,)), "arm64-v8a"), [f"does not export {CONTRACT_SYMBOL}"]
        )
        self.assertEqual(
            check_library(make_elf(symbols=(CONTRACT_SYMBOL,)), "arm64-v8a"), [f"does not export {JNI_INIT_SYMBOL}"]
        )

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

    def test_unsupported_abi_is_refused(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            self.assertEqual(check_libs(Path(directory), ["armeabi-v7a"]), ["unsupported ABI: armeabi-v7a"])


def write_apk(path: Path, entries: list[tuple[str, bytes]], align: int = 16384, compress: tuple[str, ...] = ()) -> Path:
    """A ZIP laid out as zipalign does: stored entries padded (an 0xD935 extra field) to start on `align`."""
    with zipfile.ZipFile(path, "w") as apk:
        apk.writestr("AndroidManifest.xml", b"<manifest/>")
        for name, data in entries:
            info = zipfile.ZipInfo(name)
            if name in compress:
                info.compress_type = zipfile.ZIP_DEFLATED
            else:
                info.compress_type = zipfile.ZIP_STORED
                start = apk.fp.tell() + 30 + len(name.encode()) + 6
                padding = (-start) % align
                info.extra = struct.pack("<HHH", 0xD935, 2 + padding, align // 1024) + bytes(padding)
            apk.writestr(info, data)
    return path


def apk_entries(abis: tuple[str, ...] = ("arm64-v8a", "x86_64")) -> list[tuple[str, bytes]]:
    machines = {"arm64-v8a": AARCH64, "x86_64": X86_64}
    entries = []
    for abi in abis:
        entries.append((f"lib/{abi}/{LIBRARY}", make_elf(machine=machines[abi])))
        # The others are someone else's: not stripped and exporting none of ours.
        for name in sorted(APK_LIBRARIES - {LIBRARY}):
            entries.append((f"lib/{abi}/{name}", make_elf(machine=machines[abi], symbols=(), symtab=True)))
    return entries


class CheckApkTests(unittest.TestCase):
    def test_an_aligned_apk_with_both_abis_passes(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            apk = write_apk(Path(directory) / "app.apk", apk_entries())
            self.assertEqual(check_apk(apk, ["arm64-v8a", "x86_64"]), [])

    def test_four_kib_aligned_entries_fail(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            apk = write_apk(Path(directory) / "app.apk", apk_entries(("x86_64",)), align=4096)
            problems = check_apk(apk, ["x86_64"])
            # 4 KiB alignment can land on a 16 KiB boundary by chance; at least one of the two must not.
            self.assertTrue(problems)
            self.assertTrue(all("is not 16 KiB aligned" in problem for problem in problems), problems)

    def test_compressed_library_fails(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            name = f"lib/x86_64/{LIBRARY}"
            apk = write_apk(Path(directory) / "app.apk", apk_entries(("x86_64",)), compress=(name,))
            problems = check_apk(apk, ["x86_64"])
            self.assertIn(f"{name}: compressed; native libraries must be stored", problems)

    def test_extra_abi_and_missing_jna_fail(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            entries = [entry for entry in apk_entries() if not entry[0].endswith(f"arm64-v8a/{JNA_LIBRARY}")]
            entries.append(("lib/armeabi-v7a/libjnidispatch.so", b"\x7fELF"))
            apk = write_apk(Path(directory) / "app.apk", entries)
            self.assertEqual(
                check_apk(apk, ["arm64-v8a", "x86_64"]),
                [
                    "lib/ holds ['arm64-v8a', 'armeabi-v7a', 'x86_64'], expected exactly ['arm64-v8a', 'x86_64']",
                    f"lib/arm64-v8a/ holds {sorted(APK_LIBRARIES - {JNA_LIBRARY})}, expected exactly "
                    f"{sorted(APK_LIBRARIES)}",
                ],
            )

    def test_library_problems_are_reported_per_entry(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            entries = [
                (name, make_elf(machine=X86_64, symbols=()))
                for name, _ in apk_entries(("x86_64",))
                if not name.endswith((LIBRARY, JNA_LIBRARY))
            ]
            entries += [
                (f"lib/x86_64/{LIBRARY}", make_elf(machine=X86_64, symtab=True)),
                (f"lib/x86_64/{JNA_LIBRARY}", make_elf(machine=AARCH64, symbols=())),
            ]
            apk = write_apk(Path(directory) / "app.apk", entries)
            self.assertEqual(
                check_apk(apk, ["x86_64"]),
                [
                    f"lib/x86_64/{LIBRARY}: not stripped: has a symbol table",
                    f"lib/x86_64/{JNA_LIBRARY}: machine 183 is not x86_64's (62)",
                ],
            )

    def test_unreadable_apk_fails(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "app.apk"
            path.write_bytes(b"not a zip")
            self.assertEqual(len(check_apk(path, ["x86_64"])), 1)


if __name__ == "__main__":
    unittest.main()
