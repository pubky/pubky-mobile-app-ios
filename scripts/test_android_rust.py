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
    TEST_JNI_INIT_SYMBOL,
    TEST_JNI_SYMBOLS,
    TEST_LIBRARY,
    TEST_UNIFFI_FUNCTIONS,
    TEST_UNIFFI_PREFIX,
    CheckError,
    check_apk,
    check_library,
    check_libs,
    check_test_apk,
    check_test_library,
    check_upgrade,
    internalize_kotlin,
    retarget_kotlin,
    parse_dexdump,
    unresolved_references,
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
    soname: str | None = None,
) -> bytes:
    """A minimal 64-bit little-endian ELF shared object: LOAD segments and the sections the checks read."""
    dynstr = bytearray(b"\0")

    def add_string(text: str) -> int:
        offset = len(dynstr)
        dynstr.extend(text.encode() + b"\0")
        return offset

    dynamic = b"".join(struct.pack("<qQ", 1, add_string(name)) for name in needed)
    if soname is not None:
        dynamic += struct.pack("<qQ", 14, add_string(soname))
    dynamic += struct.pack("<qQ", 0, 0)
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

    def test_the_contract_symbol_must_be_an_exported_function(self) -> None:
        # (st_info, st_other, st_shndx): a hidden function, a local function, a global object, an undefined import.
        for info, other, shndx in ((0x12, 2, 1), (0x02, 0, 1), (0x11, 0, 1), (0x12, 0, 0)):
            with self.subTest(info=info, other=other, shndx=shndx):
                self.assertEqual(
                    check_library(
                        make_elf(symbols=((CONTRACT_SYMBOL, info, other, shndx), JNI_INIT_SYMBOL)), "arm64-v8a"
                    ),
                    [f"does not export {CONTRACT_SYMBOL}"],
                )
        # Weak and protected functions are exported.
        for info, other in ((0x22, 0), (0x12, 3)):
            with self.subTest(info=info, other=other):
                self.assertEqual(
                    check_library(make_elf(symbols=((CONTRACT_SYMBOL, info, other, 1), JNI_INIT_SYMBOL)), "arm64-v8a"),
                    [],
                )

    def test_executable_fails(self) -> None:
        self.assertIn("not a shared object (e_type 2)", check_library(make_elf(elf_type=2), "arm64-v8a"))

    def test_garbage_fails(self) -> None:
        self.assertEqual(check_library(b"not an elf", "arm64-v8a"), ["not an ELF file"])
        self.assertEqual(check_library(b"\x7fELF" + bytes([1, 1]) + bytes(58), "x86_64"),
                         ["not a 64-bit little-endian ELF file"])


# What the test library exports on top of the production library's symbols (src/test_hooks.rs).
TEST_SYMBOLS = REQUIRED_SYMBOLS + TEST_JNI_SYMBOLS + TEST_UNIFFI_FUNCTIONS


class TestEntryPointTests(unittest.TestCase):
    def test_a_shipped_library_exporting_a_test_entry_point_fails(self) -> None:
        # Functions and data alike (UniFFI's metadata symbols are data), whatever the case of the name.
        for symbol in (
            *TEST_JNI_SYMBOLS,
            TEST_UNIFFI_PREFIX + "https_get",
            ("UNIFFI_META_PUBKY_APP_SPECS_FFI_RECORD_TESTHOOKSHTTPSRESULT", 0x11, 0, 1),
        ):
            with self.subTest(symbol=symbol):
                problems = check_library(make_elf(symbols=REQUIRED_SYMBOLS + (symbol,)), "arm64-v8a")
                self.assertEqual(len(problems), 1, problems)
                self.assertIn("exports test entry points (the android-test-hooks feature)", problems[0])

    def test_an_import_or_hidden_symbol_named_like_a_hook_is_not_an_export(self) -> None:
        for info, other, shndx in ((0x12, 0, 0), (0x12, 2, 1), (0x02, 0, 1)):
            with self.subTest(info=info, other=other, shndx=shndx):
                symbols = REQUIRED_SYMBOLS + ((TEST_JNI_INIT_SYMBOL, info, other, shndx),)
                self.assertEqual(check_library(make_elf(symbols=symbols), "arm64-v8a"), [])

    def test_a_shipped_library_named_as_the_test_library_fails(self) -> None:
        self.assertEqual(check_library(make_elf(soname=LIBRARY), "arm64-v8a"), [])
        self.assertEqual(
            check_library(make_elf(soname=TEST_LIBRARY), "arm64-v8a"),
            [f"has SONAME {TEST_LIBRARY!r}, not {LIBRARY!r} or none"],
        )

    def test_the_test_library_passes_with_its_entry_points_and_soname(self) -> None:
        self.assertEqual(check_test_library(make_elf(symbols=TEST_SYMBOLS, soname=TEST_LIBRARY), "arm64-v8a"), [])

    def test_the_test_library_must_export_its_entry_points(self) -> None:
        self.assertEqual(
            check_test_library(make_elf(soname=TEST_LIBRARY), "arm64-v8a"),
            [f"does not export {symbol}" for symbol in TEST_JNI_SYMBOLS + TEST_UNIFFI_FUNCTIONS],
        )

    def test_the_test_library_must_export_every_test_function(self) -> None:
        # One function present is not enough: each is required by name.
        for missing in TEST_JNI_SYMBOLS + TEST_UNIFFI_FUNCTIONS:
            with self.subTest(missing=missing):
                symbols = tuple(symbol for symbol in TEST_SYMBOLS if symbol != missing)
                self.assertEqual(
                    check_test_library(make_elf(symbols=symbols, soname=TEST_LIBRARY), "arm64-v8a"),
                    [f"does not export {missing}"],
                )

    def test_the_test_library_needs_its_own_soname(self) -> None:
        for soname in (None, LIBRARY):
            with self.subTest(soname=soname):
                self.assertEqual(
                    check_test_library(make_elf(symbols=TEST_SYMBOLS, soname=soname), "arm64-v8a"),
                    [f"has SONAME {soname!r}, not {TEST_LIBRARY!r}"],
                )

    def test_the_test_library_passes_the_shared_rules_too(self) -> None:
        problems = check_test_library(make_elf(symbols=TEST_SYMBOLS, soname=TEST_LIBRARY, symtab=True), "x86_64")
        self.assertIn("not stripped: has a symbol table", problems)
        self.assertIn("machine 183 is not x86_64's (62)", problems)

    def test_check_test_libs_wants_the_test_library_by_name(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "x86_64").mkdir()
            (root / "x86_64" / TEST_LIBRARY).write_bytes(
                make_elf(machine=X86_64, symbols=TEST_SYMBOLS, soname=TEST_LIBRARY)
            )
            self.assertEqual(check_libs(root, ["x86_64"], TEST_LIBRARY, check_test_library), [])
            self.assertEqual(android_rust.main(["check-test-libs", str(root), "x86_64"]), 0)
            # The production check refuses the same directory: wrong name, and it exports test entry points.
            self.assertEqual(android_rust.main(["check-libs", str(root), "x86_64"]), 1)

    def test_an_apk_whose_library_exports_a_test_entry_point_fails(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            entries = [
                (name, make_elf(machine=X86_64, symbols=TEST_SYMBOLS) if name.endswith(LIBRARY) else data)
                for name, data in apk_entries(("x86_64",))
            ]
            problems = check_apk(write_apk(Path(directory) / "app.apk", entries), ["x86_64"])
            self.assertEqual(len(problems), 1, problems)
            self.assertIn(f"lib/x86_64/{LIBRARY}: exports test entry points", problems[0])

    def test_an_apk_with_test_entry_points_under_another_library_name_fails(self) -> None:
        # The test library copied in under a name the APK may hold, JNA's: its exports give it away.
        with tempfile.TemporaryDirectory() as directory:
            entries = [
                (name, make_elf(machine=X86_64, symbols=TEST_SYMBOLS) if name.endswith(JNA_LIBRARY) else data)
                for name, data in apk_entries(("x86_64",))
            ]
            problems = check_apk(write_apk(Path(directory) / "app.apk", entries), ["x86_64"])
            self.assertEqual(len(problems), 1, problems)
            self.assertIn(f"lib/x86_64/{JNA_LIBRARY}: exports test entry points", problems[0])

    def test_an_apk_with_the_test_soname_under_another_library_name_fails(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            entries = [
                (name, make_elf(machine=X86_64, symbols=(), symtab=True, soname=TEST_LIBRARY)
                 if name.endswith(JNA_LIBRARY) else data)
                for name, data in apk_entries(("x86_64",))
            ]
            problems = check_apk(write_apk(Path(directory) / "app.apk", entries), ["x86_64"])
            self.assertEqual(problems, [f"lib/x86_64/{JNA_LIBRARY}: has the test library's SONAME {TEST_LIBRARY!r}"])

    def test_an_apk_whose_dex_holds_the_test_bindings_fails(self) -> None:
        # The production bindings' names, which pass: the test library's name is not a prefix of theirs.
        clean = b"dex\n039\0Lapp/pubky/rustadapter/ffi/UniffiLib;\0pubky_app_specs_ffi\0"
        cases = (
            # R8 renamed the classes; the library name the bindings load survives as a string.
            (b"pubky_app_specs_ffi_testing\0", "the test library's name"),
            (b"Lapp/pubky/rustadapter/ffi/testhooks/UniffiLib;\0", "the test bindings' package"),
        )
        with tempfile.TemporaryDirectory() as directory:
            apk = write_apk(Path(directory) / "clean.apk", apk_entries(("x86_64",)) + [("classes.dex", clean)])
            self.assertEqual(check_apk(apk, ["x86_64"]), [])
            for trace, what in cases:
                with self.subTest(what=what):
                    entries = apk_entries(("x86_64",)) + [("classes.dex", clean), ("classes2.dex", clean + trace)]
                    problems = check_apk(write_apk(Path(directory) / "traced.apk", entries), ["x86_64"])
                    self.assertEqual(len(problems), 1, problems)
                    self.assertTrue(problems[0].startswith(f"classes2.dex: holds {what}"), problems)

    def test_an_apk_packaging_the_test_library_fails(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            entries = apk_entries(("x86_64",)) + [
                (f"lib/x86_64/{TEST_LIBRARY}", make_elf(machine=X86_64, symbols=TEST_SYMBOLS, soname=TEST_LIBRARY))
            ]
            problems = check_apk(write_apk(Path(directory) / "app.apk", entries), ["x86_64"])
            self.assertEqual(
                problems[0],
                f"lib/x86_64/ holds {sorted(APK_LIBRARIES | {TEST_LIBRARY})}, expected exactly {sorted(APK_LIBRARIES)}",
            )
            # And the library itself is reported for what it is, as it would be under any name.
            self.assertEqual(len(problems), 3, problems)
            self.assertIn(f"lib/x86_64/{TEST_LIBRARY}: exports test entry points", problems[1])
            self.assertEqual(problems[2], f"lib/x86_64/{TEST_LIBRARY}: has the test library's SONAME {TEST_LIBRARY!r}")


class RetargetKotlinTests(unittest.TestCase):
    GENERATED = (
        "// This file was autogenerated\n"
        "@file:Suppress(\"NAME_SHADOWING\")\n"
        "\n"
        "package app.pubky.rustadapter.ffi;\n"
        "\n"
        "private fun findLibraryName(componentName: String): String {\n"
        "    val libOverride = System.getProperty(\"uniffi.component.$componentName.libraryOverride\")\n"
        "    if (libOverride != null) {\n"
        "        return libOverride\n"
        "    }\n"
        "    return \"pubky_app_specs_ffi\"\n"
        "}\n"
        "internal val INSTANCE = loadIndirect<_UniFFILib>(componentName = \"pubky_app_specs_ffi\")\n"
        "fun f() = \"pubky_app_specs_ffi_other\"\n"
    )

    def test_moves_the_package_and_the_library_name(self) -> None:
        text = retarget_kotlin(self.GENERATED, "app.pubky.rustadapter.ffi.testhooks", "pubky_app_specs_ffi_testing")
        self.assertIn("\npackage app.pubky.rustadapter.ffi.testhooks\n", text)
        self.assertIn('    return "pubky_app_specs_ffi_testing"\n', text)
        self.assertIn('(componentName = "pubky_app_specs_ffi_testing")', text)
        self.assertNotIn('"pubky_app_specs_ffi"', text)
        self.assertIn('"pubky_app_specs_ffi_other"', text)

    def test_refuses_what_it_does_not_recognise(self) -> None:
        for source in (
            self.GENERATED.replace("package app.pubky.rustadapter.ffi;", "package other"),
            self.GENERATED.replace("package app.pubky.rustadapter.ffi;\n", ""),
            self.GENERATED.replace('    return "pubky_app_specs_ffi"\n', ""),
            self.GENERATED + 'val x = "pubky_app_specs_ffi"\n',
        ):
            with self.subTest(source=source), self.assertRaises(CheckError):
                retarget_kotlin(source, "a.b", "c")
        for library in ("libpubky_app_specs_ffi_testing.so", "pubky_app_specs_ffi_testing.so", ""):
            with self.subTest(library=library), self.assertRaises(CheckError):
                retarget_kotlin(self.GENERATED, "a.b", library)

    def test_internalize_moves_the_file_to_the_new_package(self) -> None:
        with tempfile.TemporaryDirectory() as source, tempfile.TemporaryDirectory() as destination:
            generated = Path(source) / "app" / "pubky" / "rustadapter" / "ffi" / "pubky_app_specs_ffi.kt"
            generated.parent.mkdir(parents=True)
            generated.write_text(self.GENERATED)
            code = android_rust.main([
                "internalize", "--package", "app.pubky.rustadapter.ffi.testhooks", "--library",
                "pubky_app_specs_ffi_testing", source, destination,
            ])
            self.assertEqual(code, 0)
            moved = Path(destination) / "app" / "pubky" / "rustadapter" / "ffi" / "testhooks" / "pubky_app_specs_ffi.kt"
            self.assertIn("internal fun f()", moved.read_text())
            self.assertEqual([path.name for path in Path(destination).rglob("*.kt")], ["pubky_app_specs_ffi.kt"])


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

    def test_a_dangling_symlink_is_reported(self) -> None:
        # Path.exists() follows the link and says False, so neither name may be skipped on its answer.
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "arm64-v8a").symlink_to(root / "nowhere")
            (root / "x86_64").mkdir()
            (root / "x86_64" / LIBRARY).symlink_to(root / "nowhere.so")
            self.assertEqual(
                check_libs(root, ["arm64-v8a", "x86_64"]),
                [f"{root / 'arm64-v8a'} is a symbolic link", f"{root / 'x86_64' / LIBRARY} is a symbolic link"],
            )

    def test_a_symlink_to_a_real_directory_or_library_is_reported(self) -> None:
        # Packaging copies what the link names, so only real directories and files are what was checked.
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory) / "jniLibs"
            elsewhere = self.layout(Path(directory) / "elsewhere", {f"arm64-v8a/{LIBRARY}": make_elf()})
            (root / "x86_64").mkdir(parents=True)
            (root / "arm64-v8a").symlink_to(elsewhere / "arm64-v8a", target_is_directory=True)
            (Path(directory) / "x86.so").write_bytes(make_elf(machine=X86_64))
            (root / "x86_64" / LIBRARY).symlink_to(Path(directory) / "x86.so")
            self.assertEqual(
                check_libs(root, ["arm64-v8a", "x86_64"]),
                [f"{root / 'arm64-v8a'} is a symbolic link", f"{root / 'x86_64' / LIBRARY} is a symbolic link"],
            )

    def test_a_symlink_as_the_directory_itself_is_reported(self) -> None:
        # Resolving to a layout that passes on its own, and dangling.
        with tempfile.TemporaryDirectory() as directory:
            real = self.layout(
                Path(directory) / "real",
                {f"arm64-v8a/{LIBRARY}": make_elf(), f"x86_64/{LIBRARY}": make_elf(machine=X86_64)},
            )
            self.assertEqual(check_libs(real, ["arm64-v8a", "x86_64"]), [])
            linked = Path(directory) / "jniLibs"
            linked.symlink_to(real, target_is_directory=True)
            dangling = Path(directory) / "dangling"
            dangling.symlink_to(Path(directory) / "nowhere", target_is_directory=True)
            for link in (linked, dangling):
                with self.subTest(link=link.name):
                    self.assertEqual(check_libs(link, ["arm64-v8a", "x86_64"]), [f"{link} is a symbolic link"])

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



def dex_class(descriptor: str, superclass: str = "Ljava/lang/Object;", interfaces: tuple[str, ...] = (),
              methods: tuple[tuple[str, str], ...] = (), code: tuple[str, ...] = ()) -> str:
    """One class as `dexdump -d -n` prints it; `code` lines go into the first method's body."""
    lines = [
        f"Class #0            -",
        f"  Class descriptor  : '{descriptor}'",
        "  Access flags      : 0x0011 (PUBLIC FINAL)",
        f"  Superclass        : '{superclass}'",
        "  Interfaces        -",
    ]
    lines += [f"    #{index}              : '{interface}'" for index, interface in enumerate(interfaces)]
    lines += ["  Static fields     -", "  Instance fields   -", "  Direct methods    -", "  Virtual methods   -"]
    for index, (name, signature) in enumerate(methods):
        lines += [
            f"    #{index}              : (in {descriptor})",
            f"      name          : '{name}'",
            f"      type          : '{signature}'",
            "      access        : 0x0001 (PUBLIC)",
            "      code          -",
        ]
        if index == 0:
            lines += [f"0b0760: 7010 ad21 0000                         |0000: {line}" for line in code]
    return "\n".join(lines) + "\n"


class CheckTestApkTests(unittest.TestCase):
    APP = (
        dex_class("Lkotlinx/coroutines/BuildersKt;", superclass="Lkotlinx/coroutines/BuildersKt__X;")
        + dex_class("Lkotlinx/coroutines/BuildersKt__X;", methods=(("runBlocking", "(Ljava/lang/Object;)V"),))
        + dex_class("Lapp/pubky/Core;", interfaces=("Lapp/pubky/Named;",), methods=(("start", "()V"),))
        + dex_class("Lapp/pubky/Named;", methods=(("name", "()Ljava/lang/String;"),))
    )

    def test_parses_classes_members_and_references(self) -> None:
        classes = parse_dexdump(
            dex_class(
                "Lapp/T;",
                superclass="Lapp/Base;",
                interfaces=("Lapp/I;",),
                methods=(("run", "()V"), ("<init>", "()V")),
                code=(
                    "invoke-static {}, Lapp/A;.go:(I)V // method@0001",
                    "sget-object v0, Lapp/B;.INSTANCE:Lapp/B; // field@0002",
                    "check-cast v0, Lapp/C; // type@0003",
                    "new-array v0, v1, [Lapp/D; // type@0004",
                ),
            )
        )
        found = classes["Lapp/T;"]
        self.assertEqual(found.superclass, "Lapp/Base;")
        self.assertEqual(found.interfaces, ["Lapp/I;"])
        self.assertEqual(found.members, {("run", "()V"), ("<init>", "()V")})
        self.assertEqual(
            found.references,
            {("Lapp/A;", "go", "(I)V"), ("Lapp/B;", "INSTANCE", "Lapp/B;"), ("Lapp/C;", None, ""), ("[Lapp/D;", None, "")},
        )

    def test_resolves_members_through_superclasses_interfaces_and_the_framework(self) -> None:
        test = dex_class(
            "Lapp/pubky/SmokeTest;",
            superclass="Landroid/app/Activity;",
            methods=(("t", "()V"),),
            code=(
                "invoke-static {}, Lkotlinx/coroutines/BuildersKt;.runBlocking:(Ljava/lang/Object;)V // method@1",
                "invoke-interface {}, Lapp/pubky/Core;.name:()Ljava/lang/String; // method@2",
                "invoke-virtual {}, Lapp/pubky/SmokeTest;.finish:()V // method@3",
                "invoke-virtual {}, Ljava/lang/Object;.hashCode:()I // method@4",
                "new-array v0, v1, [Lapp/pubky/Core; // type@5",
            ),
        )
        self.assertEqual(unresolved_references(parse_dexdump(self.APP), parse_dexdump(test), ["Lapp/pubky/"]), [])

    def test_reports_a_removed_class_and_a_removed_member(self) -> None:
        test = dex_class(
            "Lapp/pubky/SmokeTest;",
            interfaces=("Lkotlin/jvm/functions/Function0;",),
            methods=(("t", "()V"),),
            code=(
                "invoke-static {}, Landroidx/tracing/Trace;.beginSection:(Ljava/lang/String;)V // method@1",
                "invoke-virtual {}, Lapp/pubky/Core;.stop:()V // method@2",
            ),
        )
        problems = unresolved_references(parse_dexdump(self.APP), parse_dexdump(test), ["Lapp/pubky/"])
        self.assertEqual(
            problems,
            [
                "Lapp/pubky/SmokeTest; uses Landroidx/tracing/Trace;, which neither APK defines",
                "Lapp/pubky/SmokeTest; uses Lapp/pubky/Core;.stop:()V, which neither APK defines",
                "Lapp/pubky/SmokeTest; uses Lkotlin/jvm/functions/Function0;, which neither APK defines",
            ],
        )

    def test_a_constructor_must_be_declared_by_the_class_itself(self) -> None:
        # R8 had dropped kotlin.jvm.internal.Lambda's arity parameter; the runner's lambdas still call <init>(I)V.
        app = dex_class(
            "Ljp;", interfaces=("Ljava/io/Serializable;",), methods=(("<init>", "()V"), ("getArity", "()I"))
        )
        test = dex_class(
            "Landroidx/test/X$1;",
            superclass="Ljp;",
            methods=(("<init>", "()V"),),
            code=(
                "invoke-direct {v0, v1}, Ljp;.<init>:(I)V // method@1",
                "invoke-direct {v0}, Ljp;.<init>:()V // method@2",
                "invoke-virtual {v0}, Landroidx/test/X$1;.getArity:()I // method@3",
                "invoke-direct {v0}, Ljava/lang/Thread;.<init>:(I)V // method@4",
            ),
        )
        self.assertEqual(
            unresolved_references(parse_dexdump(app), parse_dexdump(test), ["Landroidx/test/"]),
            ["Landroidx/test/X$1; uses Ljp;.<init>:(I)V, which neither APK defines"],
        )

    def test_a_marker_interface_supplies_no_members(self) -> None:
        app = dex_class(
            "Lapp/pubky/Value;",
            interfaces=("Ljava/io/Serializable;", "Ljava/lang/Cloneable;", "Ljava/util/RandomAccess;"),
            methods=(("<init>", "()V"),),
        )
        test = dex_class(
            "Lapp/pubky/SmokeTest;",
            methods=(("t", "()V"),),
            code=(
                "invoke-virtual {v0}, Lapp/pubky/Value;.removed:()V // method@1",
                "invoke-virtual {v0}, Lapp/pubky/Value;.hashCode:()I // method@2",
            ),
        )
        self.assertEqual(
            unresolved_references(parse_dexdump(app), parse_dexdump(test), ["Lapp/pubky/"]),
            ["Lapp/pubky/SmokeTest; uses Lapp/pubky/Value;.removed:()V, which neither APK defines"],
        )

    def test_ignores_classes_outside_the_prefixes(self) -> None:
        test = dex_class("Landroidx/compose/X;", code=("check-cast v0, Lgone/Y; // type@1",), methods=(("a", "()V"),))
        self.assertEqual(unresolved_references(parse_dexdump(self.APP), parse_dexdump(test), ["Lapp/pubky/"]), [])

    def test_runs_dexdump_on_both_apks(self) -> None:
        test = dex_class("Lapp/pubky/SmokeTest;", methods=(("t", "()V"),), code=("check-cast v0, Lgone/Y; // type@1",))
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "app.apk.txt").write_text(self.APP)
            (root / "test.apk.txt").write_text(test)
            dexdump = root / "dexdump"
            dexdump.write_text(f"#!{sys.executable}\nimport sys\nsys.stdout.write(open(sys.argv[-1] + '.txt').read())\n")
            dexdump.chmod(0o755)
            app_apk, test_apk = root / "app.apk", root / "test.apk"
            self.assertEqual(
                check_test_apk(dexdump, app_apk, test_apk, ["Lapp/pubky/"]),
                ["Lapp/pubky/SmokeTest; uses Lgone/Y;, which neither APK defines"],
            )
            # Every prefix must match: runner classes alone do not stand in for a missing smoke test.
            self.assertEqual(
                check_test_apk(dexdump, app_apk, test_apk, ["Lapp/pubky/", "Lapp/pubky/RustCrateSmokeTest"]),
                ["test.apk: no class starts with Lapp/pubky/RustCrateSmokeTest"],
            )
            failing = root / "failing"
            failing.write_text(f"#!{sys.executable}\nimport sys\nsys.exit('no dex')\n")
            failing.chmod(0o755)
            [problem] = check_test_apk(failing, app_apk, test_apk, ["Lapp/pubky/"])
            self.assertIn("dexdump failed: no dex", problem)


class CheckUpgradeTests(unittest.TestCase):
    MAPPING = """\
# compiler: R8
# pg_map_id: id-{name}
app.pubky.Draft -> {draft}:
# {{"id":"sourceFile","fileName":"Draft.kt"}}
    java.lang.String text -> {text}
      # {{"id":"com.android.tools.r8.residualsignature","signature":"Lx; -> y"}}
    1:3:void save(int):4:4 -> a
app.pubky.Gone -> R8$$REMOVED$$CLASS$$1:
app.pubky.KeptTest -> app.pubky.KeptTest:
    int kept -> kept
okhttp3.Call -> c:
    int count -> a
"""

    def check(self, b: tuple[str, str] = ("n_1", "n_0"), c: tuple[str, str] = ("x", "a"), dex_of_b: str = "id-b", mapping: str = MAPPING) -> list[str]:
        with tempfile.TemporaryDirectory() as directory:
            for name, (draft, text) in {"a": ("x", "a"), "b": b, "c": c}.items():
                Path(directory, f"{name}-mapping.txt").write_text(mapping.format(name=name, draft=draft, text=text))
                with zipfile.ZipFile(Path(directory, f"{name}.apk"), "w") as apk:
                    apk.writestr("classes.dex", "one without it")
                    apk.writestr("classes2.dex", f'~~R8{{"pg-map-id":"{dex_of_b if name == "b" else f"id-{name}"}"}}')
            return check_upgrade(Path(directory))

    def test_other_names_for_the_app_wherever_it_was_renamed_pass(self) -> None:
        self.assertEqual(self.check(), [])

    def test_a_name_given_again_fails_be_it_a_class_or_a_field(self) -> None:
        self.assertEqual(self.check(b=("x", "a")), ["b gives 2 of a's 2 new names again, among them app.pubky.Draft, app.pubky.Draft text"])
        self.assertEqual(self.check(b=("n_1", "a")), ["b gives 1 of a's 2 new names again, among them app.pubky.Draft text"])

    def test_a_recovery_build_with_other_names_fails(self) -> None:
        self.assertEqual(self.check(c=("x", "b")), ["c does not have a's names: it is not a's code"])

    def test_a_mapping_of_another_apk_or_one_that_renames_nothing_shows_nothing(self) -> None:
        self.assertEqual(self.check(dex_of_b="id-a"), ["b-mapping.txt is not the mapping of b.apk"])
        self.assertEqual(self.check(mapping="# pg_map_id: id-{name}\nokhttp3.Call -> {draft}:\n"), ["R8 renamed nothing of the app that both a and b have"])


if __name__ == "__main__":
    unittest.main()
